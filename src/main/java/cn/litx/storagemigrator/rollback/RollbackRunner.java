package cn.litx.storagemigrator.rollback;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.InFlightConvergenceService;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.JobStatusSync;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.ResidualCleanupService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.job.UrlLedgerService;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.RollbackWarningsResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background driver for whole-job rollback (implementation §6.1):
 * <ul>
 *   <li>{@code ROLLING_BACK}: stops scheduling, converges in-flight uploads
 *       and in-flight record rewrites; rolls back each rewrite item by digest
 *       detection; cleans failed/abandoned residues; revokes ledger
 *       generations; re-checks old attachments and persists
 *       {@code rollbackWarnings}; then transitions to
 *       {@code ROLLBACK_AWAITING_CONFLICT}, {@code ROLLBACK_AWAITING_CHOICE}
 *       or {@code ROLLED_BACK}.</li>
 *   <li>{@code ROLLBACK_CLEANING}: for {@code DELETE_NEW}, runs the
 *       zero-reference scan, shared-object check and deletion per
 *       {@code TRANSFERRED} item, then transitions to {@code ROLLED_BACK}
 *       and releases the lock. Cleanup failures never block finalization and
 *       can be retried later via {@code cleanup-retry}.</li>
 * </ul>
 * Every pass is idempotent so startup/patrol recovery can safely re-run it.
 */
@Slf4j
@Service
public class RollbackRunner {

    public static final Duration DEFAULT_RETRY_DELAY = Duration.ofMillis(500);
    public static final Duration DEFAULT_ERROR_RETRY_DELAY = Duration.ofSeconds(1);

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final InFlightConvergenceService convergenceService;
    private final ResidualCleanupService residualCleanupService;
    private final RollbackWarningService warningService;
    private final RollbackItemProcessor itemProcessor;
    private final RewriteCoordinator rewriteCoordinator;
    private final UrlLedgerService ledgerService;
    private final MigrationLockService lockService;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final AttachmentCleanupService cleanupService;
    private final ReferenceScanService referenceScanService;
    private final AttachmentUrlService urlService;
    private final Duration rewriteWaitTimeout;
    private final Duration retryDelay;
    private final Duration errorRetryDelay;
    private final BackgroundTaskRegistry backgroundTasks;

    private static final ConcurrentHashMap<String, JobHandle> activeRuns = new ConcurrentHashMap<>();

    @Autowired
    public RollbackRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        InFlightConvergenceService convergenceService, ResidualCleanupService residualCleanupService,
        RollbackWarningService warningService, RollbackItemProcessor itemProcessor,
        RewriteCoordinator rewriteCoordinator, UrlLedgerService ledgerService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, AttachmentCleanupService cleanupService,
        ReferenceScanService referenceScanService, AttachmentUrlService urlService,
        BackgroundTaskRegistry backgroundTasks) {
        this(client, extensionOps, convergenceService, residualCleanupService, warningService,
            itemProcessor, rewriteCoordinator, ledgerService, lockService, progressService,
            pauseCoordinator, cleanupService, referenceScanService, urlService,
            RewriteCoordinator.DEFAULT_AWAIT_TIMEOUT, DEFAULT_RETRY_DELAY,
            DEFAULT_ERROR_RETRY_DELAY, backgroundTasks);
    }

    RollbackRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        InFlightConvergenceService convergenceService, ResidualCleanupService residualCleanupService,
        RollbackWarningService warningService, RollbackItemProcessor itemProcessor,
        RewriteCoordinator rewriteCoordinator, UrlLedgerService ledgerService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, AttachmentCleanupService cleanupService,
        ReferenceScanService referenceScanService, AttachmentUrlService urlService,
        Duration rewriteWaitTimeout, Duration retryDelay, Duration errorRetryDelay,
        BackgroundTaskRegistry backgroundTasks) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.convergenceService = convergenceService;
        this.residualCleanupService = residualCleanupService;
        this.warningService = warningService;
        this.itemProcessor = itemProcessor;
        this.rewriteCoordinator = rewriteCoordinator;
        this.ledgerService = ledgerService;
        this.lockService = lockService;
        this.progressService = progressService;
        this.pauseCoordinator = pauseCoordinator;
        this.cleanupService = cleanupService;
        this.referenceScanService = referenceScanService;
        this.urlService = urlService;
        this.rewriteWaitTimeout = rewriteWaitTimeout;
        this.retryDelay = retryDelay;
        this.errorRetryDelay = errorRetryDelay;
        this.backgroundTasks = backgroundTasks;
    }

    /** Starts the background rollback loop; no-op when already running or stopping. */
    public void start(String jobName) {
        if (Texts.isBlank(jobName) || backgroundTasks.isClosed()) {
            return;
        }
        var handle = new JobHandle();
        var existing = activeRuns.putIfAbsent(jobName, handle);
        if (existing != null) {
            existing.requestRerun();
            return;
        }
        var subscription = new AtomicReference<Disposable>();
        var disposable = runLoop(jobName, handle)
            .doFinally(signal -> {
                activeRuns.remove(jobName, handle);
                backgroundTasks.untrack(subscription.get());
                if (signal != SignalType.CANCEL && !backgroundTasks.isClosed()
                    && handle.consumeRerun()) {
                    start(jobName);
                }
            })
            .subscribe(null, error -> log.error("Rollback runner for job {} failed: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    /** Whether this process currently runs a rollback loop for the job. */
    public boolean isActive(String jobName) {
        return jobName != null && activeRuns.containsKey(jobName);
    }

    /**
     * Runs one synchronous pass and starts the background loop when the job
     * still needs further convergence. Errors are logged and left for the
     * background loop.
     */
    public Mono<Void> kick(String jobName) {
        return Mono.defer(() -> processOnce(jobName))
            .onErrorResume(error -> {
                log.warn("Rollback pass for job {} failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.just(false);
            })
            .doOnNext(done -> {
                if (!done) {
                    start(jobName);
                }
            })
            .then();
    }

    private Mono<Void> runLoop(String jobName, JobHandle handle) {
        return Mono.defer(() -> processOnce(jobName))
            .flatMap(done -> done ? Mono.empty()
                : Mono.delay(retryDelay).then(Mono.defer(() -> runLoop(jobName, handle))))
            .onErrorResume(error -> {
                log.warn("Rollback convergence for job {} failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return stillRollingBack(jobName)
                    .flatMap(continueLoop -> continueLoop
                        ? Mono.delay(errorRetryDelay)
                            .then(Mono.defer(() -> runLoop(jobName, handle)))
                        : Mono.empty());
            });
    }

    private Mono<Boolean> stillRollingBack(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .map(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                return phase == JobPhase.ROLLING_BACK
                    || phase == JobPhase.ROLLBACK_CLEANING;
            })
            .defaultIfEmpty(false)
            .onErrorResume(error -> Mono.just(false));
    }

    /**
     * One rollback pass. Returns true when the job left the rollback phases
     * handled here (or no longer needs work); false when convergence must be
     * retried.
     */
    public Mono<Boolean> processOnce(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()) {
                    return Mono.just(true);
                }
                var phase = JobStatusCalculator.phaseOf(jobOpt.get());
                if (phase == JobPhase.ROLLBACK_CLEANING) {
                    return runRollbackCleaning(jobName).thenReturn(true);
                }
                if (phase != JobPhase.ROLLING_BACK) {
                    return Mono.just(true);
                }
                return runRollingBackPass(jobName);
            });
    }

    // ------------------------------------------------------------------ ROLLING_BACK

    private Mono<Boolean> runRollingBackPass(String jobName) {
        pauseCoordinator.markStopRequested(jobName);
        rewriteCoordinator.requestStop(jobName);
        progressService.close(jobName);
        return convergenceService.converge(jobName)
            .flatMap(converged -> {
                if (!converged) {
                    return Mono.just(false);
                }
                return rewriteCoordinator.awaitIdle(jobName, rewriteWaitTimeout)
                    .flatMap(idle -> {
                        if (!idle) {
                            return Mono.just(false);
                        }
                        return processRollingBack(jobName);
                    });
            });
    }

    private Mono<Boolean> processRollingBack(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()
                    || JobStatusCalculator.phaseOf(jobOpt.get()) != JobPhase.ROLLING_BACK) {
                    return Mono.just(true);
                }
                var job = jobOpt.get();
                var inverse = itemProcessor.inverseReplacer(job);
                return processActionableItems(jobName, job, inverse)
                    .flatMap(hadError -> {
                        if (hadError) {
                            return Mono.just(false);
                        }
                        return residualCleanupService.cleanupFailedResiduals(jobName)
                            .onErrorResume(error -> {
                                log.warn("Residual cleanup during rollback of job {} failed: {}",
                                    jobName, ErrorClassification.safeReason(error));
                                return Mono.empty();
                            })
                            .then(Mono.defer(() -> ledgerService.revokeJobGenerations(jobName)))
                            .then()
                            .then(Mono.defer(() -> extensionOps.listItems(jobName)))
                            .flatMap(items -> warningService.evaluate(items)
                                .flatMap(evaluation -> persistChecks(jobName, items, evaluation)
                                    .then(persistWarnings(jobName, evaluation.result()))
                                    .then(finalizeRollingBack(jobName))
                                    .thenReturn(true)));
                    });
            });
    }

    private Mono<Boolean> processActionableItems(String jobName, MigrationJob job,
        UrlReplacer inverse) {
        return processItemsOnce(jobName, job, inverse)
            .flatMap(hadError -> {
                if (hadError) {
                    return Mono.just(true);
                }
                return extensionOps.listRewriteItems(jobName).flatMap(latest -> {
                    boolean actionable = latest.stream().anyMatch(RollbackRunner::isActionable);
                    if (!actionable) {
                        return Mono.just(false);
                    }
                    return processItemsOnce(jobName, job, inverse);
                });
            });
    }

    private static boolean isActionable(RewriteItem item) {
        var state = RollbackItemProcessor.stateOf(item);
        return state == RewriteItemState.REWRITTEN
            || state == RewriteItemState.WRITING
            || state == RewriteItemState.PENDING
            || state == RewriteItemState.FAILED;
    }

    private Mono<Boolean> processItemsOnce(String jobName, MigrationJob job, UrlReplacer inverse) {
        return extensionOps.listRewriteItems(jobName)
            .flatMap(items -> Flux.fromIterable(items)
                .filter(RollbackRunner::isActionable)
                .concatMap(item -> stillPhase(jobName, JobPhase.ROLLING_BACK)
                    .flatMap(still -> {
                        if (!still) {
                            return Mono.just(false);
                        }
                        return rollbackOneItem(jobName, job, item, inverse)
                            .thenReturn(false)
                            .onErrorResume(error -> {
                                log.warn("Rollback of rewrite item {} of job {} failed: {}",
                                    itemName(item), jobName,
                                    ErrorClassification.safeReason(error));
                                return Mono.just(true);
                            });
                    }))
                .reduce(false, (left, right) -> left || right));
    }

    private Mono<Void> rollbackOneItem(String jobName, MigrationJob job, RewriteItem item,
        UrlReplacer inverse) {
        var state = RollbackItemProcessor.stateOf(item);
        var name = itemName(item);
        Mono<RewriteItem> action;
        if (state == RewriteItemState.REWRITTEN) {
            action = itemProcessor.rollbackRewrittenUsing(inverse, item);
        } else if (state == RewriteItemState.WRITING) {
            action = itemProcessor.rollbackWritingUsing(inverse, item);
        } else {
            action = itemProcessor.markSkippedUnwritten(item);
        }
        return action.then();
    }

    private Mono<Void> persistChecks(String jobName, List<MigrationItem> items,
        RollbackWarningService.RollbackEvaluation evaluation) {
        return Flux.fromIterable(items)
            .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED)
            .concatMap(item -> {
                var name = itemName(item);
                SourceCheck check = evaluation.checksByItem().get(name);
                if (Texts.isBlank(name) || check == null) {
                    return Mono.empty();
                }
                return extensionOps.update(MigrationItem.class, name, current -> {
                        var status = current.ensureStatus();
                        if (status.getUploadState() != UploadState.TRANSFERRED) {
                            return;
                        }
                        status.setSourceCheck(check);
                    }, ModelValidator::requireItem)
                    .onErrorResume(error -> {
                        log.warn("Failed to persist source check for job {} item {}: {}",
                            jobName, name, ErrorClassification.safeReason(error));
                        return Mono.empty();
                    })
                    .then();
            })
            .then();
    }

    private Mono<Void> persistWarnings(String jobName, RollbackWarningsResult result) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.ROLLING_BACK) {
                    return;
                }
                status.setRollbackWarnings(new ArrayList<>(result.getWarnings()));
            }, ModelValidator::requireJob)
            .doOnNext(updated -> log.info(
                "Job {} rollback old-attachment check: {} warning(s) (operator={})",
                jobName, result.getWarnings().size(),
                updated.getStatus() == null ? null : updated.getStatus().getRollbackStartedBy()))
            .then();
    }

    private Mono<Void> finalizeRollingBack(String jobName) {
        return Mono.zip(extensionOps.listRewriteItems(jobName),
                extensionOps.listItems(jobName))
            .flatMap(tuple -> {
                var rewriteItems = tuple.getT1();
                var items = tuple.getT2();
                boolean hasConflict = rewriteItems.stream()
                    .anyMatch(RollbackItemProcessor::isRollbackConflict);
                boolean hasTransferred = items.stream()
                    .anyMatch(item -> JobStatusCalculator.stateOf(item)
                        == UploadState.TRANSFERRED);
                var target = hasConflict ? JobPhase.ROLLBACK_AWAITING_CONFLICT
                    : (hasTransferred ? JobPhase.ROLLBACK_AWAITING_CHOICE
                        : JobPhase.ROLLED_BACK);
                var applied = new AtomicBoolean(false);
                var now = Times.now();
                return extensionOps.update(MigrationJob.class, jobName, current -> {
                        applied.set(false);
                        var status = current.ensureStatus();
                        if (status.getPhase() != JobPhase.ROLLING_BACK) {
                            return;
                        }
                        status.setPhase(target);
                        status.setPauseRequested(false);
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
                            return Mono.just(true);
                        }
                        if (target == JobPhase.ROLLED_BACK) {
                            return finalizeTerminal(jobName).thenReturn(true);
                        }
                        return Mono.fromRunnable(() -> {
                            progressService.close(jobName);
                            rewriteCoordinator.reset(jobName);
                        }).thenReturn(true);
                    });
            })
            .then();
    }

    // ------------------------------------------------------------------ ROLLBACK_CLEANING

    private Mono<Void> runRollbackCleaning(String jobName) {
        return extensionOps.listItems(jobName)
            .flatMap(items -> {
                var candidates = new ArrayList<MigrationItem>();
                var urlsByItem = new LinkedHashMap<String, List<String>>();
                for (var item : items) {
                    if (!isPendingTargetCleanup(item) || Texts.isBlank(itemName(item))) {
                        continue;
                    }
                    candidates.add(item);
                    var status = item.getStatus();
                    if (Texts.isNotBlank(status.getNewAttachmentName())) {
                        urlsByItem.put(itemName(item), newUrls(status));
                    }
                }
                if (candidates.isEmpty()) {
                    return Mono.<Void>empty();
                }
                return scanReferencedOwners(urlsByItem)
                    .flatMap(referenced -> {
                        var sharedCache = cleanupService.newSharedObjectCache();
                        return Flux.fromIterable(candidates)
                            .concatMap(item -> cleanNewAttachmentIfStillCleaning(jobName, item,
                                    referenced.contains(itemName(item)), sharedCache)
                                .onErrorResume(error -> {
                                    log.warn("Rollback cleanup failed for job {} item {}: {}",
                                        jobName, itemName(item),
                                        ErrorClassification.safeReason(error));
                                    return Mono.empty();
                                }))
                            .then();
                    });
            })
            .then(Mono.defer(() -> extensionOps.listItems(jobName)))
            .flatMap(latest -> transitionRollbackComplete(jobName, latest));
    }

    private static boolean isPendingTargetCleanup(MigrationItem item) {
        var status = item == null ? null : item.getStatus();
        if (status == null
            || JobStatusCalculator.stateOf(item) != UploadState.TRANSFERRED) {
            return false;
        }
        var state = status.getTargetCleanupState();
        return state == null || state == TargetCleanupState.PENDING
            || state == TargetCleanupState.NONE;
    }

    private Mono<Set<String>> scanReferencedOwners(Map<String, List<String>> urlsByItem) {
        if (urlsByItem.isEmpty()) {
            return Mono.just(Set.of());
        }
        return referenceScanService.scanByName(urlsByItem)
            .flatMap(scan -> scan.hasErrors()
                ? Mono.error(ReferenceScanService.scanFailed(scan))
                : Mono.just(scan.matchedOwners()))
            .defaultIfEmpty(Set.of());
    }

    private static List<String> newUrls(MigrationItem.Status status) {
        var urls = new LinkedHashSet<String>();
        if (status == null) {
            return new ArrayList<>();
        }
        if (Texts.isNotBlank(status.getNewPermalink())) {
            urls.add(status.getNewPermalink());
        }
        if (status.getNewThumbnails() != null) {
            for (var url : status.getNewThumbnails().values()) {
                if (Texts.isNotBlank(url)) {
                    urls.add(url);
                }
            }
        }
        return new ArrayList<>(urls);
    }

    private Mono<Void> cleanNewAttachmentIfStillCleaning(String jobName, MigrationItem snapshot,
        boolean referenced, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        var status = snapshot.getStatus();
        if (Texts.isBlank(name) || status == null) {
            return Mono.empty();
        }
        var currentState = status.getTargetCleanupState();
        boolean pending = currentState == null || currentState == TargetCleanupState.PENDING
            || currentState == TargetCleanupState.NONE;
        if (!pending) {
            return Mono.empty();
        }
        return stillPhase(jobName, JobPhase.ROLLBACK_CLEANING)
            .flatMap(still -> {
                if (!still) {
                    return Mono.empty();
                }
                return cleanNewAttachment(jobName, snapshot, referenced, sharedCache);
            });
    }

    private Mono<Void> cleanNewAttachment(String jobName, MigrationItem snapshot,
        boolean referenced, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        var spec = snapshot.getSpec();
        var status = snapshot.getStatus();
        var newName = status == null ? null : status.getNewAttachmentName();
        if (Texts.isBlank(newName)) {
            return updateItemCleanup(jobName, name, TargetCleanupState.CLEANED, null);
        }
        if (referenced) {
            return updateItemCleanup(jobName, name, TargetCleanupState.RETAINED_REFERENCED,
                null);
        }
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        return cleanupService.cleanupNewAttachmentChecked(targetPolicy, newName, sharedCache)
            .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED,
                "cleanup_failed: " + ErrorClassification.safeReason(error))))
            .flatMap(result -> updateItemCleanup(jobName, name, result.state(),
                result.error()));
    }

    private Mono<Void> updateItemCleanup(String jobName, String itemName,
        TargetCleanupState state, String error) {
        if (Texts.isBlank(itemName)) {
            return Mono.empty();
        }
        var previous = new AtomicReference<TargetCleanupState>();
        var changed = new AtomicBoolean(false);
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (status.getUploadState() != UploadState.TRANSFERRED) {
                    return;
                }
                var currentState = status.getTargetCleanupState();
                if (currentState != null && currentState != TargetCleanupState.PENDING
                    && currentState != TargetCleanupState.NONE) {
                    return;
                }
                previous.set(currentState);
                status.setTargetCleanupState(state);
                status.setTargetCleanupError(error);
                changed.set(true);
            }, ModelValidator::requireItem)
            .flatMap(updated -> changed.get()
                ? JobStatusSync.applyTargetCleanupTransition(extensionOps, jobName,
                    UploadState.TRANSFERRED, previous.get(), state)
                : Mono.<Void>empty())
            .onErrorResume(failure -> {
                log.warn("Failed to persist cleanup state of item {}: {}", itemName,
                    ErrorClassification.safeReason(failure));
                return Mono.empty();
            })
            .then();
    }

    private Mono<Void> transitionRollbackComplete(String jobName, List<MigrationItem> items) {
        var applied = new AtomicBoolean(false);
        var now = Times.now();
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                applied.set(false);
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.ROLLBACK_CLEANING) {
                    return;
                }
                status.setPhase(JobPhase.ROLLED_BACK);
                status.setPauseRequested(false);
                status.setFinishedAt(now);
                status.setLastProgressAt(now);
                JobStatusCalculator.applyCounts(status, items);
                applied.set(true);
            }, ModelValidator::requireJob)
            .flatMap(updated -> {
                if (!applied.get()) {
                    return Mono.empty();
                }
                return finalizeTerminal(jobName);
            });
    }

    // ------------------------------------------------------------------ helpers

    private Mono<Boolean> stillPhase(String jobName, JobPhase expected) {
        return client.fetch(MigrationJob.class, jobName)
            .map(job -> JobStatusCalculator.phaseOf(job) == expected)
            .defaultIfEmpty(false)
            .onErrorResume(error -> Mono.just(false));
    }

    private Mono<Void> finalizeTerminal(String jobName) {
        return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
            .then(Mono.fromRunnable(() -> {
                progressService.close(jobName);
                pauseCoordinator.remove(jobName);
                rewriteCoordinator.reset(jobName);
            }));
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static String itemName(RewriteItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static final class JobHandle {

        private final AtomicBoolean rerun = new AtomicBoolean(false);

        private void requestRerun() {
            rerun.set(true);
        }

        private boolean consumeRerun() {
            return rerun.getAndSet(false);
        }
    }
}
