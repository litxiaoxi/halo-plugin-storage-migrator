package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.support.Times;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Global singleton {@code migration-lock} service. Acquiring relies on atomic
 * extension {@code create} with the fixed name; releasing uses the fetched
 * {@code metadata.version} so a stale lock is never deleted blindly.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigrationLockService {

    private static final int RELEASE_ATTEMPTS = 3;

    private final ReactiveExtensionClient client;

    /** Read-only lock query; never heals or modifies the lock. */
    public Mono<Optional<MigrationLock>> findLock() {
        return client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
    }

    /**
     * Attempts to create the fixed-name lock atomically. If the lock already
     * exists, returns the current lock without modifying it.
     */
    public Mono<AcquireResult> tryAcquire(String jobName, LockPurpose purpose, String createdBy) {
        return Mono.defer(() -> {
            var now = Times.now();
            var lock = new MigrationLock();
            var metadata = new Metadata();
            metadata.setName(MigrationConstants.LOCK_NAME);
            lock.setMetadata(metadata);
            var spec = lock.ensureSpec();
            spec.setActiveJobName(jobName);
            spec.setPurpose(purpose);
            spec.setCreatedAt(now);
            spec.setCreatedBy(createdBy);
            spec.setLastHeartbeatAt(now);
            ModelValidator.requireLock(lock);
            return client.create(lock)
                .map(created -> new AcquireResult(true, created))
                .onErrorResume(error -> findLock().flatMap(existing -> {
                    if (existing.isPresent()) {
                        return Mono.just(new AcquireResult(false, existing.get()));
                    }
                    return Mono.error(error);
                }));
        });
    }

    /**
     * Conditionally deletes the lock only when it is owned by the expected
     * job and purpose. Version conflicts trigger a re-read and re-check
     * instead of a blind delete.
     */
    public Mono<Void> releaseIfOwned(String expectedJobName, LockPurpose expectedPurpose) {
        return Mono.defer(() -> client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)
                .flatMap(lock -> {
                    var spec = lock.getSpec();
                    if (spec == null
                        || !expectedJobName.equals(spec.getActiveJobName())
                        || spec.getPurpose() != expectedPurpose) {
                        return Mono.empty();
                    }
                    return client.delete(lock).then();
                })
                .switchIfEmpty(Mono.empty()))
            .retryWhen(reactor.util.retry.Retry.max(RELEASE_ATTEMPTS - 1)
                .filter(error -> ErrorClassification.isOptimisticConflict(error)
                    || ErrorClassification.isNotFound(error)));
    }

    /** Releases the lock without failing the caller on transient errors. */
    public Mono<Void> releaseBestEffort(String expectedJobName, LockPurpose expectedPurpose) {
        return releaseIfOwned(expectedJobName, expectedPurpose)
            .onErrorResume(error -> {
                log.warn("Failed to release migration lock owned by {}: {}", expectedJobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    /** Result of an acquire attempt. */
    public record AcquireResult(boolean acquired, MigrationLock lock) {
    }
}
