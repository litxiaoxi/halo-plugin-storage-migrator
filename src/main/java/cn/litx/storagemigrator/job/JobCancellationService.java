package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.CancelRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Acceptance of transfer-stage cancellation ({@code POST /jobs/{name}/cancel},
 * implementation §6.8 step 1). Validates phase and disposition, rejects jobs
 * that already have rewrite items (data anomaly), persists {@code CANCELLING}
 * with the audit fields using an optimistic lock, stops scheduling/aborts
 * in-flight uploads and delegates the convergence/finalization steps to
 * {@link CancellationRunner}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobCancellationService {

    static final List<String> CANCEL_PHASES = List.of(
        JobPhase.RUNNING.name(), JobPhase.PAUSED.name(), JobPhase.PARTIALLY_FAILED.name());
    private static final List<String> DISPOSITION_VALUES = List.of(
        NewAttachmentDisposition.KEEP_NEW.name(), NewAttachmentDisposition.DELETE_NEW.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final CancellationRunner cancellationRunner;

    public Mono<JobDetail> cancel(String jobName, CancelRequest request, String operator) {
        var disposition = parseDisposition(request);
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (!JobStatusCalculator.allowsCancel(job)) {
                    return Mono.error(invalidState(phase, "cancel"));
                }
                if (disposition == null) {
                    return Mono.error(MigrationException.dispositionRequired(
                        "newAttachmentDisposition", DISPOSITION_VALUES));
                }
                return ensureNoRewriteItems(jobName, phase)
                    .then(Mono.defer(() -> acceptCancel(jobName, disposition, operator)));
            });
    }

    private static NewAttachmentDisposition parseDisposition(CancelRequest request) {
        if (request == null) {
            return null;
        }
        var value = Texts.trimToNull(request.getNewAttachmentDisposition());
        if (value == null) {
            return null;
        }
        for (var candidate : NewAttachmentDisposition.values()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        return null;
    }

    private Mono<Void> ensureNoRewriteItems(String jobName, JobPhase phase) {
        return extensionOps.listRewriteItems(jobName).flatMap(items -> {
            if (items == null || items.isEmpty()) {
                return Mono.empty();
            }
            var names = items.stream()
                .map(item -> item.getMetadata() == null ? null : item.getMetadata().getName())
                .filter(Texts::isNotBlank)
                .toList();
            return Mono.error(MigrationException.jobInvalidStateWithRewriteItems(
                phase == null ? null : phase.name(), "cancel", CANCEL_PHASES, names));
        });
    }

    private Mono<JobDetail> acceptCancel(String jobName, NewAttachmentDisposition disposition,
        String operator) {
        var applied = new AtomicBoolean(false);
        var now = Times.now();
        var by = Texts.defaultIfBlank(operator, "system");
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                applied.set(false);
                var status = current.ensureStatus();
                if (!JobStatusCalculator.allowsCancel(current)) {
                    return;
                }
                var fromPhase = status.getPhase();
                status.setPhase(JobPhase.CANCELLING);
                status.setNewAttachmentDisposition(disposition);
                status.setCancelledBy(by);
                status.setCancelledAt(now);
                status.setCancelledFromPhase(fromPhase);
                status.setPauseRequested(false);
                status.setPausedAt(null);
                status.setPausedBy(null);
                status.setLastProgressAt(now);
                applied.set(true);
            }, ModelValidator::requireJob)
            .flatMap(updated -> {
                var status = updated.getStatus();
                if (!applied.get() || status == null
                    || status.getPhase() != JobPhase.CANCELLING) {
                    return client.fetch(MigrationJob.class, jobName)
                        .map(JobStatusCalculator::phaseOf)
                        .flatMap(latest -> Mono.<JobDetail>error(invalidState(latest, "cancel")))
                        .switchIfEmpty(Mono.defer(() -> Mono.<JobDetail>error(
                            invalidState(null, "cancel"))));
                }
                pauseCoordinator.markStopRequested(jobName);
                progressService.close(jobName);
                return jobQueryService.detail(jobName, false)
                    .doOnNext(detail -> cancellationRunner.start(jobName));
            });
    }

    private static MigrationException invalidState(JobPhase phase, String action) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), action,
            CANCEL_PHASES);
    }
}
