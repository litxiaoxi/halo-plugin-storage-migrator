package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.time.Duration;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Self-healing of the global singleton {@code migration-lock} (implementation
 * §6.6, §7.1, §7.3). Runs only from plugin startup and the background patrol,
 * never from read-only query endpoints.
 *
 * <ul>
 *   <li>{@code CLEANUP_RETRY} temporary lock: released unconditionally at
 *       plugin startup; during runtime released only when its heartbeat
 *       ({@code lastHeartbeatAt}, falling back to {@code createdAt}) exceeded
 *       the threshold and no cleanup loop is running for it in this
 *       process.</li>
 *   <li>{@code MIGRATION} lock: released when the referenced job is missing
 *       or already terminal.</li>
 * </ul>
 * Deletion is conditional on the fetched {@code metadata.version}; a version
 * conflict aborts this attempt and waits for the next patrol instead of
 * retrying blindly.
 */
@Slf4j
@Service
public class LockSelfHealService {

    public static final Duration DEFAULT_STALE_HEARTBEAT = Duration.ofMinutes(5);

    private final ReactiveExtensionClient client;
    private final CleanupRetryRegistry cleanupRetryRegistry;
    private final Duration staleHeartbeat;

    @Autowired
    public LockSelfHealService(ReactiveExtensionClient client,
        CleanupRetryRegistry cleanupRetryRegistry) {
        this(client, cleanupRetryRegistry, DEFAULT_STALE_HEARTBEAT);
    }

    LockSelfHealService(ReactiveExtensionClient client,
        CleanupRetryRegistry cleanupRetryRegistry, Duration staleHeartbeat) {
        this.client = client;
        this.cleanupRetryRegistry = cleanupRetryRegistry;
        this.staleHeartbeat = staleHeartbeat;
    }

    /**
     * Plugin startup: releases any {@code CLEANUP_RETRY} temporary lock
     * unconditionally (cleanup is idempotent and can be re-initiated).
     */
    public Mono<Void> releaseCleanupRetryOnStartup() {
        return client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)
            .flatMap(lock -> {
                var spec = lock.getSpec();
                if (spec == null || spec.getPurpose() != LockPurpose.CLEANUP_RETRY) {
                    return Mono.just(false);
                }
                return deleteConditionally(lock, "startup cleanup-retry release");
            })
            .onErrorResume(error -> {
                log.warn("Startup lock self-heal failed: {}", ErrorClassification.safeReason(error));
                return Mono.just(false);
            })
            .then();
    }

    /** One background patrol pass over the singleton lock. */
    public Mono<Void> patrolHeal() {
        return client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)
            .flatMap(lock -> healLock(lock)
                .onErrorResume(error -> {
                    log.warn("Lock self-heal failed: {}",
                        ErrorClassification.safeReason(error));
                    return Mono.just(false);
                }))
            .onErrorResume(error -> {
                log.warn("Lock patrol failed: {}", ErrorClassification.safeReason(error));
                return Mono.just(false);
            })
            .then();
    }

    Mono<Boolean> healLock(MigrationLock lock) {
        var spec = lock == null ? null : lock.getSpec();
        if (spec == null || spec.getPurpose() == null) {
            return Mono.just(false);
        }
        if (spec.getPurpose() == LockPurpose.CLEANUP_RETRY) {
            return healCleanupRetryLock(lock, spec);
        }
        return healMigrationLock(lock, spec);
    }

    private Mono<Boolean> healCleanupRetryLock(MigrationLock lock,
        MigrationLock.Spec spec) {
        if (cleanupRetryRegistry.isActive(spec.getActiveJobName())) {
            return Mono.just(false);
        }
        var heartbeat = spec.getLastHeartbeatAt() != null
            ? spec.getLastHeartbeatAt() : spec.getCreatedAt();
        if (heartbeat == null || !isStale(heartbeat)) {
            return Mono.just(false);
        }
        log.info("Releasing stale CLEANUP_RETRY lock held for job {}",
            spec.getActiveJobName());
        return deleteConditionally(lock, "stale cleanup-retry lock");
    }

    private Mono<Boolean> healMigrationLock(MigrationLock lock, MigrationLock.Spec spec) {
        var activeJobName = spec.getActiveJobName();
        if (Texts.isBlank(activeJobName)) {
            return deleteConditionally(lock, "orphan migration lock");
        }
        return client.fetch(MigrationJob.class, activeJobName)
            .map(job -> {
                var status = job.getStatus();
                return status == null || status.getPhase() == null
                    || status.getPhase().isTerminal();
            })
            .defaultIfEmpty(true)
            .flatMap(orphan -> {
                if (!orphan) {
                    logStalledLockIfNeeded(lock, spec);
                    return Mono.just(false);
                }
                log.info("Releasing orphan MIGRATION lock for job {}", activeJobName);
                return deleteConditionally(lock, "orphan/terminal migration lock");
            });
    }

    private void logStalledLockIfNeeded(MigrationLock lock, MigrationLock.Spec spec) {
        var createdAt = spec.getCreatedAt();
        if (createdAt != null && isStale(createdAt)) {
            log.warn("MIGRATION lock for job {} has been held since {} without release; "
                    + "administrator rollback or force-abort may be required",
                spec.getActiveJobName(), Times.format(createdAt));
        }
    }

    private boolean isStale(Instant timestamp) {
        return timestamp.isBefore(Times.now().minus(staleHeartbeat));
    }

    private Mono<Boolean> deleteConditionally(MigrationLock lock, String reason) {
        return client.delete(lock)
            .thenReturn(true)
            .onErrorResume(error -> {
                if (ErrorClassification.isOptimisticConflict(error)
                    || ErrorClassification.isNotFound(error)) {
                    log.info("Migration lock was modified concurrently ({}); "
                        + "abandoning this self-heal attempt", reason);
                } else {
                    log.warn("Failed to release migration lock ({}): {}", reason,
                        ErrorClassification.safeReason(error));
                }
                return Mono.just(false);
            });
    }
}
