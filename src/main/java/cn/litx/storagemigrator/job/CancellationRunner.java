package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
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
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background convergence and finalization for cancelled jobs
 * (implementation §6.8 steps 2-5):
 * <ol>
 *   <li>converge in-flight uploads (shared {@link InFlightConvergenceService});</li>
 *   <li>clean residual new attachments of failed/abandoned items;</li>
 *   <li>revoke this job's URL ledger generations;</li>
 *   <li>finalize as CANCELLED (no transferred attachments or KEEP_NEW) or
 *       enter CANCEL_CLEANING and delete transferred new attachments
 *       (DELETE_NEW, shared-object aware, no reference-retention check).</li>
 * </ol>
 * Every pass is idempotent so P6 recovery can re-run {@link #convergeOnce}.
 */
@Slf4j
@Service
public class CancellationRunner {

    public static final Duration DEFAULT_RETRY_DELAY = Duration.ofMillis(500);
    public static final Duration DEFAULT_ERROR_RETRY_DELAY = Duration.ofSeconds(1);

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final InFlightConvergenceService convergenceService;
    private final AttachmentCleanupService cleanupService;
    private final AttachmentAccessor attachmentAccessor;
    private final UrlLedgerService ledgerService;
    private final MigrationLockService lockService;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final Duration retryDelay;
    private final Duration errorRetryDelay;
    private final BackgroundTaskRegistry backgroundTasks;

    private static final ConcurrentHashMap<String, JobHandle> activeRuns = new ConcurrentHashMap<>();

    @Autowired
    public CancellationRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        InFlightConvergenceService convergenceService, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, UrlLedgerService ledgerService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, BackgroundTaskRegistry backgroundTasks) {
        this(client, extensionOps, convergenceService, cleanupService, attachmentAccessor,
            ledgerService, lockService, progressService, pauseCoordinator,
            DEFAULT_RETRY_DELAY, DEFAULT_ERROR_RETRY_DELAY, backgroundTasks);
    }

    CancellationRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        InFlightConvergenceService convergenceService, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, UrlLedgerService ledgerService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, Duration retryDelay, Duration errorRetryDelay,
        BackgroundTaskRegistry backgroundTasks) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.convergenceService = convergenceService;
        this.cleanupService = cleanupService;
        this.attachmentAccessor = attachmentAccessor;
        this.ledgerService = ledgerService;
        this.lockService = lockService;
        this.progressService = progressService;
        this.pauseCoordinator = pauseCoordinator;
        this.retryDelay = retryDelay;
        this.errorRetryDelay = errorRetryDelay;
        this.backgroundTasks = backgroundTasks;
    }

    /** Starts the background cancellation loop; no-op when already running or stopping. */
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
            .subscribe(null, error -> log.error("Cancellation runner for job {} failed: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    /** Whether this process currently runs the cancellation loop of the job. */
    public boolean isActive(String jobName) {
        return jobName != null && activeRuns.containsKey(jobName);
    }

    private Mono<Void> runLoop(String jobName, JobHandle handle) {
        return Mono.defer(() -> convergeOnce(jobName))
            .flatMap(done -> {
                if (done) {
                    return Mono.empty();
                }
                return Mono.delay(retryDelay)
                    .then(Mono.defer(() -> runLoop(jobName, handle)));
            })
            .onErrorResume(error -> {
                log.warn("Cancellation convergence for job {} failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return stillCancelling(jobName)
                    .flatMap(continueLoop -> continueLoop
                        ? Mono.delay(errorRetryDelay)
                            .then(Mono.defer(() -> runLoop(jobName, handle)))
                        : Mono.empty());
            });
    }

    private Mono<Boolean> stillCancelling(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .map(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                return phase == JobPhase.CANCELLING || phase == JobPhase.CANCEL_CLEANING;
            })
            .defaultIfEmpty(false)
            .onErrorResume(error -> Mono.just(false));
    }

    /**
     * One convergence pass. Returns true when the job left the cancellation
     * phases (terminal or externally changed) and the loop can stop; false
     * when the job is still CANCELLING and convergence must be retried.
     */
    public Mono<Boolean> convergeOnce(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()) {
                    return Mono.just(true);
                }
                var job = jobOpt.get();
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase == JobPhase.CANCEL_CLEANING) {
                    return runCancelCleaning(jobName).thenReturn(true);
                }
                if (phase != JobPhase.CANCELLING) {
                    return Mono.just(true);
                }
                pauseCoordinator.markStopRequested(jobName);
                return convergenceService.converge(jobName)
                    .flatMap(converged -> {
                        if (!converged) {
                            return Mono.just(false);
                        }
                        return refreshDerivedCounts(jobName).then(finishCancelling(jobName));
                    });
            });
    }

    // ------------------------------------------------------------------ steps

    private Mono<Boolean> finishCancelling(String jobName) {
        return currentPhase(jobName).flatMap(phase -> {
            if (phase.isEmpty() || phase.get() != JobPhase.CANCELLING) {
                // Force-abort (or another flow) already moved the job away.
                return Mono.just(true);
            }
            return cleanupResidualItems(jobName)
                .then(Mono.defer(() -> ledgerService.revokeJobGenerations(jobName)))
                .then(Mono.defer(() -> Mono.zip(
                        extensionOps.listItems(jobName),
                        client.fetch(MigrationJob.class, jobName)
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                                "MigrationJob not found: " + jobName))))
                    .flatMap(tuple -> {
                        var items = tuple.getT1();
                        var job = tuple.getT2();
                        var status = job.ensureStatus();
                        if (status.getPhase() != JobPhase.CANCELLING) {
                            return Mono.just(true);
                        }
                        boolean anyTransferred = items.stream()
                            .anyMatch(item -> stateOf(item) == UploadState.TRANSFERRED);
                        if (!anyTransferred
                            || status.getNewAttachmentDisposition()
                                != NewAttachmentDisposition.DELETE_NEW) {
                            return transitionToCancelled(jobName, items)
                                .then(finalizeTerminal(jobName))
                                .thenReturn(true);
                        }
                        return enterCancelCleaning(jobName, items)
                            .then(Mono.defer(() -> runCancelCleaning(jobName)))
                            .thenReturn(true);
                    })));
        });
    }

    /**
     * Persists counts/summaries after in-flight convergence so lightweight
     * detail polling during CANCELLING reflects the settled item states.
     */
    private Mono<Void> refreshDerivedCounts(String jobName) {
        return extensionOps.listItems(jobName)
            .flatMap(items -> extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                JobStatusCalculator.applyCounts(status, items);
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob))
            .then()
            .onErrorResume(error -> {
                log.warn("Failed to refresh counts of job {} during cancellation: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private Mono<Optional<JobPhase>> currentPhase(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .map(job -> Optional.ofNullable(JobStatusCalculator.phaseOf(job)))
            .defaultIfEmpty(Optional.empty());
    }

    /** Cleans residual new attachments of FAILED/ABANDONED items, best effort. */
    private Mono<Void> cleanupResidualItems(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> extensionOps.listItems(jobName).flatMap(items -> {
                var failedLike = items.stream()
                    .filter(item -> {
                        var state = stateOf(item);
                        return state == UploadState.FAILED || state == UploadState.ABANDONED;
                    })
                    .toList();
                if (failedLike.isEmpty()) {
                    return Mono.<Void>empty();
                }
                var jobTargetPolicy = jobOpt.map(job -> job.getSpec() == null
                    ? null : job.getSpec().getTargetPolicyName()).orElse(null);
                var protectedNames = new LinkedHashSet<String>();
                for (var item : items) {
                    var status = item.getStatus();
                    if (stateOf(item) == UploadState.TRANSFERRED && status != null
                        && Texts.isNotBlank(status.getNewAttachmentName())) {
                        protectedNames.add(status.getNewAttachmentName());
                    }
                }
                return attachmentAccessor.listByPolicy(jobTargetPolicy)
                    .collectList()
                    .flatMap(attachments -> {
                        var residues = indexResidues(jobName, attachments, protectedNames);
                        var sharedCache = cleanupService.newSharedObjectCache();
                        return Flux.fromIterable(failedLike)
                            .concatMap(item -> cleanupResidualItem(jobName, item,
                                    jobTargetPolicy,
                                    residues.getOrDefault(sourceAttachmentName(item), List.of()),
                                    sharedCache)
                                .onErrorResume(error -> {
                                    log.warn("Residual cleanup failed for job {} item {}: {}",
                                        jobName, itemName(item),
                                        ErrorClassification.safeReason(error));
                                    return Mono.empty();
                                }))
                            .then();
                    });
            }))
            .then();
    }

    private Map<String, List<Attachment>> indexResidues(String jobName,
        List<Attachment> attachments, Set<String> protectedNames) {
        var index = new LinkedHashMap<String, List<Attachment>>();
        for (var attachment : attachments) {
            var name = attachmentName(attachment);
            if (Texts.isBlank(name) || protectedNames.contains(name)) {
                continue;
            }
            var annotations = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getAnnotations();
            if (annotations == null) {
                continue;
            }
            if (!jobName.equals(annotations.get(MigrationConstants.ANNOTATION_MIGRATION_JOB))) {
                continue;
            }
            var migratedFrom = annotations.get(MigrationConstants.ANNOTATION_MIGRATED_FROM);
            if (Texts.isNotBlank(migratedFrom)) {
                index.computeIfAbsent(migratedFrom, key -> new ArrayList<>()).add(attachment);
            }
        }
        return index;
    }

    private Mono<Void> cleanupResidualItem(String jobName, MigrationItem snapshot,
        String jobTargetPolicy, List<Attachment> scannedCandidates,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        var spec = snapshot.getSpec();
        var policy = spec != null && Texts.isNotBlank(spec.getTargetPolicyName())
            ? spec.getTargetPolicyName() : jobTargetPolicy;
        var status = snapshot.getStatus();
        var recordedName = status == null ? null : status.getNewAttachmentName();
        var names = new LinkedHashSet<String>();
        var scannedNames = new ArrayList<String>();
        for (var candidate : scannedCandidates) {
            var candidateName = attachmentName(candidate);
            if (Texts.isNotBlank(candidateName)) {
                scannedNames.add(candidateName);
                names.add(candidateName);
            }
        }
        if (Texts.isNotBlank(recordedName)) {
            names.add(recordedName);
        }
        if (names.isEmpty()) {
            return Mono.empty();
        }
        var currentState = status == null ? null : status.getTargetCleanupState();
        if (names.size() == 1 && Texts.isNotBlank(recordedName)
            && names.contains(recordedName)
            && (currentState == TargetCleanupState.CLEANED
                || currentState == TargetCleanupState.RETAINED_SHARED_OBJECT)) {
            return Mono.empty();
        }
        var nameToRecord = Texts.isNotBlank(recordedName) ? recordedName
            : (scannedNames.isEmpty() ? null : scannedNames.get(0));
        return Flux.fromIterable(names)
            .concatMap(attName -> cleanupService.cleanupNewAttachmentChecked(policy, attName,
                    sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error)))))
            .collectList()
            .flatMap(results -> {
                var summary = aggregate(results);
                var previous = new AtomicReference<TargetCleanupState>();
                var uploadState = new AtomicReference<UploadState>();
                var changed = new AtomicBoolean(false);
                return extensionOps.update(MigrationItem.class, name, current -> {
                        var itemStatus = current.ensureStatus();
                        var state = itemStatus.getUploadState();
                        if (state != UploadState.FAILED && state != UploadState.ABANDONED) {
                            return;
                        }
                        if (Texts.isBlank(itemStatus.getNewAttachmentName())
                            && Texts.isNotBlank(nameToRecord)) {
                            itemStatus.setNewAttachmentName(nameToRecord);
                        }
                        if (summary.state() != null) {
                            previous.set(itemStatus.getTargetCleanupState());
                            uploadState.set(state);
                            itemStatus.setTargetCleanupState(summary.state());
                            itemStatus.setTargetCleanupError(summary.error());
                            changed.set(true);
                        }
                    }, ModelValidator::requireItem)
                    .flatMap(updated -> changed.get()
                        ? JobStatusSync.applyTargetCleanupTransition(extensionOps, jobName,
                            uploadState.get(), previous.get(), summary.state())
                        : Mono.<Void>empty())
                    .then();
            });
    }

    private Mono<Void> enterCancelCleaning(String jobName, List<MigrationItem> items) {
        return Flux.fromIterable(items)
            .filter(item -> stateOf(item) == UploadState.TRANSFERRED)
            .concatMap(item -> markPendingCleanup(itemName(item)))
            .then(Mono.defer(() -> extensionOps.listItems(jobName)))
            .flatMap(latest -> extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() == JobPhase.CANCELLING) {
                    status.setPhase(JobPhase.CANCEL_CLEANING);
                    status.setLastProgressAt(Times.now());
                    JobStatusCalculator.applyCounts(status, latest);
                }
            }, ModelValidator::requireJob))
            .then();
    }

    private Mono<Void> markPendingCleanup(String itemName) {
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (status.getUploadState() != UploadState.TRANSFERRED) {
                    return;
                }
                status.setTargetCleanupState(TargetCleanupState.PENDING);
                status.setTargetCleanupError(null);
            }, ModelValidator::requireItem)
            .then();
    }

    private Mono<Void> runCancelCleaning(String jobName) {
        return currentPhase(jobName).flatMap(phase -> {
            if (phase.isEmpty() || phase.get() != JobPhase.CANCEL_CLEANING) {
                return Mono.empty();
            }
            return Mono.defer(() -> extensionOps.listItems(jobName))
                .flatMap(items -> {
                    var sharedCache = cleanupService.newSharedObjectCache();
                    return Flux.fromIterable(items)
                        .filter(item -> stateOf(item) == UploadState.TRANSFERRED)
                        .concatMap(item -> cleanTransferredItem(jobName, item, sharedCache)
                            .onErrorResume(error -> {
                                log.warn("Cancel cleanup failed for job {} item {}: {}", jobName,
                                    itemName(item), ErrorClassification.safeReason(error));
                                return Mono.empty();
                            }))
                        .then();
                })
                .then(Mono.defer(() -> extensionOps.listItems(jobName)))
                .flatMap(latest -> transitionToCancelled(jobName, latest))
                .then(finalizeTerminal(jobName));
        });
    }

    private Mono<Void> cleanTransferredItem(String jobName, MigrationItem snapshot,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        var spec = snapshot.getSpec();
        var policy = spec == null ? null : spec.getTargetPolicyName();
        var status = snapshot.getStatus();
        var newName = status == null ? null : status.getNewAttachmentName();
        Mono<AttachmentCleanupService.CleanupResult> cleanupMono = Texts.isBlank(newName)
            ? Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null))
            : cleanupService.cleanupNewAttachmentChecked(policy, newName, sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error))));
        return cleanupMono.flatMap(result -> {
            var previous = new AtomicReference<TargetCleanupState>();
            var changed = new AtomicBoolean(false);
            return extensionOps.update(MigrationItem.class, name, current -> {
                    var itemStatus = current.ensureStatus();
                    if (itemStatus.getUploadState() != UploadState.TRANSFERRED) {
                        return;
                    }
                    previous.set(itemStatus.getTargetCleanupState());
                    itemStatus.setTargetCleanupState(result.state());
                    itemStatus.setTargetCleanupError(result.error());
                    changed.set(true);
                }, ModelValidator::requireItem)
                .flatMap(updated -> changed.get()
                    ? JobStatusSync.applyTargetCleanupTransition(extensionOps, jobName,
                        UploadState.TRANSFERRED, previous.get(), result.state())
                    : Mono.<Void>empty())
                .then();
        });
    }

    private Mono<Void> transitionToCancelled(String jobName, List<MigrationItem> items) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                var phase = status.getPhase();
                if (phase != JobPhase.CANCELLING && phase != JobPhase.CANCEL_CLEANING) {
                    return;
                }
                var now = Times.now();
                status.setPhase(JobPhase.CANCELLED);
                status.setPauseRequested(false);
                status.setPausedAt(null);
                status.setPausedBy(null);
                status.setFinishedAt(now);
                status.setLastProgressAt(now);
                JobStatusCalculator.applyCounts(status, items);
            }, ModelValidator::requireJob)
            .then();
    }

    private Mono<Void> finalizeTerminal(String jobName) {
        return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
            .then(Mono.fromRunnable(() -> {
                progressService.close(jobName);
                pauseCoordinator.remove(jobName);
            }));
    }

    // ------------------------------------------------------------------ helpers

    private static CleanupSummary aggregate(
        List<AttachmentCleanupService.CleanupResult> results) {
        if (results == null || results.isEmpty()) {
            return new CleanupSummary(null, null);
        }
        for (var result : results) {
            if (result.state() == TargetCleanupState.FAILED) {
                return new CleanupSummary(TargetCleanupState.FAILED, result.error());
            }
        }
        for (var result : results) {
            if (result.state() == TargetCleanupState.RETAINED_SHARED_OBJECT) {
                return new CleanupSummary(TargetCleanupState.RETAINED_SHARED_OBJECT, null);
            }
        }
        for (var result : results) {
            if (result.state() == TargetCleanupState.CLEANED) {
                return new CleanupSummary(TargetCleanupState.CLEANED, null);
            }
        }
        return new CleanupSummary(null, null);
    }

    private static UploadState stateOf(MigrationItem item) {
        return JobStatusCalculator.stateOf(item);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static String attachmentName(Attachment attachment) {
        return attachment == null || attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
    }

    private static String sourceAttachmentName(MigrationItem item) {
        return item == null || item.getSpec() == null ? null : item.getSpec().getAttachmentName();
    }

    private record CleanupSummary(TargetCleanupState state, String error) {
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
