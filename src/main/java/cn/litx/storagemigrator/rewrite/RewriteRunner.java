package cn.litx.storagemigrator.rewrite;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.RecordScanner;
import cn.litx.storagemigrator.scan.ScanOutcome;
import cn.litx.storagemigrator.support.Ids;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.util.retry.Retry;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background rewriting driver (implementation §5.2/§5.3):
 * <ul>
 *   <li>on entering {@code REWRITING}: freezes the URL mapping on the job
 *       (mapping conflicts abort without touching any record and collapse into
 *       the immediate rollback conclusion), rescans all non-excluded records
 *       and creates one {@code PENDING} {@code RewriteItem} per hit record;</li>
 *   <li>drains {@code PENDING} items with bounded concurrency and converges
 *       {@code WRITING} items (crash recovery); {@code FAILED} items wait for
 *       retry/exclude;</li>
 *   <li>when every rewrite item reached a conclusion, refreshes counters and
 *       transitions the job to {@code AWAITING_CONFIRM}.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RewriteRunner {

    public static final int REWRITE_CONCURRENCY = 3;

    /** Bounded parallelism for creating rewrite item records. */
    static final int CREATE_CONCURRENCY = 8;

    /** Minimum interval between throttled in-memory rewrite count persists. */
    private static final long COUNT_REFRESH_INTERVAL_MS = 2000L;

    static final String ERROR_MAPPING_CONFLICT = "MAPPING_CONFLICT";
    static final String ERROR_SCAN_FAILED = "SCAN_FAILED";
    static final String ERROR_SCAN_READ_FAILED = "SCAN_READ_FAILED";

    /** Attempts for retrying a failed record read before surfacing it. */
    private static final int SCAN_READ_ATTEMPTS = 3;

    /** Retries for an unexpected per-item processing error before marking FAILED. */
    private static final int PROCESS_ERROR_RETRIES = 2;
    private static final Duration PROCESS_ERROR_BACKOFF = Duration.ofMillis(100);

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final RecordScanner recordScanner;
    private final RewriteMappingBuilder mappingBuilder;
    private final RewriteItemProcessor itemProcessor;
    private final RewriteCoordinator coordinator;
    private final MigrationLockService lockService;
    private final AttachmentUrlService urlService;
    private final RollbackRunner rollbackRunner;
    private final BackgroundTaskRegistry backgroundTasks;

    private static final ConcurrentHashMap<String, JobHandle> activeRuns = new ConcurrentHashMap<>();

    /** Starts the background rewriting for a job; no-op when already running or stopping. */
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
            .subscribe(null, error -> log.error("Rewrite job {} runner failed: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    /** Whether this process currently runs the job's rewriter. */
    public boolean isActive(String jobName) {
        return activeRuns.containsKey(jobName);
    }

    private Mono<Void> runLoop(String jobName, JobHandle handle) {
        return processJob(jobName)
            .then(Mono.defer(() -> handle.consumeRerun()
                ? runLoop(jobName, handle) : Mono.empty()))
            .onErrorResume(error -> {
                log.error("Rewrite job {} runner failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    Mono<Void> processJob(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName))
            .flatMap(job -> {
                if (JobStatusCalculator.phaseOf(job) != JobPhase.REWRITING) {
                    return Mono.empty();
                }
                if (coordinator.isStopRequested(jobName)) {
                    return Mono.empty();
                }
                return initializeIfNeeded(job)
                    .then(Mono.defer(() -> drain(jobName, Set.of())))
                    .then(Mono.defer(() -> refreshAndEvaluate(jobName)));
            });
    }

    // ------------------------------------------------------------------ initialization

    private Mono<Void> initializeIfNeeded(MigrationJob job) {
        var status = job.getStatus();
        if (status != null && status.getRewriteMapping() != null) {
            return Mono.empty();
        }
        var jobName = jobName(job);
        return extensionOps.listItems(jobName)
            .flatMap(items -> mappingBuilder.build(items)
                .flatMap(result -> {
                    if (result.hasConflict()) {
                        return handleMappingConflict(jobName, result);
                    }
                    return freezeMappingAndCreateItems(jobName, items, result.entries());
                }));
    }

    private Mono<Void> handleMappingConflict(String jobName,
        RewriteMappingBuilder.MappingResult result) {
        log.warn("Rewrite job {} mapping conflict ({} old URLs); entering rollback",
            jobName, result.conflicts().size());
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.REWRITING) {
                    return;
                }
                status.setError(ErrorInfo.of(ERROR_MAPPING_CONFLICT,
                    "存在同一旧链接映射到多个新链接的冲突，未改写任何记录"));
                status.setPhase(JobPhase.ROLLING_BACK);
                status.setPauseRequested(false);
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob)
            .flatMap(updated -> JobStatusCalculator.phaseOf(updated) == JobPhase.ROLLING_BACK
                ? rollbackRunner.kick(jobName) : Mono.empty());
    }

    private Mono<Void> freezeMappingAndCreateItems(String jobName, List<MigrationItem> items,
        List<RewriteMappingEntry> entries) {
        var patternBuilder = RewriteMappingBuilder.patternBuilder(urlService.siteOrigin());
        var matcher = RewriteMappingBuilder.matcher(entries, patternBuilder);
        return createMissingItems(jobName, matcher)
            .then(extensionOps.update(MigrationJob.class, jobName, current -> {
                    var status = current.ensureStatus();
                    if (status.getPhase() != JobPhase.REWRITING) {
                        return;
                    }
                    if (status.getRewriteMapping() == null) {
                        status.setRewriteMapping(new ArrayList<>(entries));
                        status.setError(null);
                    }
                    status.setLastProgressAt(Times.now());
                }, ModelValidator::requireJob))
            .then(refreshCounts(jobName))
            .then();
    }

    private Mono<Void> createMissingItems(String jobName, UrlMatcher matcher) {
        if (matcher == null || matcher.isEmpty() || coordinator.isStopRequested(jobName)) {
            return Mono.empty();
        }
        return scanWithRetries(jobName, matcher).flatMap(outcomes -> {
                var modelErrors = outcomes.stream()
                    .filter(RewriteRunner::isWholeModelError)
                    .toList();
                if (!modelErrors.isEmpty()) {
                    // A whole model could not be listed: never freeze the mapping
                    // and proceed as if no records were affected.
                    return recordScanFailure(jobName, modelErrors)
                        .then(Mono.error(new RewriteScanException(
                            "rewrite preparation scan failed for job " + jobName)));
                }
                return extensionOps.listRewriteItems(jobName)
                    .flatMap(existing -> {
                        var existingKeys = existing.stream()
                            .map(RewriteRunner::recordKey)
                            .collect(Collectors.toCollection(LinkedHashSet::new));
                        var pending = outcomes.stream()
                            .filter(outcome -> outcome.hasHit() || outcome.failed())
                            .filter(outcome -> !isWholeModelError(outcome))
                            .filter(outcome -> !existingKeys.contains(key(
                                outcome.record().getGroup(),
                                outcome.record().getVersion(),
                                outcome.record().getKind(),
                                outcome.record().getName())))
                            .toList();
                        return Flux.fromIterable(pending)
                            .flatMap(outcome -> {
                                if (coordinator.isStopRequested(jobName)) {
                                    return Mono.empty();
                                }
                                var item = outcome.hasHit()
                                    ? buildRewriteItem(jobName, outcome)
                                    : buildScanFailedItem(jobName, outcome);
                                return client.create(item)
                                    .onErrorResume(error -> {
                                        if (ErrorClassification.isDuplicate(error)) {
                                            return Mono.empty();
                                        }
                                        return Mono.error(error);
                                    });
                            }, CREATE_CONCURRENCY)
                            .then();
                    });
            }).then();
    }

    /**
     * Scans all non-excluded records, keeping only hits and read failures so
     * memory stays bounded by actual matches. Failed per-record reads are
     * retried individually (up to {@link #SCAN_READ_ATTEMPTS} total attempts)
     * instead of rescanning the whole site; whole-model list failures are not
     * retried here and surface as {@code SCAN_FAILED}.
     */
    private Mono<List<ScanOutcome>> scanWithRetries(String jobName, UrlMatcher matcher) {
        return recordScanner.scan(matcher)
            .filter(outcome -> outcome.hasHit() || outcome.failed())
            .collectList()
            .flatMap(outcomes -> retryFailedRecords(jobName, matcher, outcomes, 1));
    }

    private Mono<List<ScanOutcome>> retryFailedRecords(String jobName, UrlMatcher matcher,
        List<ScanOutcome> outcomes, int attempt) {
        boolean hasRetryableError = outcomes.stream()
            .anyMatch(outcome -> outcome.failed() && !isWholeModelError(outcome));
        if (!hasRetryableError || attempt >= SCAN_READ_ATTEMPTS
            || coordinator.isStopRequested(jobName)) {
            return Mono.just(outcomes);
        }
        log.warn("Rewrite preparation scan for job {} attempt {} had read errors; "
            + "retrying failed records", jobName, attempt);
        return Flux.fromIterable(outcomes)
            .concatMap(outcome -> outcome.failed() && !isWholeModelError(outcome)
                ? recordScanner.scanOne(outcome.record(), matcher)
                : Mono.just(outcome))
            .collectList()
            .flatMap(retried -> retryFailedRecords(jobName, matcher, retried, attempt + 1));
    }

    private static boolean isWholeModelError(ScanOutcome outcome) {
        return outcome.failed() && outcome.record() != null
            && RecordScanner.WHOLE_MODEL_ERROR_RECORD_NAME.equals(outcome.record().getName());
    }

    private Mono<Void> recordScanFailure(String jobName, List<ScanOutcome> errors) {
        var summary = errors.stream()
            .limit(3)
            .map(outcome -> outcome.record().getGroup() + "/" + outcome.record().getVersion()
                + "/" + outcome.record().getKind() + ": "
                + Texts.defaultIfBlank(outcome.errorMessage(), "read_failed"))
            .collect(Collectors.joining("; "));
        log.warn("Rewrite preparation scan for job {} failed to list models: {}", jobName, summary);
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() != JobPhase.REWRITING
                    || status.getRewriteMapping() != null) {
                    return;
                }
                status.setError(ErrorInfo.of(ERROR_SCAN_FAILED, "改写前扫描失败: " + summary));
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob)
            .then();
    }

    private static RewriteItem buildScanFailedItem(String jobName, ScanOutcome outcome) {
        var ref = outcome.record();
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(Ids.named("rewriteitem"));
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName(jobName);
        spec.setGroup(ref.getGroup() == null ? "" : ref.getGroup());
        spec.setVersion(ref.getVersion());
        spec.setKind(ref.getKind());
        spec.setName(ref.getName());
        spec.setAffectedAttachmentNames(new ArrayList<>());
        var status = item.ensureStatus();
        status.setState(RewriteItemState.FAILED);
        status.setReplacedCount(0);
        status.setError(ErrorInfo.of(ERROR_SCAN_READ_FAILED,
            "扫描记录失败: " + Texts.defaultIfBlank(outcome.errorMessage(), "read_failed")));
        ModelValidator.requireRewriteItem(item);
        return item;
    }

    static final class RewriteScanException extends RuntimeException {

        RewriteScanException(String message) {
            super(message);
        }
    }

    private static RewriteItem buildRewriteItem(String jobName, ScanOutcome outcome) {
        var scanned = outcome.hit();
        var ref = scanned.record();
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(Ids.named("rewriteitem"));
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName(jobName);
        spec.setGroup(ref.getGroup() == null ? "" : ref.getGroup());
        spec.setVersion(ref.getVersion());
        spec.setKind(ref.getKind());
        spec.setName(ref.getName());
        spec.setDisplayLabel(scanned.displayLabel());
        spec.setPermalink(scanned.permalink());
        var affected = new LinkedHashSet<String>();
        scanned.fields().forEach(field -> affected.addAll(field.attachmentNames()));
        spec.setAffectedAttachmentNames(new ArrayList<>(affected));
        var status = item.ensureStatus();
        status.setState(RewriteItemState.PENDING);
        status.setReplacedCount(0);
        ModelValidator.requireRewriteItem(item);
        return item;
    }

    // ------------------------------------------------------------------ draining

    private Mono<Void> drain(String jobName, Set<String> previousPending) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName))
            .flatMap(job -> {
                if (JobStatusCalculator.phaseOf(job) != JobPhase.REWRITING
                    || coordinator.isStopRequested(jobName)) {
                    return Mono.empty();
                }
                return extensionOps.listRewriteItems(jobName).flatMap(items -> {
                    var targets = items.stream()
                        .filter(item -> {
                            var state = JobStatusCalculator.rewriteStateOf(item);
                            return state == RewriteItemState.PENDING
                                || state == RewriteItemState.WRITING;
                        })
                        .toList();
                    if (targets.isEmpty()) {
                        return Mono.empty();
                    }
                    var names = targets.stream()
                        .map(RewriteRunner::itemName)
                        .collect(Collectors.toSet());
                    if (names.equals(previousPending)) {
                        return Mono.empty();
                    }
                    var replacer = replacerFor(job);
                    var states = new ConcurrentHashMap<String, RewriteItemState>();
                    for (var item : items) {
                        var itemKey = itemName(item);
                        var state = JobStatusCalculator.rewriteStateOf(item);
                        if (Texts.isNotBlank(itemKey) && state != null) {
                            states.put(itemKey, state);
                        }
                    }
                    var lastCountRefresh = new AtomicLong(0L);
                    return Flux.fromIterable(targets)
                        .flatMap(item -> {
                            var name = itemName(item);
                            return Mono.defer(() -> {
                                if (!coordinator.tryStart(jobName, name)) {
                                    return Mono.empty();
                                }
                                return itemProcessor.process(jobName, item, replacer)
                                    .retryWhen(Retry.backoff(PROCESS_ERROR_RETRIES,
                                            PROCESS_ERROR_BACKOFF)
                                        .filter(error -> !coordinator.isStopRequested(jobName)))
                                    .doOnNext(updated -> {
                                        var updatedName = itemName(updated);
                                        var updatedState = updated == null
                                            || updated.getStatus() == null
                                            ? null : updated.getStatus().getState();
                                        if (Texts.isNotBlank(updatedName)
                                            && updatedState != null) {
                                            states.put(updatedName, updatedState);
                                        }
                                    })
                                    .then(Mono.defer(() -> refreshCountsThrottled(jobName,
                                        states, lastCountRefresh)))
                                    .onErrorResume(error -> {
                                        if (coordinator.isStopRequested(jobName)) {
                                            // Rollback/force-abort owns convergence now; leave
                                            // the item state untouched (WRITING intent stays).
                                            log.info("Rewrite item {} of job {} interrupted by "
                                                + "stop request", name, jobName);
                                            return Mono.empty();
                                        }
                                        log.warn("Rewrite item {} of job {} failed: {}",
                                            name, jobName,
                                            ErrorClassification.safeReason(error));
                                        return itemProcessor.failAfterError(name, error)
                                            .doOnNext(failed -> {
                                                var failedState = failed == null
                                                    || failed.getStatus() == null
                                                    ? null : failed.getStatus().getState();
                                                if (failedState != null) {
                                                    states.put(name, failedState);
                                                }
                                            })
                                            .then(Mono.defer(() -> refreshCountsThrottled(jobName,
                                                states, lastCountRefresh)));
                                    })
                                    // Registered in-flight must stay until the failure state is
                                    // persisted so rollback's awaitIdle cannot race it.
                                    .doFinally(signal -> coordinator.finish(jobName, name));
                            });
                        }, REWRITE_CONCURRENCY)
                        .then(Mono.defer(() -> refreshCountsBestEffort(jobName)))
                        .then(Mono.defer(() -> drain(jobName, names)));
                });
            });
    }

    /**
     * Persists rewrite counters from the in-memory state map at most once per
     * interval, so status-only polling stays reasonably fresh during long
     * batches without listing rewrite items after every item.
     */
    private Mono<Void> refreshCountsThrottled(String jobName,
        Map<String, RewriteItemState> states, AtomicLong lastRefresh) {
        long now = System.currentTimeMillis();
        long last = lastRefresh.get();
        if (now - last < COUNT_REFRESH_INTERVAL_MS || !lastRefresh.compareAndSet(last, now)) {
            return Mono.empty();
        }
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                JobStatusCalculator.applyRewriteStates(status, states.values());
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob)
            .onErrorResume(error -> {
                log.warn("Failed to refresh rewrite counts of job {}: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            })
            .then();
    }

    /** Refreshes persisted rewrite counters once per batch; failures are not fatal. */
    private Mono<Void> refreshCountsBestEffort(String jobName) {
        return refreshCounts(jobName)
            .onErrorResume(error -> {
                log.warn("Failed to refresh rewrite counts of job {}: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.<MigrationJob>empty();
            })
            .then();
    }

    // ------------------------------------------------------------------ counters / gate

    /** Recomputes job rewrite counters from the latest rewrite items. */
    public Mono<MigrationJob> refreshCounts(String jobName) {
        return Mono.defer(() -> extensionOps.listRewriteItems(jobName)
                .flatMap(items -> extensionOps.update(MigrationJob.class, jobName,
                    current -> {
                        var status = current.ensureStatus();
                        JobStatusCalculator.applyRewriteCounts(status, items);
                        status.setLastProgressAt(Times.now());
                    }, ModelValidator::requireJob)))
            .retryWhen(Retry.max(ExtensionOps.MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict));
    }

    /**
     * Refreshes counters and transitions the job to {@code AWAITING_CONFIRM}
     * once every rewrite item is in a conclusion state. Idempotent.
     */
    public Mono<Void> refreshAndEvaluate(String jobName) {
        return Mono.defer(() -> extensionOps.listRewriteItems(jobName)
                .flatMap(items -> {
                    boolean allConcluded = items.stream().allMatch(item ->
                        JobStatusCalculator.isRewriteConcluded(
                            JobStatusCalculator.rewriteStateOf(item)));
                    return extensionOps.update(MigrationJob.class, jobName, current -> {
                            var status = current.ensureStatus();
                            if (status.getPhase() != JobPhase.REWRITING) {
                                return;
                            }
                            JobStatusCalculator.applyRewriteCounts(status, items);
                            status.setLastProgressAt(Times.now());
                            if (allConcluded) {
                                status.setPhase(JobPhase.AWAITING_CONFIRM);
                                status.setPauseRequested(false);
                                status.setError(null);
                            }
                        }, ModelValidator::requireJob)
                        .doOnNext(updated -> {
                            if (JobStatusCalculator.phaseOf(updated) == JobPhase.AWAITING_CONFIRM) {
                                coordinator.reset(jobName);
                                log.info("Job {} rewriting concluded, awaiting confirmation",
                                    jobName);
                            }
                        });
                }))
            .then();
    }

    // ------------------------------------------------------------------ helpers

    private UrlReplacer replacerFor(MigrationJob job) {
        var entries = job.getStatus() == null ? null : job.getStatus().getRewriteMapping();
        return RewriteMappingBuilder.replacer(entries,
            RewriteMappingBuilder.patternBuilder(urlService.siteOrigin()));
    }

    private static String recordKey(RewriteItem item) {
        var spec = item.getSpec();
        if (spec == null) {
            return "";
        }
        return key(spec.getGroup(), spec.getVersion(), spec.getKind(), spec.getName());
    }

    private static String key(String group, String version, String kind, String name) {
        return nullToEmpty(group) + "\u0000" + nullToEmpty(version) + "\u0000"
            + nullToEmpty(kind) + "\u0000" + nullToEmpty(name);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String jobName(MigrationJob job) {
        return job == null || job.getMetadata() == null ? null : job.getMetadata().getName();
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
