package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.LockPurpose;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class MigrationLockServiceTest {

    private ReactiveExtensionClient client;
    private MigrationLockService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        service = new MigrationLockService(client);
    }

    private static MigrationLock lock(String jobName, LockPurpose purpose, long version) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        metadata.setVersion(version);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(purpose);
        spec.setCreatedAt(Instant.now());
        spec.setCreatedBy("admin");
        return lock;
    }

    @Test
    void tryAcquireCreatesFixedNameLock() {
        when(client.create(any(MigrationLock.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var result = service.tryAcquire("job-1", LockPurpose.MIGRATION, "admin").block();
        assertThat(result).isNotNull();
        assertThat(result.acquired()).isTrue();
        assertThat(result.lock().getMetadata().getName()).isEqualTo(MigrationConstants.LOCK_NAME);
        assertThat(result.lock().getSpec().getActiveJobName()).isEqualTo("job-1");
        assertThat(result.lock().getSpec().getPurpose()).isEqualTo(LockPurpose.MIGRATION);
        assertThat(result.lock().getSpec().getLastHeartbeatAt()).isNotNull();
    }

    @Test
    void tryAcquireReportsExistingLockWhenCreateConflicts() {
        when(client.create(any(MigrationLock.class)))
            .thenReturn(Mono.error(new DuplicateNameException()));
        var existing = lock("job-active", LockPurpose.CLEANUP_RETRY, 3L);
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(existing));
        var result = service.tryAcquire("job-2", LockPurpose.MIGRATION, "admin").block();
        assertThat(result).isNotNull();
        assertThat(result.acquired()).isFalse();
        assertThat(result.lock().getSpec().getActiveJobName()).isEqualTo("job-active");
        assertThat(result.lock().getSpec().getPurpose()).isEqualTo(LockPurpose.CLEANUP_RETRY);
    }

    @Test
    void releaseOnlyDeletesOwnedLock() {
        var foreign = lock("job-other", LockPurpose.MIGRATION, 2L);
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(foreign));
        service.releaseIfOwned("job-1", LockPurpose.MIGRATION).block();
        verify(client, never()).delete(any());

        var owned = lock("job-1", LockPurpose.MIGRATION, 4L);
        when(client.delete(owned)).thenReturn(Mono.just(owned));
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME))
            .thenReturn(Mono.just(owned));
        service.releaseIfOwned("job-1", LockPurpose.MIGRATION).block();
        verify(client, times(1)).delete(owned);
    }

    @Test
    void releaseConflictReReadsAndRetries() {
        var first = lock("job-1", LockPurpose.MIGRATION, 1L);
        var second = lock("job-1", LockPurpose.MIGRATION, 2L);
        var fetches = new AtomicInteger();
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)).thenAnswer(invocation ->
            Mono.just(fetches.getAndIncrement() == 0 ? first : second));
        var deletes = new AtomicInteger();
        when(client.delete(any(MigrationLock.class))).thenAnswer(invocation -> {
            if (deletes.getAndIncrement() == 0) {
                return Mono.error(new OptimisticLockingFailureException());
            }
            return Mono.just(invocation.getArgument(0));
        });
        service.releaseIfOwned("job-1", LockPurpose.MIGRATION).block();
        assertThat(fetches.get()).isEqualTo(2);
        assertThat(deletes.get()).isEqualTo(2);
    }

    @Test
    void releaseWhenAbsentIsNoOp() {
        when(client.fetch(MigrationLock.class, MigrationConstants.LOCK_NAME)).thenReturn(Mono.empty());
        service.releaseIfOwned("job-1", LockPurpose.MIGRATION).block();
        verify(client, never()).delete(any());
    }

    @Test
    void findLockIsReadOnly() {
        when(client.fetch(eq(MigrationLock.class), eq(MigrationConstants.LOCK_NAME)))
            .thenReturn(Mono.empty());
        var found = service.findLock().block();
        assertThat(found).isEmpty();
        verify(client, never()).create(any());
        verify(client, never()).delete(any());
    }

    private static final class DuplicateNameException extends RuntimeException {
    }

    private static final class OptimisticLockingFailureException extends RuntimeException {
    }
}
