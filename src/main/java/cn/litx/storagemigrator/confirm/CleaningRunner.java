package cn.litx.storagemigrator.confirm;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.JobStatusSync;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background driver for {@code CLEANING} (implementation §6.4): processes each
 * {@code TRANSFERRED} item whose {@code oldAttachmentCleanupState} is
 * {@code PENDING_CLEANUP}:
 * <ul>
 *   <li>with {@code rewriteReferences=true}, runs a full zero-reference scan
 *       for the old attachment URLs first; any reference retains the record as
 *       {@code RETAINED_REFERENCED};</li>
 *   <li>otherwise delegates to {@link AttachmentCleanupService} which checks
 *       shared storage objects ({@code RETAINED_SHARED_OBJECT}), source policy
 *       availability ({@code CLEANUP_FAILED}/{@code OLD_POLICY_MISSING}) and
 *       deletes the record idempotently ({@code DELETED});</li>
 *   <li>once every item has a conclusion the job becomes {@code COMPLETED}
 *       and the global lock is released conditionally.</li>
 * </ul>
 * Every pass is idempotent so startup/patrol recovery can safely re-run it.
 */
@Slf4j
@Service
public class CleaningRunner {

    public static final Duration DEFAULT_RETRY_DELAY = Duration.ofMillis(500);
    public static final Duration DEFAULT_ERROR_RETRY_DELAY = Duration.ofSeconds(1);

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentCleanupService cleanupService;
    private final ReferenceScanService referenceScanService;
    private final MigrationLockService lockService;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final RewriteCoordinator rewriteCoordinator;
    private final Duration retryDelay;
    private final Duration errorRetryDelay;
    private final BackgroundTaskRegistry backgroundTasks;

    private static final ConcurrentHashMap<String, Boolean> activeRuns = new ConcurrentHashMap<>();

    @Autowired
    public CleaningRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        AttachmentCleanupService cleanupService, ReferenceScanService referenceScanService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, RewriteCoordinator rewriteCoordinator,
        BackgroundTaskRegistry backgroundTasks) {
        this(client, extensionOps, cleanupService, referenceScanService, lockService,
            progressService, pauseCoordinator, rewriteCoordinator, DEFAULT_RETRY_DELAY,
            DEFAULT_ERROR_RETRY_DELAY, backgroundTasks);
    }

    CleaningRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        AttachmentCleanupService cleanupService, ReferenceScanService referenceScanService,
        MigrationLockService lockService, TransferProgressService progressService,
        JobPauseCoordinator pauseCoordinator, RewriteCoordinator rewriteCoordinator,
        Duration retryDelay, Duration errorRetryDelay, BackgroundTaskRegistry backgroundTasks) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.cleanupService = cleanupService;
        this.referenceScanService = referenceScanService;
        this.lockService = lockService;
        this.progressService = progressService;
        this.pauseCoordinator = pauseCoordinator;
        this.rewriteCoordinator = rewriteCoordinator;
        this.retryDelay = retryDelay;
        this.errorRetryDelay = errorRetryDelay;
        this.backgroundTasks = backgroundTasks;
    }

    /** Starts the background cleaning loop; no-op when already running or stopping. */
    public void start(String jobName) {
        if (Texts.isBlank(jobName) || backgroundTasks.isClosed()) {
            return;
        }
        if (activeRuns.putIfAbsent(jobName, Boolean.TRUE) != null) {
            return;
        }
        var subscription = new AtomicReference<Disposable>();
        var disposable = runLoop(jobName)
            .doFinally(signal -> {
                activeRuns.remove(jobName);
                backgroundTasks.untrack(subscription.get());
            })
            .subscribe(null, error -> log.error("Cleaning runner for job {} failed: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    /** Whether this process currently runs a cleaning loop for the job. */
    public boolean isActive(String jobName) {
        return jobName != null && activeRuns.containsKey(jobName);
    }

    private Mono<Void> runLoop(String jobName) {
        return Mono.defer(() -> processOnce(jobName))
            .flatMap(done -> done ? Mono.empty()
                : Mono.delay(retryDelay).then(Mono.defer(() -> runLoop(jobName))))
            .onErrorResume(error -> {
                log.warn("Cleaning pass for job {} failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return stillCleaning(jobName)
                    .flatMap(continueLoop -> continueLoop
                        ? Mono.delay(errorRetryDelay)
                            .then(Mono.defer(() -> runLoop(jobName)))
                        : Mono.empty());
            });
    }

    private Mono<Boolean> stillCleaning(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .map(job -> JobStatusCalculator.phaseOf(job) == JobPhase.CLEANING)
            .defaultIfEmpty(false)
            .onErrorResume(error -> Mono.just(false));
    }

    /**
     * One idempotent cleaning pass. Returns true when the job left
     * {@code CLEANING} or was finalized; false when another pass is required.
     */
    public Mono<Boolean> processOnce(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()) {
                    return Mono.just(true);
                }
                var job = jobOpt.get();
                if (JobStatusCalculator.phaseOf(job) != JobPhase.CLEANING) {
                    return Mono.just(true);
                }
                return cleanPendingItems(jobName, job)
                    .then(Mono.defer(() -> extensionOps.listItems(jobName)))
                    .flatMap(items -> finalizeIfConcluded(jobName, items));
            });
    }

    private Mono<Void> cleanPendingItems(String jobName, MigrationJob job) {
        return extensionOps.listItems(jobName)
            .flatMap(items -> {
                var candidates = new ArrayList<MigrationItem>();
                for (var item : items) {
                    if (isPendingOldCleanup(item)) {
                        candidates.add(item);
                    }
                }
                if (candidates.isEmpty()) {
                    return Mono.<Void>empty();
                }
                return referencedOwners(job, candidates)
                    .flatMap(referenced -> {
                        var sharedCache = cleanupService.newSharedObjectCache();
                        return Flux.fromIterable(candidates)
                            .concatMap(item -> stillCleaning(jobName)
                                .flatMap(still -> {
                                    if (!still) {
                                        return Mono.empty();
                                    }
                                    return cleanItem(jobName, job, item,
                                            referenced.contains(itemName(item)), sharedCache)
                                        .onErrorResume(error -> {
                                            log.warn(
                                                "Old attachment cleanup failed for job {} item {}: {}",
                                                jobName, itemName(item),
                                                ErrorClassification.safeReason(error));
                                            return updateState(jobName, itemName(item),
                                                OldAttachmentCleanupState.CLEANUP_FAILED,
                                                "cleanup_failed: "
                                                    + ErrorClassification.safeReason(error));
                                        });
                                }))
                            .then();
                    });
            });
    }

    /**
     * Resolves which pending items' old attachments are still referenced with
     * a single full-site scan instead of one scan per item.
     */
    private Mono<Set<String>> referencedOwners(MigrationJob job,
        List<MigrationItem> pending) {
        if (!JobStatusCalculator.rewriteReferences(job)) {
            return Mono.just(Set.of());
        }
        var urlsByItem = new LinkedHashMap<String, List<String>>();
        for (var item : pending) {
            var name = itemName(item);
            if (Texts.isNotBlank(name)) {
                urlsByItem.put(name, oldUrls(item));
            }
        }
        if (urlsByItem.isEmpty()) {
            return Mono.just(Set.of());
        }
        return referenceScanService.scanByName(urlsByItem)
            .flatMap(scan -> scan.hasErrors()
                ? Mono.error(ReferenceScanService.scanFailed(scan))
                : Mono.just(scan.matchedOwners()));
    }

    private static boolean isPendingOldCleanup(MigrationItem item) {
        if (item == null || JobStatusCalculator.stateOf(item) != UploadState.TRANSFERRED) {
            return false;
        }
        var status = item.getStatus();
        return status != null
            && status.getOldAttachmentCleanupState() == OldAttachmentCleanupState.PENDING_CLEANUP;
    }

    private Mono<Void> cleanItem(String jobName, MigrationJob job, MigrationItem snapshot,
        boolean referenced, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        var spec = snapshot.getSpec();
        if (Texts.isBlank(name) || spec == null) {
            return Mono.empty();
        }
        var oldAttachmentName = spec.getAttachmentName();
        var sourcePolicy = Texts.firstNonBlank(spec.getSourcePolicyName(),
            job.getSpec() == null ? null : job.getSpec().getSourcePolicyName());
        if (referenced) {
            return updateState(jobName, name, OldAttachmentCleanupState.RETAINED_REFERENCED,
                null);
        }
        return cleanupService.cleanupOldAttachmentChecked(sourcePolicy, oldAttachmentName,
                sharedCache)
            .flatMap(result -> updateState(jobName, name, result.state(), result.error()));
    }

    private Mono<Void> updateState(String jobName, String itemName,
        OldAttachmentCleanupState state, String error) {
        if (Texts.isBlank(itemName) || state == null) {
            return Mono.empty();
        }
        var previous = new AtomicReference<OldAttachmentCleanupState>();
        var changed = new AtomicBoolean(false);
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (status.getUploadState() != UploadState.TRANSFERRED) {
                    return;
                }
                if (status.getOldAttachmentCleanupState()
                    != OldAttachmentCleanupState.PENDING_CLEANUP) {
                    return;
                }
                previous.set(status.getOldAttachmentCleanupState());
                status.setOldAttachmentCleanupState(state);
                status.setOldAttachmentCleanupError(error);
                changed.set(true);
            }, ModelValidator::requireItem)
            .flatMap(updated -> changed.get()
                ? JobStatusSync.applyOldCleanupTransition(extensionOps, jobName, previous.get(),
                    state)
                : Mono.<Void>empty());
    }

    private Mono<Boolean> finalizeIfConcluded(String jobName, List<MigrationItem> items) {
        boolean pendingRemaining = items != null && items.stream()
            .anyMatch(CleaningRunner::isPendingOldCleanup);
        if (pendingRemaining) {
            return Mono.just(false);
        }
        var applied = new AtomicBoolean(false);
        var now = Times.now();
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                applied.set(false);
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.CLEANING) {
                    return;
                }
                status.setPhase(JobPhase.COMPLETED);
                status.setPauseRequested(false);
                status.setFinishedAt(now);
                status.setLastProgressAt(now);
                JobStatusCalculator.applyCounts(status, items);
                applied.set(true);
            }, ModelValidator::requireJob)
            .flatMap(updated -> {
                if (!applied.get()) {
                    return Mono.just(true);
                }
                log.info("Job {} old-attachment cleanup completed", jobName);
                return finalizeTerminal(jobName).thenReturn(true);
            });
    }

    private Mono<Void> finalizeTerminal(String jobName) {
        return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
            .then(Mono.fromRunnable(() -> {
                progressService.close(jobName);
                pauseCoordinator.remove(jobName);
                rewriteCoordinator.reset(jobName);
            }));
    }

    static List<String> oldUrls(MigrationItem item) {
        var urls = new LinkedHashSet<String>();
        var spec = item == null ? null : item.getSpec();
        var snapshot = spec == null ? null : spec.getSourceSnapshot();
        if (snapshot != null) {
            if (Texts.isNotBlank(snapshot.getPermalink())) {
                urls.add(snapshot.getPermalink());
            }
            if (snapshot.getThumbnails() != null) {
                for (var url : snapshot.getThumbnails().values()) {
                    if (Texts.isNotBlank(url)) {
                        urls.add(url);
                    }
                }
            }
        }
        return new ArrayList<>(urls);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
