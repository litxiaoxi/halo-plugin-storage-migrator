package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteControlService;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.AbandonRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.RetryRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Transfer-stage control operations: pause, resume, retry failed items,
 * abandon failed items and the shared gate evaluation (including zero-success
 * auto-cancel). All job-level state transitions use optimistic-lock updates.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobControlService {

    private static final List<String> PAUSE_PHASES = List.of(JobPhase.RUNNING.name());
    private static final List<String> RESUME_PHASES = List.of(JobPhase.PAUSED.name());
    private static final List<String> RETRY_PHASES =
        List.of(JobPhase.RUNNING.name(), JobPhase.PARTIALLY_FAILED.name());
    private static final List<String> ABANDON_PHASES = List.of(JobPhase.RUNNING.name(),
        JobPhase.PAUSED.name(), JobPhase.PARTIALLY_FAILED.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final TransferRunner transferRunner;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final AttachmentCleanupService cleanupService;
    private final MigrationLockService lockService;
    private final RewriteControlService rewriteControlService;
    private final RewriteRunner rewriteRunner;

    // ------------------------------------------------------------------ pause/resume

    public Mono<JobDetail> pause(String jobName, String operator) {
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (phase != JobPhase.RUNNING) {
                return Mono.error(invalidState(phase, "pause", PAUSE_PHASES));
            }
            if (Boolean.TRUE.equals(job.getStatus().getPauseRequested())) {
                return jobQueryService.detail(jobName, false);
            }
            var applied = new AtomicBoolean(false);
            return extensionOps.update(MigrationJob.class, jobName, current -> {
                    applied.set(false);
                    var status = current.ensureStatus();
                    if (status.getPhase() != JobPhase.RUNNING) {
                        return;
                    }
                    status.setPauseRequested(true);
                    status.setLastProgressAt(Times.now());
                    applied.set(true);
                }, ModelValidator::requireJob)
                .flatMap(updated -> {
                    var status = updated.getStatus();
                    if (!applied.get() || status == null
                        || status.getPhase() != JobPhase.RUNNING) {
                        return jobQueryService.detail(jobName, false);
                    }
                    if (!Boolean.TRUE.equals(status.getPauseRequested())) {
                        // Another request already accepted the pause; idempotent.
                        return jobQueryService.detail(jobName, false);
                    }
                    pauseCoordinator.markPauseRequested(jobName, operator);
                    boolean idle = pauseCoordinator.withGate(jobName,
                        () -> progressService.inFlightCount(jobName) == 0);
                    if (!idle) {
                        // In-flight uploads settle first; the runner persists
                        // PAUSED once the last one finishes.
                        return jobQueryService.detail(jobName, false);
                    }
                    return transitionToPaused(jobName, operator)
                        .then(jobQueryService.detail(jobName, false));
                });
        });
    }

    public Mono<JobDetail> resume(String jobName, String operator) {
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (phase != JobPhase.PAUSED) {
                return Mono.error(invalidState(phase, "resume", RESUME_PHASES));
            }
            var applied = new AtomicBoolean(false);
            return extensionOps.update(MigrationJob.class, jobName, current -> {
                    applied.set(false);
                    var status = current.ensureStatus();
                    if (status.getPhase() != JobPhase.PAUSED) {
                        return;
                    }
                    status.setPhase(JobPhase.RUNNING);
                    status.setPauseRequested(false);
                    status.setPausedAt(null);
                    status.setPausedBy(null);
                    status.setLastProgressAt(Times.now());
                    applied.set(true);
                }, ModelValidator::requireJob)
                .flatMap(updated -> {
                    var status = updated.getStatus();
                    if (!applied.get() || status == null
                        || status.getPhase() != JobPhase.RUNNING) {
                        var current = status == null ? null : status.getPhase();
                        return Mono.error(invalidState(current, "resume", RESUME_PHASES));
                    }
                    pauseCoordinator.clearPauseRequested(jobName);
                    progressService.resetSpeedWindow(jobName);
                    transferRunner.start(jobName);
                    return jobQueryService.detail(jobName, false);
                });
        });
    }

    private Mono<Void> transitionToPaused(String jobName, String operator) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.RUNNING) {
                    return;
                }
                status.setPhase(JobPhase.PAUSED);
                status.setPauseRequested(false);
                status.setPausedAt(Times.now());
                status.setPausedBy(Texts.defaultIfBlank(operator, "system"));
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob)
            .flatMap(updated -> {
                var status = updated.getStatus();
                if (status != null && status.getPhase() == JobPhase.PAUSED) {
                    pauseCoordinator.clearPauseRequested(jobName);
                }
                return Mono.<Void>empty();
            });
    }

    // ------------------------------------------------------------------ retry

    public Mono<JobDetail> retry(String jobName, RetryRequest request, String operator) {
        var req = request == null ? new RetryRequest() : request;
        var itemName = Texts.trimToNull(req.getItemName());
        var rewriteItemName = Texts.trimToNull(req.getRewriteItemName());
        if (itemName != null && rewriteItemName != null) {
            return Mono.error(MigrationException.requestInvalid("rewriteItemName",
                "mutually_exclusive"));
        }
        if (rewriteItemName != null) {
            return rewriteControlService.retry(jobName, rewriteItemName, operator);
        }
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (itemName == null && phase == JobPhase.REWRITING) {
                return rewriteControlService.retry(jobName, null, operator);
            }
            if (phase != JobPhase.RUNNING && phase != JobPhase.PARTIALLY_FAILED) {
                return Mono.error(invalidState(phase, "retry", RETRY_PHASES));
            }
            return extensionOps.listItems(jobName).flatMap(items -> {
                var targets = new ArrayList<MigrationItem>();
                if (itemName != null) {
                    var target = items.stream()
                        .filter(item -> itemName.equals(itemName(item)))
                        .findFirst();
                    if (target.isEmpty()) {
                        return Mono.error(MigrationException.itemNotFound(jobName, itemName));
                    }
                    if (JobStatusCalculator.stateOf(target.get()) != UploadState.FAILED) {
                        return Mono.error(invalidState(phase, "retry", RETRY_PHASES));
                    }
                    targets.add(target.get());
                } else {
                    items.stream()
                        .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.FAILED)
                        .forEach(targets::add);
                    if (targets.isEmpty()) {
                        return Mono.error(invalidState(phase, "retry", RETRY_PHASES));
                    }
                }
                return Flux.fromIterable(targets)
                    .concatMap(item -> retryOneItem(jobName, item, phase))
                    .then(Mono.defer(() -> promotePhaseForRetry(jobName)))
                    .then(Mono.defer(() -> jobQueryService.refreshDerivedStatus(jobName)))
                    .then(Mono.defer(() -> {
                        transferRunner.start(jobName);
                        return jobQueryService.detail(jobName, false);
                    }));
            });
        });
    }

    private Mono<Void> retryOneItem(String jobName, MigrationItem snapshot, JobPhase phase) {
        var name = itemName(snapshot);
        var spec = snapshot.getSpec();
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        var newAttachmentName = snapshot.getStatus() == null
            ? null : snapshot.getStatus().getNewAttachmentName();
        Mono<AttachmentCleanupService.CleanupResult> cleanupMono =
            Texts.isBlank(newAttachmentName)
                ? Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.CLEANED, null))
                : cleanupService.cleanupNewAttachmentChecked(targetPolicy, newAttachmentName);
        return cleanupMono.flatMap(result -> {
            boolean cleaned = result.state() == TargetCleanupState.CLEANED
                || result.state() == TargetCleanupState.NONE;
            var applied = new AtomicBoolean(false);
            return extensionOps.update(MigrationItem.class, name, item -> {
                    applied.set(false);
                    var status = item.ensureStatus();
                    if (status.getUploadState() != UploadState.FAILED) {
                        return;
                    }
                    applied.set(true);
                    if (!cleaned) {
                        status.setTargetCleanupState(result.state());
                        status.setTargetCleanupError(result.error());
                        return;
                    }
                    status.setUploadState(UploadState.PENDING);
                    status.setNewAttachmentName(null);
                    status.setNewPermalink(null);
                    status.setNewThumbnails(null);
                    status.setVerifyStatus(null);
                    status.setVerifyError(null);
                    status.setError(null);
                    status.setSourceCheck(null);
                    status.setBytesTransferred(0L);
                    status.setTargetCleanupState(TargetCleanupState.NONE);
                    status.setTargetCleanupError(null);
                }, ModelValidator::requireItem)
                .flatMap(updated -> {
                    if (!applied.get()) {
                        return Mono.error(invalidState(phase, "retry", RETRY_PHASES));
                    }
                    var status = updated.getStatus();
                    if (cleaned) {
                        progressService.resetItem(jobName, name,
                            status == null ? null : status.getTotalBytes());
                        return Mono.<Void>empty();
                    }
                    var state = status == null || status.getTargetCleanupState() == null
                        ? TargetCleanupState.FAILED : status.getTargetCleanupState();
                    var error = status == null ? result.error() : status.getTargetCleanupError();
                    return Mono.error(MigrationException.cleanupPending(name, state.name(), error));
                });
        });
    }

    private Mono<Void> promotePhaseForRetry(String jobName) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() == JobPhase.PARTIALLY_FAILED) {
                    status.setPhase(JobPhase.RUNNING);
                    status.setLastProgressAt(Times.now());
                }
            }, ModelValidator::requireJob)
            .then();
    }

    // ------------------------------------------------------------------ abandon

    public Mono<JobDetail> abandon(String jobName, AbandonRequest request, String operator) {
        var req = request == null ? new AbandonRequest() : request;
        var requestedNames = req.getItemNames() == null ? List.<String>of()
            : req.getItemNames().stream().filter(Texts::isNotBlank).distinct().toList();
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (phase != JobPhase.RUNNING && phase != JobPhase.PAUSED
                && phase != JobPhase.PARTIALLY_FAILED) {
                return Mono.error(invalidState(phase, "abandon", ABANDON_PHASES));
            }
            return extensionOps.listItems(jobName).flatMap(items -> {
                var targets = selectAbandonTargets(jobName, items, requestedNames, phase);
                return Flux.fromIterable(targets)
                    .concatMap(item -> abandonOneItem(jobName, item, operator, phase))
                    .then(Mono.defer(() -> evaluateGate(jobName)))
                    .then(Mono.defer(() -> jobQueryService.detail(jobName, false)));
            });
        });
    }

    private List<MigrationItem> selectAbandonTargets(String jobName, List<MigrationItem> items,
        List<String> requestedNames, JobPhase phase) {
        if (requestedNames.isEmpty()) {
            var failed = items.stream()
                .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.FAILED)
                .toList();
            if (failed.isEmpty()) {
                throw invalidState(phase, "abandon", ABANDON_PHASES);
            }
            return failed;
        }
        var byName = new LinkedHashMap<String, MigrationItem>();
        for (var item : items) {
            byName.put(itemName(item), item);
        }
        var targets = new ArrayList<MigrationItem>();
        for (var name : requestedNames) {
            var item = byName.get(name);
            if (item == null) {
                throw MigrationException.itemNotFound(jobName, name);
            }
            if (JobStatusCalculator.stateOf(item) != UploadState.FAILED) {
                throw invalidState(phase, "abandon", ABANDON_PHASES);
            }
            targets.add(item);
        }
        return targets;
    }

    private Mono<Void> abandonOneItem(String jobName, MigrationItem snapshot, String operator,
        JobPhase phase) {
        var name = itemName(snapshot);
        var spec = snapshot.getSpec();
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        var newAttachmentName = snapshot.getStatus() == null
            ? null : snapshot.getStatus().getNewAttachmentName();
        Mono<AttachmentCleanupService.CleanupResult> cleanupMono =
            Texts.isBlank(newAttachmentName)
                ? Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.NONE, null))
                : cleanupService.cleanupNewAttachmentChecked(targetPolicy, newAttachmentName)
                    .onErrorResume(error -> {
                        log.warn("Best-effort residual cleanup failed for job {} item {}: {}",
                            jobName, name, ErrorClassification.safeReason(error));
                        return Mono.just(new AttachmentCleanupService.CleanupResult(
                            TargetCleanupState.FAILED, "cleanup_failed"));
                    });
        return cleanupMono.flatMap(result -> {
            var applied = new AtomicBoolean(false);
            return extensionOps.update(MigrationItem.class, name, item -> {
                    applied.set(false);
                    var status = item.ensureStatus();
                    if (status.getUploadState() != UploadState.FAILED) {
                        return;
                    }
                    applied.set(true);
                    if (result.state() != TargetCleanupState.NONE) {
                        status.setTargetCleanupState(result.state());
                        status.setTargetCleanupError(result.error());
                    }
                    status.setUploadState(UploadState.ABANDONED);
                    status.setAbandonedBy(operator);
                    status.setAbandonedAt(Times.now());
                }, ModelValidator::requireItem)
                .flatMap(updated -> {
                    if (!applied.get()) {
                        return Mono.error(invalidState(phase, "abandon", ABANDON_PHASES));
                    }
                    var status = updated.getStatus();
                    progressService.finishItem(jobName, name, UploadState.ABANDONED,
                        status == null ? null : status.getBytesTransferred(),
                        status == null ? null : status.getTotalBytes());
                    return Mono.<Void>empty();
                });
        });
    }

    // ------------------------------------------------------------------ gate

    /**
     * Re-evaluates persisted counters and the phase gate after an item
     * conclusion changed. Handles pause finalization, zero-success automatic
     * cancellation (including residue cleanup flags) and the transfer gate.
     */
    private Mono<Void> evaluateGate(String jobName) {
        return Mono.defer(() -> extensionOps.listItems(jobName)
            .flatMap(items -> client.fetch(MigrationJob.class, jobName)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                    "MigrationJob not found: " + jobName)))
                .flatMap(job -> {
                    var status = job.ensureStatus();
                    JobStatusCalculator.applyCounts(status, items);
                    status.setLastProgressAt(Times.now());
                    var phase = status.getPhase();
                    boolean pauseRequested = Boolean.TRUE.equals(status.getPauseRequested());
                    boolean hasPending = items.stream()
                        .anyMatch(item -> JobStatusCalculator.stateOf(item) == UploadState.PENDING);
                    boolean hasInFlight = items.stream()
                        .anyMatch(item -> JobStatusCalculator.isInFlight(
                            JobStatusCalculator.stateOf(item)));
                    boolean allConcluded = !hasPending && !hasInFlight;
                    JobPhase next = null;
                    if (phase == JobPhase.RUNNING) {
                        if (pauseRequested && !hasInFlight) {
                            status.setPhase(JobPhase.PAUSED);
                            status.setPauseRequested(false);
                            status.setPausedAt(Times.now());
                            status.setPausedBy(Texts.defaultIfBlank(
                                pauseCoordinator.requestedBy(jobName), "system"));
                        } else if (!pauseRequested && allConcluded) {
                            next = JobStatusCalculator.nextPhase(job, items).orElse(null);
                        }
                    } else if (phase == JobPhase.PAUSED) {
                        if (allConcluded) {
                            next = JobStatusCalculator.nextPhase(job, items).orElse(null);
                        }
                    } else if (phase == JobPhase.PARTIALLY_FAILED) {
                        if (allConcluded) {
                            next = JobStatusCalculator.nextPhase(job, items).orElse(null);
                        }
                    }
                    if (next != null) {
                        status.setPhase(next);
                        if (next == JobPhase.CANCELLED) {
                            status.setFinishedAt(Times.now());
                            status.setPauseRequested(false);
                        }
                    }
                    ModelValidator.requireJob(job);
                    return client.update(job);
                })
                .retryWhen(Retry.max(ExtensionOps.MAX_ATTEMPTS - 1)
                    .filter(ErrorClassification::isOptimisticConflict))
                .flatMap(updated -> afterGateTransition(jobName, updated)))
            .then());
    }

    private Mono<Void> afterGateTransition(String jobName, MigrationJob updated) {
        var phase = JobStatusCalculator.phaseOf(updated);
        if (phase == JobPhase.PAUSED) {
            pauseCoordinator.clearPauseRequested(jobName);
            return Mono.empty();
        }
        if (phase != null && phase != JobPhase.RUNNING) {
            progressService.close(jobName);
            pauseCoordinator.remove(jobName);
        }
        if (phase == JobPhase.REWRITING) {
            rewriteRunner.start(jobName);
        }
        if (phase != null && phase.isTerminal()) {
            return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION);
        }
        return Mono.empty();
    }

    // ------------------------------------------------------------------ helpers

    private Mono<MigrationJob> fetchJob(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)));
    }

    private static MigrationException invalidState(JobPhase phase, String action,
        List<String> allowedPhases) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), action,
            allowedPhases);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null
            : item.getMetadata().getName();
    }
}
