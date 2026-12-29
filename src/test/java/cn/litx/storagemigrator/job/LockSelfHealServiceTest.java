package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class LockSelfHealServiceTest {

    private ReactiveExtensionClient client;
    private CleanupRetryRegistry registry;
    private LockSelfHealService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        registry = new CleanupRetryRegistry();
        service = new LockSelfHealService(client, registry, Duration.ofMinutes(5));
    }

    private static MigrationLock lock(LockPurpose purpose, String jobName, Instant heartbeat,
        Instant createdAt) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        metadata.setVersion(3L);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setPurpose(purpose);
        spec.setActiveJobName(jobName);
        spec.setCreatedBy("admin");
        spec.setCreatedAt(createdAt == null ? Instant.now() : createdAt);
        spec.setLastHeartbeatAt(heartbeat);
        return lock;
    }

    private static MigrationJob job(String name, JobPhase phase) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName(name);
        job.setMetadata(metadata);
        job.ensureSpec();
        job.ensureStatus().setPhase(phase);
        return job;
    }

    private static final class OptimisticLockingFailureException extends RuntimeException {
    }

    @Test
    void startupReleasesCleanupRetryLockUnconditionally() {
        var lock = lock(LockPurpose.CLEANUP_RETRY, "job-1", Instant.now(), Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.delete(any(MigrationLock.class))).thenReturn(Mono.just(lock));

        service.releaseCleanupRetryOnStartup().block();

        verify(client).delete(lock);
    }

    @Test
    void startupLeavesMigrationLockUntouched() {
        var lock = lock(LockPurpose.MIGRATION, "job-1", Instant.now(), Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));

        service.releaseCleanupRetryOnStartup().block();

        verify(client, never()).delete(any(MigrationLock.class));
    }

    @Test
    void patrolKeepsFreshCleanupRetryLock() {
        var lock = lock(LockPurpose.CLEANUP_RETRY, "job-1", Instant.now().minusSeconds(10),
            Instant.now().minusSeconds(10));
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));

        service.patrolHeal().block();

        verify(client, never()).delete(any(MigrationLock.class));
    }

    @Test
    void patrolKeepsStaleCleanupRetryLockWhileLoopActiveInProcess() {
        registry.register("job-1");
        var lock = lock(LockPurpose.CLEANUP_RETRY, "job-1",
            Instant.now().minusSeconds(600), Instant.now().minusSeconds(600));
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));

        service.patrolHeal().block();

        verify(client, never()).delete(any(MigrationLock.class));
    }

    @Test
    void patrolReleasesStaleCleanupRetryLockWhenIdle() {
        var lock = lock(LockPurpose.CLEANUP_RETRY, "job-1",
            Instant.now().minusSeconds(600), Instant.now().minusSeconds(600));
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.delete(any(MigrationLock.class))).thenReturn(Mono.just(lock));

        service.patrolHeal().block();

        verify(client).delete(lock);
    }

    @Test
    void patrolFallsBackToCreatedAtWhenHeartbeatMissing() {
        var lock = lock(LockPurpose.CLEANUP_RETRY, "job-1", null,
            Instant.now().minusSeconds(600));
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.delete(any(MigrationLock.class))).thenReturn(Mono.just(lock));

        service.patrolHeal().block();

        verify(client).delete(lock);
    }

    @Test
    void patrolReleasesMigrationLockForMissingOrTerminalJob() {
        var lock = lock(LockPurpose.MIGRATION, "job-1", null, Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.empty());
        when(client.delete(any(MigrationLock.class))).thenReturn(Mono.just(lock));

        service.patrolHeal().block();
        verify(client).delete(lock);

        var terminalLock = lock(LockPurpose.MIGRATION, "job-2", null, Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(terminalLock));
        when(client.fetch(MigrationJob.class, "job-2"))
            .thenReturn(Mono.just(job("job-2", JobPhase.COMPLETED)));
        when(client.delete(any(MigrationLock.class))).thenReturn(Mono.just(terminalLock));

        service.patrolHeal().block();
        verify(client).delete(terminalLock);
    }

    @Test
    void patrolKeepsMigrationLockForLiveJob() {
        var lock = lock(LockPurpose.MIGRATION, "job-1", null, Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.fetch(MigrationJob.class, "job-1"))
            .thenReturn(Mono.just(job("job-1", JobPhase.PAUSED)));

        service.patrolHeal().block();

        verify(client, never()).delete(any(MigrationLock.class));
    }

    @Test
    void conditionalDeleteConflictAbandonsWithoutRetry() {
        var lock = lock(LockPurpose.MIGRATION, "job-1", null, Instant.now());
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(lock));
        when(client.fetch(MigrationJob.class, "job-1"))
            .thenReturn(Mono.just(job("job-1", JobPhase.COMPLETED)));
        when(client.delete(any(MigrationLock.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException()));

        var result = service.healLock(lock).block();

        assertThat(result).isFalse();
        verify(client, times(1)).delete(lock);
    }
}
