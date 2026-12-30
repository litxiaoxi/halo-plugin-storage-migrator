package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.time.Duration;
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
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background loop of {@code POST /jobs/{name}/cleanup-retry}: re-runs
 * retryable cleanup of a terminal job while holding the global lock with
 * purpose {@code CLEANUP_RETRY}, refreshing {@code lastHeartbeatAt} about
 * every 30 seconds and releasing the lock conditionally at the end. Any
 * per-item failure is only recorded and never blocks lock release
 * (implementation §6.6).
 *
 * <p>Covers new-attachment {@code targetCleanupState ∈ {PENDING, FAILED,
 * RETAINED_SHARED_OBJECT}} items, old-attachment {@code oldAttachmentCleanupState
 * ∈ {PENDING_CLEANUP, CLEANUP_FAILED, RETAINED_SHARED_OBJECT}} items for
 * {@code COMPLETED} jobs and for {@code ABORTED} jobs with
 * {@code oldAttachmentDisposition=DELETE_OLD}, and, for
 * {@code includeRetainedReferenced=true}, re-scans {@code RETAINED_REFERENCED}
 * old and new attachments before deleting them. Old attachments are always
 * re-scanned when the job has {@code rewriteReferences=true}. For
 * {@code ABORTED} jobs annotated target-policy residues are also removed.
 */
@Slf4j
@Service
public class CleanupRetryRunner {

    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final MigrationLockService lockService;
    private final AttachmentCleanupService cleanupService;
    private final AttachmentAccessor attachmentAccessor;
    private final CleanupRetryRegistry cleanupRetryRegistry;
    private final ReferenceScanService referenceScanService;
    private final Duration heartbeatInterval;
    private final BackgroundTaskRegistry backgroundTasks;

    private static final ConcurrentHashMap<String, Boolean> activeRuns = new ConcurrentHashMap<>();

    @Autowired
    public CleanupRetryRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        MigrationLockService lockService, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, CleanupRetryRegistry cleanupRetryRegistry,
        ReferenceScanService referenceScanService, BackgroundTaskRegistry backgroundTasks) {
        this(client, extensionOps, lockService, cleanupService, attachmentAccessor,
            cleanupRetryRegistry, referenceScanService, DEFAULT_HEARTBEAT_INTERVAL,
            backgroundTasks);
    }

    CleanupRetryRunner(ReactiveExtensionClient client, ExtensionOps extensionOps,
        MigrationLockService lockService, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, CleanupRetryRegistry cleanupRetryRegistry,
        ReferenceScanService referenceScanService, Duration heartbeatInterval,
        BackgroundTaskRegistry backgroundTasks) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.lockService = lockService;
        this.cleanupService = cleanupService;
        this.attachmentAccessor = attachmentAccessor;
        this.cleanupRetryRegistry = cleanupRetryRegistry;
        this.referenceScanService = referenceScanService;
        this.heartbeatInterval = heartbeatInterval;
        this.backgroundTasks = backgroundTasks;
    }

    /** Starts the cleanup loop in the background; no-op when already running or stopping. */
    public void start(String jobName, boolean includeRetainedReferenced, String operator) {
        if (Texts.isBlank(jobName) || backgroundTasks.isClosed()) {
            return;
        }
        if (activeRuns.putIfAbsent(jobName, Boolean.TRUE) != null) {
            return;
        }
        var subscription = new AtomicReference<Disposable>();
        var disposable = run(jobName, includeRetainedReferenced, operator)
            .doFinally(signal -> {
                activeRuns.remove(jobName);
                backgroundTasks.untrack(subscription.get());
            })
            .subscribe(null, error -> log.error("Cleanup retry loop failed for job {}: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    public boolean isActive(String jobName) {
        return jobName != null && activeRuns.containsKey(jobName);
    }

    /**
     * Runs one cleanup pass with concurrent heartbeat refresh, then releases
     * the lock conditionally and unregisters the job from the active registry.
     */
    public Mono<Void> run(String jobName, boolean includeRetainedReferenced, String operator) {
        return Mono.defer(() -> {
            var stopHeartbeat = Sinks.<Void>empty();
            Disposable heartbeat = Flux.interval(heartbeatInterval)
                .concatMap(tick -> refreshHeartbeat(jobName)
                    .onErrorResume(error -> Mono.empty()))
                .takeUntilOther(stopHeartbeat.asMono())
                .subscribe();
            return cleanupOnce(jobName, includeRetainedReferenced, operator)
                .onErrorResume(error -> {
                    log.warn("Cleanup retry pass failed for job {}: {}", jobName,
                        ErrorClassification.safeReason(error));
                    return Mono.empty();
                })
                .doFinally(signal -> {
                    stopHeartbeat.tryEmitEmpty();
                    heartbeat.dispose();
                })
                .then(Mono.defer(() -> lockService
                    .releaseBestEffort(jobName, LockPurpose.CLEANUP_RETRY)))
                .doFinally(signal -> cleanupRetryRegistry.unregister(jobName));
        });
    }

    /** Refreshes {@code lastHeartbeatAt} of a cleanup-retry lock owned by the job. */
    Mono<Void> refreshHeartbeat(String jobName) {
        return extensionOps.update(MigrationLock.class, MigrationConstants.LOCK_NAME, lock -> {
                var spec = lock.getSpec();
                if (spec != null && spec.getPurpose() == LockPurpose.CLEANUP_RETRY
                    && jobName.equals(spec.getActiveJobName())) {
                    spec.setLastHeartbeatAt(Times.now());
                }
            }, ModelValidator::requireLock)
            .then();
    }

    // ------------------------------------------------------------------ cleanup pass

    /** One idempotent cleanup pass for a terminal job. */
    public Mono<Void> cleanupOnce(String jobName, boolean includeRetainedReferenced,
        String operator) {
        return client.fetch(MigrationJob.class, jobName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()) {
                    return Mono.empty();
                }
                var job = jobOpt.get();
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase == null || !phase.isTerminal()) {
                    return Mono.empty();
                }
                var targetPolicy = job.getSpec() == null
                    ? null : job.getSpec().getTargetPolicyName();
                var rewrite = JobStatusCalculator.rewriteReferences(job);
                var oldDisposition = job.getStatus() == null
                    ? null : job.getStatus().getOldAttachmentDisposition();
                return extensionOps.listItems(jobName).flatMap(items -> {
                    boolean needScan = phase == JobPhase.ABORTED
                        || items.stream().anyMatch(this::needsAnnotatedLookup);
                    Mono<List<Attachment>> scan = needScan
                        ? attachmentAccessor.listByPolicy(targetPolicy).collectList()
                        : Mono.just(List.of());
                    return scan.flatMap(scanned -> {
                        var byMigratedFrom = indexByMigratedFrom(jobName, scanned);
                        var processedNames = new LinkedHashSet<String>();
                        var newUrlRefs = newRetainedUrlRefs(items, includeRetainedReferenced);
                        var oldUrlRefs = oldRetryUrlRefs(items, phase, oldDisposition, rewrite,
                            includeRetainedReferenced);
                        return scanReferencedOwners(newUrlRefs)
                            .flatMap(referencedNew -> scanReferencedOwners(oldUrlRefs)
                                .flatMap(referencedOld -> {
                                    var sharedCache = cleanupService.newSharedObjectCache();
                                    return Flux.fromIterable(items)
                                        .concatMap(item -> retryItemCleanup(jobName, item,
                                                targetPolicy, byMigratedFrom, processedNames,
                                                includeRetainedReferenced, referencedNew,
                                                sharedCache)
                                            .onErrorResume(error -> {
                                                log.warn(
                                                    "Cleanup retry failed for job {} item {}: {}",
                                                    jobName, itemName(item),
                                                    ErrorClassification.safeReason(error));
                                                return Mono.empty();
                                            }))
                                        .then(Mono.defer(() -> retryOldAttachments(jobName,
                                            phase, oldDisposition, rewrite, items,
                                            includeRetainedReferenced, referencedOld,
                                            sharedCache, operator)))
                                        .then(Mono.defer(() -> phase == JobPhase.ABORTED
                                            ? cleanupAnnotatedResidues(jobName, targetPolicy,
                                                items, scanned, processedNames, sharedCache,
                                                operator)
                                            : Mono.empty()));
                                }));
                    });
                }).then(Mono.defer(() -> refreshDerivedCounts(jobName)));
            });
    }

    /**
     * Persists refreshed item-derived counters/summaries after the pass so
     * status-only job detail reads reflect the new cleanup states.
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
                log.warn("Failed to refresh counts of job {} after cleanup retry: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private boolean needsAnnotatedLookup(MigrationItem item) {
        var status = item.getStatus();
        return status != null
            && JobStatusCalculator.isNewRetryable(status.getTargetCleanupState())
            && Texts.isBlank(status.getNewAttachmentName());
    }

    private Map<String, List<String>> newRetainedUrlRefs(List<MigrationItem> items,
        boolean includeRetainedReferenced) {
        var refs = new LinkedHashMap<String, List<String>>();
        for (var item : items) {
            var name = itemName(item);
            var status = item == null ? null : item.getStatus();
            if (Texts.isBlank(name) || status == null) {
                continue;
            }
            if (status.getTargetCleanupState() != TargetCleanupState.RETAINED_REFERENCED
                || !shouldRetryNew(status.getTargetCleanupState(),
                    includeRetainedReferenced)) {
                continue;
            }
            refs.put(name, newUrls(status));
        }
        return refs;
    }

    private Map<String, List<String>> oldRetryUrlRefs(List<MigrationItem> items, JobPhase phase,
        OldAttachmentDisposition oldDisposition, boolean rewrite,
        boolean includeRetainedReferenced) {
        var refs = new LinkedHashMap<String, List<String>>();
        for (var item : items) {
            if (!isOldRetryCandidate(item, phase, oldDisposition, includeRetainedReferenced)) {
                continue;
            }
            var name = itemName(item);
            var status = item.getStatus();
            var spec = item.getSpec();
            if (Texts.isBlank(name) || status == null || spec == null) {
                continue;
            }
            boolean scanReferences = rewrite
                || status.getOldAttachmentCleanupState()
                    == OldAttachmentCleanupState.RETAINED_REFERENCED;
            if (scanReferences) {
                refs.put(name, oldUrls(item));
            }
        }
        return refs;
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

    private Mono<Void> retryItemCleanup(String jobName, MigrationItem snapshot,
        String jobTargetPolicy, Map<String, List<Attachment>> byMigratedFrom,
        Set<String> processedNames, boolean includeRetainedReferenced,
        Set<String> referencedNew, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        var status = snapshot.getStatus();
        if (Texts.isBlank(name) || status == null
            || !shouldRetryNew(status.getTargetCleanupState(), includeRetainedReferenced)) {
            return Mono.empty();
        }
        var names = new LinkedHashSet<String>();
        if (Texts.isNotBlank(status.getNewAttachmentName())) {
            names.add(status.getNewAttachmentName());
        } else {
            for (var attachment : byMigratedFrom.getOrDefault(
                sourceAttachmentName(snapshot), List.of())) {
                var candidate = AttachmentAccessor.nameOf(attachment);
                if (Texts.isNotBlank(candidate)) {
                    names.add(candidate);
                }
            }
        }
        if (names.isEmpty()) {
            return Mono.empty();
        }
        var spec = snapshot.getSpec();
        var policy = spec != null && Texts.isNotBlank(spec.getTargetPolicyName())
            ? spec.getTargetPolicyName() : jobTargetPolicy;
        var first = names.iterator().next();
        boolean referenced = status.getTargetCleanupState()
                == TargetCleanupState.RETAINED_REFERENCED
            && referencedNew.contains(name);
        Mono<CleanupSummary> cleanup = referenced
            ? Mono.just(new CleanupSummary(TargetCleanupState.RETAINED_REFERENCED, null))
            : cleanupAll(policy, names, sharedCache);
        return cleanup.flatMap(summary -> {
            processedNames.addAll(names);
            var previous = new AtomicReference<TargetCleanupState>();
            var uploadState = new AtomicReference<UploadState>();
            var changed = new AtomicBoolean(false);
            return extensionOps.update(MigrationItem.class, name, current -> {
                    var itemStatus = current.ensureStatus();
                    if (!shouldRetryNew(itemStatus.getTargetCleanupState(),
                        includeRetainedReferenced)) {
                        return;
                    }
                    if (Texts.isBlank(itemStatus.getNewAttachmentName())) {
                        itemStatus.setNewAttachmentName(first);
                    }
                    if (summary.state() != null) {
                        previous.set(itemStatus.getTargetCleanupState());
                        uploadState.set(JobStatusCalculator.stateOf(current));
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

    private static boolean shouldRetryNew(TargetCleanupState state,
        boolean includeRetainedReferenced) {
        return JobStatusCalculator.isNewRetryable(state)
            || (includeRetainedReferenced && state == TargetCleanupState.RETAINED_REFERENCED);
    }

    // ------------------------------------------------------------------ old attachments

    private Mono<Void> retryOldAttachments(String jobName, JobPhase phase,
        OldAttachmentDisposition oldDisposition, boolean rewrite, List<MigrationItem> items,
        boolean includeRetainedReferenced, Set<String> referencedOld,
        AttachmentCleanupService.SharedObjectCache sharedCache, String operator) {
        return Flux.fromIterable(items)
            .filter(item -> isOldRetryCandidate(item, phase, oldDisposition,
                includeRetainedReferenced))
            .concatMap(item -> retryOldItemCleanup(jobName, item, rewrite, referencedOld,
                    sharedCache, operator)
                .onErrorResume(error -> {
                    log.warn("Cleanup retry failed for old attachment of job {} item {}: {}",
                        jobName, itemName(item), ErrorClassification.safeReason(error));
                    return Mono.empty();
                }))
            .then();
    }

    private static boolean isOldRetryCandidate(MigrationItem item, JobPhase phase,
        OldAttachmentDisposition oldDisposition, boolean includeRetainedReferenced) {
        if (JobStatusCalculator.stateOf(item) != UploadState.TRANSFERRED) {
            return false;
        }
        var status = item.getStatus();
        var oldState = status == null ? null : status.getOldAttachmentCleanupState();
        if (oldState == null) {
            return false;
        }
        if (includeRetainedReferenced
            && oldState == OldAttachmentCleanupState.RETAINED_REFERENCED) {
            return true;
        }
        return JobStatusCalculator.isOldRetryableForPhase(phase, oldDisposition, oldState);
    }

    private Mono<Void> retryOldItemCleanup(String jobName, MigrationItem snapshot,
        boolean rewrite, Set<String> referencedOld,
        AttachmentCleanupService.SharedObjectCache sharedCache, String operator) {
        var name = itemName(snapshot);
        var status = snapshot.getStatus();
        var spec = snapshot.getSpec();
        if (Texts.isBlank(name) || status == null || spec == null) {
            return Mono.empty();
        }
        var previousState = status.getOldAttachmentCleanupState();
        var oldName = spec.getAttachmentName();
        var sourcePolicy = spec.getSourcePolicyName();
        boolean scanReferences = rewrite
            || previousState == OldAttachmentCleanupState.RETAINED_REFERENCED;
        log.info("Cleanup retry for job {} old attachment {} (item {}, previousState={}) by {}",
            jobName, oldName, name, previousState, Texts.defaultIfBlank(operator, "system"));
        Mono<AttachmentCleanupService.OldCleanupResult> result =
            scanReferences && referencedOld.contains(name)
                ? Mono.just(new AttachmentCleanupService.OldCleanupResult(
                    OldAttachmentCleanupState.RETAINED_REFERENCED, null))
                : cleanupService.cleanupOldAttachmentChecked(sourcePolicy, oldName,
                    sharedCache);
        return result.flatMap(outcome -> {
            var previous = new AtomicReference<OldAttachmentCleanupState>();
            var changed = new AtomicBoolean(false);
            return extensionOps.update(MigrationItem.class, name, current -> {
                    var itemStatus = current.ensureStatus();
                    if (JobStatusCalculator.stateOf(current) != UploadState.TRANSFERRED) {
                        return;
                    }
                    if (itemStatus.getOldAttachmentCleanupState() != previousState) {
                        return;
                    }
                    if (outcome.state() != null) {
                        previous.set(itemStatus.getOldAttachmentCleanupState());
                        itemStatus.setOldAttachmentCleanupState(outcome.state());
                        itemStatus.setOldAttachmentCleanupError(outcome.error());
                        changed.set(true);
                    }
                }, ModelValidator::requireItem)
                .flatMap(updated -> changed.get()
                    ? JobStatusSync.applyOldCleanupTransition(extensionOps, jobName,
                        previous.get(), outcome.state())
                    : Mono.<Void>empty())
                .then();
        });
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
        return new java.util.ArrayList<>(urls);
    }

    private static List<String> newUrls(MigrationItem.Status status) {
        var urls = new LinkedHashSet<String>();
        if (status == null) {
            return List.of();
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
        return new java.util.ArrayList<>(urls);
    }

    // ------------------------------------------------------------------ ABORTED residues

    /**
     * ABORTED jobs: removes annotated target-policy attachments not recorded
     * as the new attachment of any TRANSFERRED item (implementation §6.6).
     */
    private Mono<Void> cleanupAnnotatedResidues(String jobName, String targetPolicy,
        List<MigrationItem> items, List<Attachment> scanned, Set<String> processedNames,
        AttachmentCleanupService.SharedObjectCache sharedCache, String operator) {
        var protectedNames = JobStatusCalculator.transferredNewAttachmentNames(items);
        var byOldAttachment = new LinkedHashMap<String, List<String>>();
        for (var attachment : scanned) {
            var name = AttachmentAccessor.nameOf(attachment);
            if (Texts.isBlank(name) || protectedNames.contains(name)
                || processedNames.contains(name)) {
                continue;
            }
            var annotations = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getAnnotations();
            if (annotations == null
                || !jobName.equals(annotations.get(MigrationConstants.ANNOTATION_MIGRATION_JOB))) {
                continue;
            }
            var migratedFrom = annotations.get(MigrationConstants.ANNOTATION_MIGRATED_FROM);
            var key = Texts.isBlank(migratedFrom) ? "" : migratedFrom;
            byOldAttachment.computeIfAbsent(key, ignored -> new java.util.ArrayList<>())
                .add(name);
        }
        if (byOldAttachment.isEmpty()) {
            return Mono.empty();
        }
        var residueCount = byOldAttachment.values().stream().mapToInt(List::size).sum();
        log.info("Cleanup retry for ABORTED job {} cleans {} annotated residual attachment(s) "
            + "(operator={})", jobName, residueCount, Texts.defaultIfBlank(operator, "system"));
        return Flux.fromIterable(byOldAttachment.entrySet())
            .concatMap(entry -> cleanupAll(targetPolicy, entry.getValue(), sharedCache)
                .flatMap(summary -> {
                    if (entry.getKey().isEmpty()) {
                        return Mono.empty();
                    }
                    var matching = items.stream()
                        .filter(item -> JobStatusCalculator.stateOf(item) != UploadState.TRANSFERRED)
                        .filter(item -> entry.getKey().equals(sourceAttachmentName(item)))
                        .findFirst();
                    if (matching.isEmpty()) {
                        return Mono.empty();
                    }
                    return attributeResidueCleanup(jobName, itemName(matching.get()),
                        entry.getValue(), summary);
                }))
            .then();
    }

    private Mono<Void> attributeResidueCleanup(String jobName, String itemName,
        List<String> names, CleanupSummary summary) {
        var previous = new AtomicReference<TargetCleanupState>();
        var uploadState = new AtomicReference<UploadState>();
        var changed = new AtomicBoolean(false);
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (Texts.isBlank(status.getNewAttachmentName()) && !names.isEmpty()) {
                    status.setNewAttachmentName(names.get(0));
                }
                if (summary.state() != null) {
                    previous.set(status.getTargetCleanupState());
                    uploadState.set(JobStatusCalculator.stateOf(current));
                    status.setTargetCleanupState(summary.state());
                    status.setTargetCleanupError(summary.error());
                    changed.set(true);
                }
            }, ModelValidator::requireItem)
            .flatMap(updated -> changed.get()
                ? JobStatusSync.applyTargetCleanupTransition(extensionOps, jobName,
                    uploadState.get(), previous.get(), summary.state())
                : Mono.<Void>empty())
            .onErrorResume(error -> Mono.empty())
            .then();
    }

    private Mono<CleanupSummary> cleanupAll(String policy, java.util.Collection<String> names,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var targets = names.stream()
            .filter(Texts::isNotBlank)
            .distinct()
            .toList();
        if (targets.isEmpty()) {
            return Mono.just(CleanupSummary.EMPTY);
        }
        return Flux.fromIterable(targets)
            .concatMap(attachmentName -> cleanupService
                .cleanupNewAttachmentChecked(policy, attachmentName, sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error)))))
            .collectList()
            .map(CleanupSummary::from);
    }

    private static Map<String, List<Attachment>> indexByMigratedFrom(String jobName,
        List<Attachment> attachments) {
        var index = new LinkedHashMap<String, List<Attachment>>();
        for (var attachment : attachments) {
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
                index.computeIfAbsent(migratedFrom, key -> new java.util.ArrayList<>())
                    .add(attachment);
            }
        }
        return index;
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static String sourceAttachmentName(MigrationItem item) {
        return item == null || item.getSpec() == null ? null : item.getSpec().getAttachmentName();
    }

    private record CleanupSummary(TargetCleanupState state, String error) {

        private static final CleanupSummary EMPTY = new CleanupSummary(null, null);

        private static CleanupSummary from(List<AttachmentCleanupService.CleanupResult> results) {
            if (results == null || results.isEmpty()) {
                return EMPTY;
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
            return EMPTY;
        }
    }
}
