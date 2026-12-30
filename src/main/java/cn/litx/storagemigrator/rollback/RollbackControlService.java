package cn.litx.storagemigrator.rollback;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.model.ConflictAction;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.RewriteItemDetail;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Acceptance and control operations of rollback, conflict resolution, single
 * record rollback and rollback disposition (implementation §6.1/§6.2,
 * api.md §3.5/§3.7).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RollbackControlService {

    static final List<String> ROLLBACK_PHASES = List.of(
        JobPhase.RUNNING.name(), JobPhase.PAUSED.name(),
        JobPhase.PARTIALLY_FAILED.name(), JobPhase.REWRITING.name(),
        JobPhase.AWAITING_CONFIRM.name());
    static final List<String> RESOLVE_PHASES = List.of(
        JobPhase.ROLLBACK_AWAITING_CONFLICT.name(), JobPhase.AWAITING_CONFIRM.name());
    static final List<String> SINGLE_ROLLBACK_PHASES = List.of(
        JobPhase.AWAITING_CONFIRM.name());
    static final List<String> DISPOSITION_PHASES = List.of(
        JobPhase.ROLLBACK_AWAITING_CHOICE.name());
    private static final List<String> CONFLICT_ACTION_VALUES = List.of(
        ConflictAction.OVERWRITE.name(), ConflictAction.SKIP.name());
    private static final List<String> NEW_DISPOSITION_VALUES = List.of(
        NewAttachmentDisposition.KEEP_NEW.name(), NewAttachmentDisposition.DELETE_NEW.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final JobPauseCoordinator pauseCoordinator;
    private final RewriteCoordinator rewriteCoordinator;
    private final TransferProgressService progressService;
    private final MigrationLockService lockService;
    private final RollbackItemProcessor itemProcessor;
    private final RollbackRunner rollbackRunner;

    // ------------------------------------------------------------------ whole-job rollback

    /** Accepts {@code POST /jobs/{name}/rollback}. */
    public Mono<JobDetail> rollback(String jobName, String operator) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (!JobStatusCalculator.allowsRollback(job)) {
                    return Mono.error(invalidState(phase, "rollback", ROLLBACK_PHASES));
                }
                var applied = new AtomicBoolean(false);
                var by = Texts.defaultIfBlank(operator, "system");
                var now = Times.now();
                return extensionOps.update(MigrationJob.class, jobName, current -> {
                        applied.set(false);
                        if (!JobStatusCalculator.allowsRollback(current)) {
                            return;
                        }
                        var status = current.ensureStatus();
                        status.setPhase(JobPhase.ROLLING_BACK);
                        status.setRollbackStartedBy(by);
                        status.setRollbackStartedAt(now);
                        status.setPauseRequested(false);
                        status.setLastProgressAt(now);
                        applied.set(true);
                    }, ModelValidator::requireJob)
                    .flatMap(updated -> {
                        if (!applied.get()) {
                            return latestPhase(jobName).flatMap(latest -> Mono.<JobDetail>error(
                                invalidState(latest, "rollback", ROLLBACK_PHASES)));
                        }
                        log.info("Job {} rollback started by {}", jobName, by);
                        pauseCoordinator.markStopRequested(jobName);
                        rewriteCoordinator.requestStop(jobName);
                        progressService.close(jobName);
                        return rollbackRunner.kick(jobName)
                            .then(jobQueryService.detail(jobName, false));
                    });
            });
    }

    // ------------------------------------------------------------------ conflict resolution

    /** {@code POST /jobs/{name}/rollback-resolve}. */
    public Mono<JobDetail> resolveConflict(String jobName, String rewriteItemName,
        String actionRaw, String operator) {
        var targetName = Texts.trimToNull(rewriteItemName);
        if (targetName == null) {
            return Mono.error(MigrationException.requestInvalid("rewriteItemName", "required"));
        }
        var action = parseConflictAction(actionRaw);
        if (action == null) {
            return Mono.error(MigrationException.dispositionRequired(
                "action", CONFLICT_ACTION_VALUES));
        }
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.ROLLBACK_AWAITING_CONFLICT
                    && phase != JobPhase.AWAITING_CONFIRM) {
                    return Mono.error(invalidState(phase, "rollback-resolve", RESOLVE_PHASES));
                }
                return loadRewriteItem(jobName, targetName)
                    .flatMap(item -> {
                        if (RollbackItemProcessor.stateOf(item)
                            != RewriteItemState.ROLLBACK_CONFLICT) {
                            return Mono.error(invalidState(phase, "rollback-resolve",
                                RESOLVE_PHASES));
                        }
                        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                                .switchIfEmpty(Mono.error(
                                    () -> MigrationException.jobNotFound(jobName))))
                            .flatMap(latest -> itemProcessor
                                .applyConflictAction(latest, item, action))
                            .flatMap(updated -> {
                                log.info("Rollback conflict of job {} item {} resolved as {} "
                                        + "by {}", jobName, targetName, action,
                                    Texts.defaultIfBlank(operator, "system"));
                                if (phase == JobPhase.ROLLBACK_AWAITING_CONFLICT) {
                                    return finishWholeRollbackConflicts(jobName);
                                }
                                return refreshRewriteCounts(jobName)
                                    .then(jobQueryService.detail(jobName, false));
                            });
                    });
            });
    }

    private Mono<JobDetail> finishWholeRollbackConflicts(String jobName) {
        return Mono.zip(extensionOps.listRewriteItems(jobName),
                extensionOps.listItems(jobName))
            .flatMap(tuple -> {
                var rewriteItems = tuple.getT1();
                var items = tuple.getT2();
                boolean hasConflict = rewriteItems.stream()
                    .anyMatch(RollbackItemProcessor::isRollbackConflict);
                if (hasConflict) {
                    return refreshRewriteCounts(jobName)
                        .then(jobQueryService.detail(jobName, false));
                }
                boolean hasTransferred = items.stream()
                    .anyMatch(item -> JobStatusCalculator.stateOf(item)
                        == UploadState.TRANSFERRED);
                var target = hasTransferred ? JobPhase.ROLLBACK_AWAITING_CHOICE
                    : JobPhase.ROLLED_BACK;
                var applied = new AtomicBoolean(false);
                var now = Times.now();
                return extensionOps.update(MigrationJob.class, jobName, current -> {
                        applied.set(false);
                        var status = current.ensureStatus();
                        if (status.getPhase() != JobPhase.ROLLBACK_AWAITING_CONFLICT) {
                            return;
                        }
                        status.setPhase(target);
                        status.setLastProgressAt(now);
                        JobStatusCalculator.applyCounts(status, items);
                        JobStatusCalculator.applyRewriteCounts(status, rewriteItems);
                        if (target == JobPhase.ROLLED_BACK) {
                            status.setFinishedAt(now);
                        }
                        applied.set(true);
                    }, ModelValidator::requireJob)
                    .flatMap(updated -> {
                        if (!applied.get()) {
                            return jobQueryService.detail(jobName, false);
                        }
                        if (target == JobPhase.ROLLED_BACK) {
                            return finalizeTerminal(jobName)
                                .then(jobQueryService.detail(jobName, false));
                        }
                        return Mono.fromRunnable(() -> {
                            progressService.close(jobName);
                            rewriteCoordinator.reset(jobName);
                        }).then(jobQueryService.detail(jobName, false));
                    });
            });
    }

    // ------------------------------------------------------------------ single-record rollback

    /**
     * {@code POST /jobs/{name}/rewrite-items/{rewriteItemName}/rollback}.
     * Only valid in {@code AWAITING_CONFIRM} for a {@code REWRITTEN} or
     * {@code ROLLBACK_CONFLICT} item; does not change the job phase.
     */
    public Mono<RewriteItemDetail> rollbackRewriteItem(String jobName, String rewriteItemName,
        String conflictActionRaw, String operator) {
        var targetName = Texts.trimToNull(rewriteItemName);
        if (targetName == null) {
            return Mono.error(MigrationException.requestInvalid("rewriteItemName", "required"));
        }
        var action = parseConflictAction(conflictActionRaw);
        if (Texts.trimToNull(conflictActionRaw) != null && action == null) {
            return Mono.error(MigrationException.dispositionRequired(
                "conflictAction", CONFLICT_ACTION_VALUES));
        }
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.AWAITING_CONFIRM) {
                    return Mono.error(invalidState(phase, "rollback-rewrite-item",
                        SINGLE_ROLLBACK_PHASES));
                }
                return loadRewriteItem(jobName, targetName)
                    .flatMap(item -> {
                        var state = RollbackItemProcessor.stateOf(item);
                        if (state != RewriteItemState.REWRITTEN
                            && state != RewriteItemState.ROLLBACK_CONFLICT) {
                            return Mono.error(invalidState(phase, "rollback-rewrite-item",
                                SINGLE_ROLLBACK_PHASES));
                        }
                        if (state == RewriteItemState.REWRITTEN) {
                            return itemProcessor.rollbackRewritten(job, item)
                                .flatMap(updated -> {
                                    if (RollbackItemProcessor.stateOf(updated)
                                        == RewriteItemState.ROLLBACK_CONFLICT) {
                                        if (action == null) {
                                            return conflictError(targetName, updated);
                                        }
                                        return itemProcessor.applyConflictAction(job, updated,
                                                action)
                                            .flatMap(resolved -> afterSingleRollback(jobName,
                                                resolved));
                                    }
                                    return afterSingleRollback(jobName, updated);
                                });
                        }
                        if (action == null) {
                            return conflictError(targetName, item);
                        }
                        return itemProcessor.applyConflictAction(job, item, action)
                            .flatMap(resolved -> afterSingleRollback(jobName, resolved));
                    });
            })
            .doOnNext(detail -> log.info("Job {} rewrite item {} single rollback finished by {}",
                jobName, targetName, Texts.defaultIfBlank(operator, "system")));
    }

    private Mono<RewriteItemDetail> afterSingleRollback(String jobName, RewriteItem updated) {
        return refreshRewriteCounts(jobName)
            .thenReturn(JobQueryService.toRewriteItemDetail(updated));
    }

    private <T> Mono<T> conflictError(String rewriteItemName, RewriteItem item) {
        return Mono.error(MigrationException.rollbackConflict(rewriteItemName,
            RollbackItemProcessor.recordRef(item),
            RollbackItemProcessor.conflictDetails(item)));
    }

    // ------------------------------------------------------------------ rollback disposition

    /** {@code POST /jobs/{name}/rollback-disposition}. */
    public Mono<JobDetail> setRollbackDisposition(String jobName, String dispositionRaw,
        String operator) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.ROLLBACK_AWAITING_CHOICE) {
                    return Mono.error(invalidState(phase, "rollback-disposition",
                        DISPOSITION_PHASES));
                }
                var disposition = parseNewDisposition(dispositionRaw);
                if (disposition == null) {
                    return Mono.error(MigrationException.dispositionRequired(
                        "newAttachmentDisposition", NEW_DISPOSITION_VALUES));
                }
                var applied = new AtomicBoolean(false);
                var by = Texts.defaultIfBlank(operator, "system");
                var now = Times.now();
                return extensionOps.update(MigrationJob.class, jobName, current -> {
                        applied.set(false);
                        var status = current.ensureStatus();
                        if (status.getPhase() != JobPhase.ROLLBACK_AWAITING_CHOICE) {
                            return;
                        }
                        status.setNewAttachmentDisposition(disposition);
                        status.setRollbackDispositionBy(by);
                        status.setRollbackDispositionAt(now);
                        status.setLastProgressAt(now);
                        if (disposition == NewAttachmentDisposition.KEEP_NEW) {
                            status.setPhase(JobPhase.ROLLED_BACK);
                            status.setFinishedAt(now);
                        } else {
                            status.setPhase(JobPhase.ROLLBACK_CLEANING);
                        }
                        applied.set(true);
                    }, ModelValidator::requireJob)
                    .flatMap(updated -> {
                        if (!applied.get()) {
                            return latestPhase(jobName).flatMap(latest -> Mono.<JobDetail>error(
                                invalidState(latest, "rollback-disposition",
                                    DISPOSITION_PHASES)));
                        }
                        log.info("Job {} rollback disposition {} by {}", jobName,
                            disposition, by);
                        if (disposition == NewAttachmentDisposition.KEEP_NEW) {
                            return finalizeTerminal(jobName)
                                .then(jobQueryService.detail(jobName, false));
                        }
                        return markTransferredPendingCleanup(jobName)
                            .then(refreshCountsWhilePhase(jobName, JobPhase.ROLLBACK_CLEANING))
                            .then(jobQueryService.detail(jobName, false))
                            .doOnNext(detail -> rollbackRunner.start(jobName));
                    });
            });
    }

    private Mono<Void> markTransferredPendingCleanup(String jobName) {
        return extensionOps.listItems(jobName)
            .flatMap(items -> Flux.fromIterable(items)
                .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED)
                .concatMap(item -> {
                    var name = itemName(item);
                    if (Texts.isBlank(name)) {
                        return Mono.empty();
                    }
                    return extensionOps.update(MigrationItem.class, name, current -> {
                            var status = current.ensureStatus();
                            if (status.getUploadState() != UploadState.TRANSFERRED) {
                                return;
                            }
                            var currentState = status.getTargetCleanupState();
                            // The background rollback runner may already have
                            // cleaned this item once the phase flipped to
                            // ROLLBACK_CLEANING; never overwrite its conclusion.
                            if (currentState != null
                                && currentState != TargetCleanupState.NONE
                                && currentState != TargetCleanupState.PENDING) {
                                return;
                            }
                            status.setTargetCleanupState(TargetCleanupState.PENDING);
                            status.setTargetCleanupError(null);
                        }, ModelValidator::requireItem)
                        .then();
                })
                .then());
    }

    /**
     * Refreshes derived counters only while the job still owns the expected
     * phase, so a concurrent runner that already finalized the job does not get
     * its final counts overwritten with an earlier snapshot.
     */
    private Mono<Void> refreshCountsWhilePhase(String jobName, JobPhase expected) {
        return Mono.zip(extensionOps.listItems(jobName), extensionOps.listRewriteItems(jobName))
            .flatMap(tuple -> extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != expected) {
                    return;
                }
                JobStatusCalculator.applyCounts(status, tuple.getT1());
                JobStatusCalculator.applyRewriteCounts(status, tuple.getT2());
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob))
            .then();
    }

    // ------------------------------------------------------------------ helpers

    private Mono<RewriteItem> loadRewriteItem(String jobName, String rewriteItemName) {
        return client.fetch(RewriteItem.class, rewriteItemName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.error(MigrationException.rewriteItemNotFound(jobName,
                        rewriteItemName));
                }
                var item = optional.get();
                if (item.getSpec() == null || !jobName.equals(item.getSpec().getJobName())) {
                    return Mono.error(MigrationException.rewriteItemNotFound(jobName,
                        rewriteItemName));
                }
                return Mono.just(item);
            });
    }

    private Mono<MigrationJob> refreshRewriteCounts(String jobName) {
        return extensionOps.listRewriteItems(jobName)
            .flatMap(items -> extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                JobStatusCalculator.applyRewriteCounts(status, items);
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob));
    }

    private Mono<JobPhase> latestPhase(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .map(JobStatusCalculator::phaseOf)
            .defaultIfEmpty(JobPhase.ROLLED_BACK);
    }

    private Mono<Void> finalizeTerminal(String jobName) {
        return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
            .then(Mono.fromRunnable(() -> {
                progressService.close(jobName);
                pauseCoordinator.remove(jobName);
                rewriteCoordinator.reset(jobName);
            }));
    }

    private static ConflictAction parseConflictAction(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        for (var candidate : ConflictAction.values()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        return null;
    }

    private static NewAttachmentDisposition parseNewDisposition(String raw) {
        var value = Texts.trimToNull(raw);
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

    private static MigrationException invalidState(JobPhase phase, String action,
        List<String> allowedPhases) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), action,
            allowedPhases);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
