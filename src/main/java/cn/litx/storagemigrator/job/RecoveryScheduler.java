package cn.litx.storagemigrator.job;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Single-instance startup recovery and background patrol framework
 * (implementation §7.3): on plugin start releases {@code CLEANUP_RETRY}
 * temporary locks and recovers the active job referenced by the global lock;
 * afterwards runs a patrol about every 60 seconds that heals stale locks and
 * continues phase recovery. Recovery targets the single job named by the
 * {@code MIGRATION} lock, so the patrol never scans historical jobs.
 * Read-only query endpoints never invoke this service.
 */
@Slf4j
@Service
public class RecoveryScheduler {

    public static final Duration DEFAULT_PATROL_INTERVAL = Duration.ofSeconds(60);

    private final LockSelfHealService lockSelfHealService;
    private final JobRecoveryService jobRecoveryService;
    private final Duration patrolInterval;
    private final BackgroundTaskRegistry backgroundTasks;

    /** Process-wide so only one patrol loop runs even if multiple bean instances exist. */
    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static volatile Disposable patrolLoop;
    private static volatile Disposable startupRecovery;

    @Autowired
    public RecoveryScheduler(LockSelfHealService lockSelfHealService,
        JobRecoveryService jobRecoveryService, BackgroundTaskRegistry backgroundTasks) {
        this(lockSelfHealService, jobRecoveryService, DEFAULT_PATROL_INTERVAL, backgroundTasks);
    }

    RecoveryScheduler(LockSelfHealService lockSelfHealService,
        JobRecoveryService jobRecoveryService, Duration patrolInterval) {
        this(lockSelfHealService, jobRecoveryService, patrolInterval, new BackgroundTaskRegistry());
    }

    RecoveryScheduler(LockSelfHealService lockSelfHealService,
        JobRecoveryService jobRecoveryService, Duration patrolInterval,
        BackgroundTaskRegistry backgroundTasks) {
        this.lockSelfHealService = lockSelfHealService;
        this.jobRecoveryService = jobRecoveryService;
        this.patrolInterval = patrolInterval;
        this.backgroundTasks = backgroundTasks;
    }

    /** Plugin start hook: initial self-heal/recovery plus periodic patrol. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        // Swap handle so stop() can cancel startup recovery even before the
        // subscription callback returns, and so completion untracks cleanly.
        var handle = Disposables.swap();
        startupRecovery = handle;
        backgroundTasks.track(handle);
        var subscription = startupOnce()
            .doFinally(signal -> backgroundTasks.untrack(handle))
            .subscribe(null, error -> log.error(
                "Startup recovery failed: {}", ErrorClassification.safeReason(error)));
        handle.update(subscription);
        patrolLoop = Flux.interval(patrolInterval, patrolInterval)
            .onBackpressureDrop()
            .concatMap(tick -> patrolOnce()
                .onErrorResume(error -> {
                    log.warn("Background patrol failed: {}",
                        ErrorClassification.safeReason(error));
                    return Mono.empty();
                }))
            .subscribe(null, error -> log.error(
                "Background patrol loop failed: {}",
                ErrorClassification.safeReason(error)));
        backgroundTasks.track(patrolLoop);
    }

    /** Plugin stop hook: stops startup recovery and the patrol loop. */
    public void stop() {
        running.set(false);
        var startup = startupRecovery;
        startupRecovery = null;
        if (startup != null) {
            backgroundTasks.untrack(startup);
            startup.dispose();
        }
        var loop = patrolLoop;
        patrolLoop = null;
        if (loop != null) {
            backgroundTasks.untrack(loop);
            loop.dispose();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Startup pass: release cleanup-retry temporary locks unconditionally,
     * heal orphan lock records, then recover the active job by phase.
     */
    public Mono<Void> startupOnce() {
        return lockSelfHealService.releaseCleanupRetryOnStartup()
            .then(Mono.defer(lockSelfHealService::patrolHeal))
            .then(Mono.defer(jobRecoveryService::recoverActive));
    }

    /** One patrol pass: heal stale locks, recover the lock's active job. */
    public Mono<Void> patrolOnce() {
        return lockSelfHealService.patrolHeal()
            .then(Mono.defer(jobRecoveryService::recoverActive));
    }
}
