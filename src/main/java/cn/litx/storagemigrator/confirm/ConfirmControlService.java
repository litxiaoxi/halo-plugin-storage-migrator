package cn.litx.storagemigrator.confirm;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ConfirmRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Confirmation flow (implementation §6.3, api.md §3.6): exposes the
 * pre-confirmation health check and executes {@code POST /jobs/{name}/confirm}
 * with the strict validation order phase → rollback conflicts → disposition →
 * full health check and {@code lastHealthCheck} persistence → hard failures →
 * unverifiable acknowledgement → old-links acknowledgement → disposition
 * branches ({@code KEEP_OLD} completes immediately; {@code DELETE_OLD} enters
 * {@code CLEANING} and returns immediately while the background cleaner runs).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmControlService {

    static final List<String> CONFIRM_PHASES = List.of(JobPhase.AWAITING_CONFIRM.name());
    private static final List<String> OLD_DISPOSITION_VALUES = List.of(
        OldAttachmentDisposition.KEEP_OLD.name(), OldAttachmentDisposition.DELETE_OLD.name());
    static final List<String> TERMINAL_PHASES = Arrays.stream(JobPhase.values())
        .filter(JobPhase::isTerminal)
        .map(Enum::name)
        .toList();

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final HealthCheckService healthCheckService;
    private final MigrationLockService lockService;
    private final CleaningRunner cleaningRunner;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final RewriteCoordinator rewriteCoordinator;

    /** {@code POST /jobs/{name}/health-check}. */
    public Mono<HealthCheckResult> healthCheck(String jobName) {
        return healthCheckService.healthCheck(jobName);
    }

    /** {@code GET /jobs/{name}/health-check/progress}. */
    public Mono<cn.litx.storagemigrator.web.dto.HealthCheckProgressView> healthCheckProgress(
        String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .map(job -> healthCheckService.healthCheckProgress(jobName));
    }

    /** {@code POST /jobs/{name}/confirm}. */
    public Mono<JobDetail> confirm(String jobName, ConfirmRequest request, String operator) {
        var req = request == null ? new ConfirmRequest() : request;
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.AWAITING_CONFIRM) {
                    return Mono.error(MigrationException.jobInvalidState(
                        phase == null ? null : phase.name(), "confirm", CONFIRM_PHASES));
                }
                return extensionOps.listRewriteItems(jobName)
                    .flatMap(rewriteItems -> {
                        var conflictNames = rewriteItems.stream()
                            .filter(item -> item.getStatus() != null
                                && item.getStatus().getState()
                                    == RewriteItemState.ROLLBACK_CONFLICT)
                            .map(ConfirmControlService::rewriteItemName)
                            .filter(Texts::isNotBlank)
                            .sorted()
                            .toList();
                        if (!conflictNames.isEmpty()) {
                            return Mono.error(MigrationException.jobInvalidStateWithRewriteItems(
                                phase.name(), "confirm", CONFIRM_PHASES, conflictNames));
                        }
                        var disposition = parseDisposition(req.getOldAttachmentDisposition());
                        if (disposition == null) {
                            return Mono.error(MigrationException.dispositionRequired(
                                "oldAttachmentDisposition", OLD_DISPOSITION_VALUES));
                        }
                        return extensionOps.listItems(jobName).flatMap(items ->
                            healthCheckService.evaluateAndPersist(jobName, job, items)
                                .flatMap(result -> validateHealthAndApply(jobName, job,
                                    items, disposition, req, result, operator)));
                    });
            });
    }

    private Mono<JobDetail> validateHealthAndApply(String jobName, MigrationJob job,
        List<MigrationItem> items, OldAttachmentDisposition disposition, ConfirmRequest request,
        HealthCheckResult result, String operator) {
        if (result.getFailures() != null && !result.getFailures().isEmpty()) {
            return Mono.error(MigrationException.confirmHealthCheckFailed(result.getFailures(),
                result.getUnverifiable(), result.getWarnings()));
        }
        if (result.getUnverifiable() != null && !result.getUnverifiable().isEmpty()
            && !Boolean.TRUE.equals(request.getAcknowledgeUnverifiableHealth())) {
            return Mono.error(MigrationException.unverifiableAckRequired(
                result.getUnverifiable()));
        }
        boolean rewrite = JobStatusCalculator.rewriteReferences(job);
        if (disposition == OldAttachmentDisposition.DELETE_OLD && !rewrite
            && !Boolean.TRUE.equals(request.getAcknowledgeOldLinksWillBreak())) {
            return Mono.error(MigrationException.ackRequired("acknowledgeOldLinksWillBreak"));
        }
        return applyDisposition(jobName, items, disposition, operator);
    }

    private Mono<JobDetail> applyDisposition(String jobName, List<MigrationItem> items,
        OldAttachmentDisposition disposition, String operator) {
        var by = Texts.defaultIfBlank(operator, "system");
        var now = Times.now();
        var targetCleanupState = disposition == OldAttachmentDisposition.KEEP_OLD
            ? OldAttachmentCleanupState.KEPT
            : OldAttachmentCleanupState.PENDING_CLEANUP;
        return markTransferredItems(jobName, items, targetCleanupState)
            .flatMap(updatedItems -> transitionJob(jobName, disposition, by, now, updatedItems))
            .flatMap(applied -> {
                if (!applied) {
                    return client.fetch(MigrationJob.class, jobName)
                        .map(JobStatusCalculator::phaseOf)
                        .defaultIfEmpty(JobPhase.COMPLETED)
                        .flatMap(latest -> Mono.error(MigrationException.jobInvalidState(
                            latest == null ? null : latest.name(), "confirm", CONFIRM_PHASES)));
                }
                log.info("Job {} confirmed {} by {}", jobName, disposition, by);
                if (disposition == OldAttachmentDisposition.KEEP_OLD) {
                    return finalizeTerminal(jobName).then(jobQueryService.detail(jobName, false));
                }
                return jobQueryService.detail(jobName, false)
                    .doOnNext(detail -> cleaningRunner.start(jobName));
            });
    }

    /**
     * Marks the transferred items already loaded by the confirm flow with the
     * cleanup state and returns the updated snapshot so the job transition can
     * persist derived counts without listing the items again.
     */
    private Mono<List<MigrationItem>> markTransferredItems(String jobName,
        List<MigrationItem> items, OldAttachmentCleanupState cleanupState) {
        return Flux.fromIterable(items)
            .concatMap(item -> {
                if (JobStatusCalculator.stateOf(item) != UploadState.TRANSFERRED) {
                    return Mono.just(item);
                }
                var name = item == null || item.getMetadata() == null
                    ? null : item.getMetadata().getName();
                if (Texts.isBlank(name)) {
                    return Mono.just(item);
                }
                return extensionOps.update(MigrationItem.class, name, current -> {
                        var status = current.ensureStatus();
                        if (status.getUploadState() != UploadState.TRANSFERRED) {
                            return;
                        }
                        status.setOldAttachmentCleanupState(cleanupState);
                        status.setOldAttachmentCleanupError(null);
                    }, ModelValidator::requireItem);
            })
            .collectList();
    }

    private Mono<Boolean> transitionJob(String jobName, OldAttachmentDisposition disposition,
        String operator, java.time.Instant now, List<MigrationItem> items) {
        var applied = new AtomicBoolean(false);
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                applied.set(false);
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.AWAITING_CONFIRM) {
                    return;
                }
                status.setOldAttachmentDisposition(disposition);
                status.setConfirmedBy(operator);
                status.setConfirmedAt(now);
                status.setPauseRequested(false);
                status.setLastProgressAt(now);
                if (disposition == OldAttachmentDisposition.KEEP_OLD) {
                    status.setPhase(JobPhase.COMPLETED);
                    status.setFinishedAt(now);
                } else {
                    status.setPhase(JobPhase.CLEANING);
                }
                JobStatusCalculator.applyCounts(status, items);
                applied.set(true);
            }, ModelValidator::requireJob)
            .map(updated -> applied.get());
    }

    private Mono<Void> finalizeTerminal(String jobName) {
        return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
            .then(Mono.fromRunnable(() -> {
                progressService.close(jobName);
                pauseCoordinator.remove(jobName);
                rewriteCoordinator.reset(jobName);
            }));
    }

    private static OldAttachmentDisposition parseDisposition(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        for (var candidate : OldAttachmentDisposition.values()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        return null;
    }

    private static String rewriteItemName(RewriteItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
