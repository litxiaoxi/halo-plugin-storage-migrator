package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.config.MigrationSettingsService;
import cn.litx.storagemigrator.config.TransferSettings;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Background transfer scheduler and state machine for a job. Pending items
 * are drained in batches with the configured concurrency and aggregate rate
 * limit; each batch re-lists items so retried items are picked up. Pause
 * requests stop scheduling new items, and the runner persists the PAUSED
 * transition once the last in-flight item settles. Job counters are refreshed
 * after each item and the transfer gate is evaluated when drained.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferRunner {

    private final ReactiveExtensionClient client;
    private final MigrationSettingsService settingsService;
    private final PolicyRecheckService policyRecheckService;
    private final TransferItemProcessor itemProcessor;
    private final ExtensionOps extensionOps;
    private final MigrationLockService lockService;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;
    private final RewriteRunner rewriteRunner;
    private final BackgroundTaskRegistry backgroundTasks;

    /** Process-wide (see {@link JobPauseCoordinator}) so duplicate bean instances coordinate. */
    private static final ConcurrentHashMap<String, JobHandle> activeRuns = new ConcurrentHashMap<>();

    /** Starts the background transfer for a job; no-op when already running or stopping. */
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
            .subscribe(null, error -> log.error("Migration job {} background runner failed: {}",
                jobName, ErrorClassification.safeReason(error)));
        subscription.set(disposable);
        backgroundTasks.track(disposable);
    }

    /** Whether this process currently runs the job's transfer. */
    public boolean isActive(String jobName) {
        return activeRuns.containsKey(jobName);
    }

    private Mono<Void> runLoop(String jobName, JobHandle handle) {
        return processJob(jobName)
            .then(Mono.defer(() -> handle.consumeRerun()
                ? runLoop(jobName, handle) : Mono.empty()))
            .onErrorResume(error -> {
                log.error("Migration job {} runner failed: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private Mono<Void> processJob(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.RUNNING) {
                    if (phase != JobPhase.PAUSED) {
                        progressService.close(jobName);
                        pauseCoordinator.remove(jobName);
                    }
                    return Mono.empty();
                }
                return extensionOps.listItems(jobName)
                    .doOnNext(items -> progressService.open(jobName, items))
                    .then(policyRecheckService.ensureRechecked(jobName))
                    .then(settingsService.current())
                    .flatMap(settings -> drainPending(jobName, settings,
                        new JobRateLimiter(settings.rateLimitBytesPerSecond()), Set.of()))
                    .then(finalizeJob(jobName));
            });
    }

    /**
     * Drains PENDING items in batches until none remain, scheduling is paused
     * or no progress is possible. {@code previousPending} guards against an
     * infinite loop when an item cannot leave PENDING.
     */
    private Mono<Void> drainPending(String jobName, TransferSettings settings,
        JobRateLimiter limiter, Set<String> previousPending) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
            .flatMap(job -> {
                var status = job.getStatus();
                if (status == null || status.getPhase() != JobPhase.RUNNING) {
                    return Mono.empty();
                }
                if (Boolean.TRUE.equals(status.getPauseRequested())
                    || pauseCoordinator.isPauseRequested(jobName)) {
                    return Mono.empty();
                }
                return extensionOps.listItems(jobName).flatMap(items -> {
                    var pending = items.stream()
                        .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.PENDING)
                        .toList();
                    if (pending.isEmpty()) {
                        return Mono.empty();
                    }
                    var names = pending.stream()
                        .map(TransferRunner::itemName)
                        .collect(Collectors.toSet());
                    if (names.equals(previousPending)) {
                        return Mono.empty();
                    }
                    int concurrency = Math.max(1, settings.concurrency());
                    return Flux.fromIterable(pending)
                        .flatMap(item -> {
                            var itemName = itemName(item);
                            Long totalBytes = JobStatusCalculator.knownTotalBytes(item);
                            return Mono.defer(() -> {
                                if (!pauseCoordinator.tryStartItem(jobName, itemName,
                                    totalBytes, progressService)) {
                                    return Mono.empty();
                                }
                                return itemProcessor.process(job, itemName, settings, limiter)
                                    .doFinally(signal -> pauseCoordinator.finishItem(jobName,
                                        itemName))
                                    .onErrorResume(error -> {
                                        log.warn("Item {} of job {} failed unexpectedly: {}",
                                            itemName, jobName,
                                            ErrorClassification.safeReason(error));
                                        return Mono.empty();
                                    });
                            });
                        }, concurrency)
                        .then(Mono.defer(() -> refreshJobCountsBestEffort(jobName)))
                        .then(Mono.defer(() -> drainPending(jobName, settings, limiter, names)));
                });
            }));
    }

    /** Refreshes persisted job counters once per batch; failures are not fatal. */
    private Mono<Void> refreshJobCountsBestEffort(String jobName) {
        return refreshJobCounts(jobName)
            .onErrorResume(error -> {
                log.warn("Failed to refresh counts of migration job {}: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.<MigrationJob>empty();
            })
            .then();
    }

    /** Recomputes job counters from the latest items using optimistic retry. */
    public Mono<MigrationJob> refreshJobCounts(String jobName) {
        return Mono.defer(() -> Mono.zip(
                extensionOps.listItems(jobName),
                client.fetch(MigrationJob.class, jobName)
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                        "MigrationJob not found: " + jobName))))
            .flatMap(tuple -> {
                var items = tuple.getT1();
                var job = tuple.getT2();
                var status = job.ensureStatus();
                JobStatusCalculator.applyCounts(status, items);
                status.setLastProgressAt(Times.now());
                ModelValidator.requireJob(job);
                return client.update(job);
            }))
            .retryWhen(Retry.max(ExtensionOps.MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict));
    }

    private Mono<Void> finalizeJob(String jobName) {
        return Mono.defer(() -> Mono.zip(
                extensionOps.listItems(jobName),
                client.fetch(MigrationJob.class, jobName)
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                        "MigrationJob not found: " + jobName))))
            .flatMap(tuple -> {
                var items = tuple.getT1();
                var job = tuple.getT2();
                var status = job.ensureStatus();
                JobStatusCalculator.applyCounts(status, items);
                status.setLastProgressAt(Times.now());
                if (status.getPhase() == JobPhase.RUNNING) {
                    boolean pauseRequested = Boolean.TRUE.equals(status.getPauseRequested());
                    boolean hasInFlight = items.stream()
                        .anyMatch(item -> JobStatusCalculator.isInFlight(
                            JobStatusCalculator.stateOf(item)));
                    if (pauseRequested && !hasInFlight) {
                        status.setPhase(JobPhase.PAUSED);
                        status.setPauseRequested(false);
                        status.setPausedAt(Times.now());
                        status.setPausedBy(Texts.defaultIfBlank(
                            pauseCoordinator.requestedBy(jobName), "system"));
                    } else if (!pauseRequested) {
                        boolean hasUnconcluded = items.stream()
                            .anyMatch(item -> !JobStatusCalculator.isConcluded(
                                JobStatusCalculator.stateOf(item)));
                        if (!hasUnconcluded) {
                            var next = JobStatusCalculator.nextPhase(job, items);
                            if (next.isPresent()) {
                                var phase = next.get();
                                status.setPhase(phase);
                                if (phase == JobPhase.CANCELLED) {
                                    status.setFinishedAt(Times.now());
                                    status.setPauseRequested(false);
                                }
                            }
                        }
                    }
                }
                ModelValidator.requireJob(job);
                return client.update(job);
            }))
            .retryWhen(Retry.max(ExtensionOps.MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict))
            .flatMap(updated -> {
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
            })
            .then();
    }

    private static String itemName(cn.litx.storagemigrator.extension.MigrationItem item) {
        return item == null || item.getMetadata() == null ? null
            : item.getMetadata().getName();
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
