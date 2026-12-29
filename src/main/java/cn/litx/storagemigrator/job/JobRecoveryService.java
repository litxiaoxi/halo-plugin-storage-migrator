package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.confirm.CleaningRunner;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import cn.litx.storagemigrator.support.Times;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Idempotent phase-based recovery run from plugin startup and the ~60s
 * background patrol (implementation §7.3). Query endpoints never trigger
 * recovery.
 *
 * <p>Recovery resolves the single active job from the {@code MIGRATION} global
 * lock instead of scanning historical jobs, keeping every recovery side effect
 * inside the global mutual exclusion invariant.
 * <ul>
 *   <li>{@code RUNNING}: normalize a pause-finalizing job without in-flight
 *       uploads to {@code PAUSED}; otherwise redo a pending policy recheck,
 *       converge crash orphans (§4.5) and resume the transfer scheduler.</li>
 *   <li>{@code PAUSED}: clear a residual {@code pauseRequested} flag.</li>
 *   <li>{@code CANCELLING} / {@code CANCEL_CLEANING}: resume the cancellation
 *       convergence/finalization loop.</li>
 *   <li>{@code ROLLING_BACK} / {@code ROLLBACK_CLEANING}: resume the rollback
 *       convergence/finalization loop.</li>
 *   <li>Waiting phases ({@code PARTIALLY_FAILED}, {@code AWAITING_REWRITE_DECISION},
 *       {@code AWAITING_CONFIRM}, rollback waiting phases) stay untouched; later
 *       stages plug in their own handlers.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobRecoveryService {

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final MigrationLockService lockService;
    private final PolicyRecheckService policyRecheckService;
    private final OrphanRecoveryService orphanRecoveryService;
    private final TransferRunner transferRunner;
    private final CancellationRunner cancellationRunner;
    private final JobPauseCoordinator pauseCoordinator;
    private final TransferProgressService progressService;
    private final RewriteRunner rewriteRunner;
    private final RollbackRunner rollbackRunner;
    private final CleaningRunner cleaningRunner;

    /**
     * Recovers the job referenced by the global {@code MIGRATION} lock, if
     * any. The lock is the single source of truth for the active job, so the
     * startup/patrol pass never lists or scans historical jobs.
     */
    public Mono<Void> recoverActive() {
        return lockService.findLock()
            .flatMap(optional -> {
                var lock = optional.orElse(null);
                var spec = lock == null ? null : lock.getSpec();
                if (spec == null || spec.getPurpose() != LockPurpose.MIGRATION) {
                    return Mono.empty();
                }
                var activeJobName = spec.getActiveJobName();
                if (Texts.isBlank(activeJobName)) {
                    return Mono.empty();
                }
                return recoverJob(activeJobName, ownsMigrationLock(lock, activeJobName))
                    .onErrorResume(error -> {
                        log.warn("Recovery failed for job {}: {}", activeJobName,
                            ErrorClassification.safeReason(error));
                        return Mono.empty();
                    });
            })
            .then();
    }

    /** Recovers a single job according to its persisted phase. */
    public Mono<Void> recoverJob(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.empty();
        }
        return lockService.findLock()
            .map(optional -> ownsMigrationLock(optional.orElse(null), jobName))
            .defaultIfEmpty(false)
            .flatMap(owns -> recoverJob(jobName, owns))
            .then();
    }

    private Mono<Void> recoverJob(String jobName, boolean ownsMigrationLock) {
        return client.fetch(MigrationJob.class, jobName)
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase == null || phase.isTerminal()) {
                    return Mono.empty();
                }
                if (!ownsMigrationLock) {
                    log.debug("Skipping recovery for job {}: migration lock not owned",
                        jobName);
                    return Mono.empty();
                }
                return switch (phase) {
                    case RUNNING -> recoverRunning(jobName, job);
                    case PAUSED -> normalizePaused(jobName);
                    case CANCELLING, CANCEL_CLEANING -> resumeCancellation(jobName);
                    case REWRITING -> resumeRewriting(jobName);
                    case ROLLING_BACK, ROLLBACK_CLEANING -> resumeRollback(jobName);
                    case CLEANING -> resumeCleaning(jobName);
                    default -> Mono.empty();
                };
            })
            .then();
    }

    private static boolean ownsMigrationLock(MigrationLock lock, String jobName) {
        var spec = lock == null ? null : lock.getSpec();
        return spec != null && spec.getPurpose() == LockPurpose.MIGRATION
            && jobName.equals(spec.getActiveJobName());
    }

    // ------------------------------------------------------------------ RUNNING

    private Mono<Void> recoverRunning(String jobName, MigrationJob job) {
        if (transferRunner.isActive(jobName)) {
            return Mono.empty();
        }
        var status = job.getStatus();
        if (status != null && Boolean.TRUE.equals(status.getPauseRequested())) {
            boolean hasInFlight = !pauseCoordinator.inFlightItemNames(jobName).isEmpty()
                || progressService.inFlightCount(jobName) > 0;
            if (hasInFlight) {
                // In-flight uploads settle first; the runner persists PAUSED.
                return Mono.empty();
            }
            return normalizePauseFinalizing(jobName);
        }
        return policyRecheckService.ensureRechecked(jobName)
            .then(Mono.defer(() -> orphanRecoveryService.recoverOrphans(jobName)))
            .then(Mono.defer(() -> client.fetch(MigrationJob.class, jobName)))
            .flatMap(latest -> {
                var phase = JobStatusCalculator.phaseOf(latest);
                if (phase != JobPhase.RUNNING) {
                    return Mono.empty();
                }
                if (latest.getStatus() != null
                    && Boolean.TRUE.equals(latest.getStatus().getPauseRequested())) {
                    return Mono.empty();
                }
                transferRunner.start(jobName);
                return Mono.empty();
            });
    }

    private Mono<Void> normalizePauseFinalizing(String jobName) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.RUNNING
                    || !Boolean.TRUE.equals(status.getPauseRequested())) {
                    return;
                }
                var now = Times.now();
                status.setPhase(JobPhase.PAUSED);
                status.setPauseRequested(false);
                if (status.getPausedAt() == null) {
                    status.setPausedAt(now);
                }
                if (Texts.isBlank(status.getPausedBy())) {
                    status.setPausedBy(Texts.defaultIfBlank(
                        pauseCoordinator.requestedBy(jobName), "system"));
                }
                status.setLastProgressAt(now);
            }, ModelValidator::requireJob)
            .doOnNext(updated -> {
                if (JobStatusCalculator.phaseOf(updated) == JobPhase.PAUSED) {
                    pauseCoordinator.clearPauseRequested(jobName);
                    progressService.close(jobName);
                }
            })
            .then();
    }

    // ------------------------------------------------------------------ PAUSED

    private Mono<Void> normalizePaused(String jobName) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.PAUSED
                    || !Boolean.TRUE.equals(status.getPauseRequested())) {
                    return;
                }
                status.setPauseRequested(false);
                if (status.getPausedAt() == null) {
                    status.setPausedAt(Times.now());
                }
                if (Texts.isBlank(status.getPausedBy())) {
                    status.setPausedBy("system");
                }
            }, ModelValidator::requireJob)
            .then();
    }

    // ------------------------------------------------------------------ CANCELLATION

    private Mono<Void> resumeCancellation(String jobName) {
        if (!cancellationRunner.isActive(jobName)) {
            cancellationRunner.start(jobName);
        }
        return Mono.empty();
    }

    // ------------------------------------------------------------------ REWRITING

    private Mono<Void> resumeRewriting(String jobName) {
        if (!rewriteRunner.isActive(jobName)) {
            rewriteRunner.start(jobName);
        }
        return Mono.empty();
    }

    // ------------------------------------------------------------------ ROLLBACK

    private Mono<Void> resumeRollback(String jobName) {
        if (!rollbackRunner.isActive(jobName)) {
            rollbackRunner.start(jobName);
        }
        return Mono.empty();
    }

    // ------------------------------------------------------------------ CLEANING

    private Mono<Void> resumeCleaning(String jobName) {
        if (!cleaningRunner.isActive(jobName)) {
            cleaningRunner.start(jobName);
        }
        return Mono.empty();
    }

}
