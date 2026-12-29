package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class RecoverySchedulerTest {

    @Test
    void startupReleasesCleanupLocksThenRecoversActiveJob() {
        var lockHeal = mock(LockSelfHealService.class);
        var jobRecovery = mock(JobRecoveryService.class);
        when(lockHeal.releaseCleanupRetryOnStartup()).thenReturn(Mono.empty());
        when(lockHeal.patrolHeal()).thenReturn(Mono.empty());
        when(jobRecovery.recoverActive()).thenReturn(Mono.empty());
        var scheduler = new RecoveryScheduler(lockHeal, jobRecovery, Duration.ofSeconds(60));

        scheduler.startupOnce().block();

        var order = inOrder(lockHeal, jobRecovery);
        order.verify(lockHeal).releaseCleanupRetryOnStartup();
        order.verify(lockHeal).patrolHeal();
        order.verify(jobRecovery).recoverActive();
    }

    @Test
    void patrolHealsLocksThenRecoversActiveJob() {
        var lockHeal = mock(LockSelfHealService.class);
        var jobRecovery = mock(JobRecoveryService.class);
        when(lockHeal.patrolHeal()).thenReturn(Mono.empty());
        when(jobRecovery.recoverActive()).thenReturn(Mono.empty());
        var scheduler = new RecoveryScheduler(lockHeal, jobRecovery, Duration.ofSeconds(60));

        scheduler.patrolOnce().block();

        var order = inOrder(lockHeal, jobRecovery);
        order.verify(lockHeal).patrolHeal();
        order.verify(jobRecovery).recoverActive();
    }

    @Test
    void startAndStopToggleRunningFlag() {
        var lockHeal = mock(LockSelfHealService.class);
        var jobRecovery = mock(JobRecoveryService.class);
        when(lockHeal.releaseCleanupRetryOnStartup()).thenReturn(Mono.empty());
        when(lockHeal.patrolHeal()).thenReturn(Mono.empty());
        when(jobRecovery.recoverActive()).thenReturn(Mono.empty());
        var scheduler = new RecoveryScheduler(lockHeal, jobRecovery, Duration.ofSeconds(60));

        scheduler.start();
        scheduler.start();
        scheduler.stop();
        scheduler.stop();
        org.assertj.core.api.Assertions.assertThat(scheduler.isRunning()).isFalse();
        org.mockito.Mockito.verify(lockHeal).releaseCleanupRetryOnStartup();
    }

    @Test
    void startupRecoveryIsUntrackedAfterCompletion() {
        var lockHeal = mock(LockSelfHealService.class);
        var jobRecovery = mock(JobRecoveryService.class);
        when(lockHeal.releaseCleanupRetryOnStartup()).thenReturn(Mono.empty());
        when(lockHeal.patrolHeal()).thenReturn(Mono.empty());
        when(jobRecovery.recoverActive()).thenReturn(Mono.empty());
        var registry = new BackgroundTaskRegistry();
        var scheduler = new RecoveryScheduler(lockHeal, jobRecovery, Duration.ofSeconds(60),
            registry);

        scheduler.start();
        try {
            assertThat(registry.activeCount()).isEqualTo(1);
        } finally {
            scheduler.stop();
        }
        assertThat(registry.activeCount()).isZero();
    }

    @Test
    void stopCancelsInFlightStartupRecovery() {
        var lockHeal = mock(LockSelfHealService.class);
        var jobRecovery = mock(JobRecoveryService.class);
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(lockHeal.releaseCleanupRetryOnStartup()).thenReturn(
            Mono.<Void>never().doOnCancel(() -> cancelled.set(true)));
        when(lockHeal.patrolHeal()).thenReturn(Mono.empty());
        when(jobRecovery.recoverActive()).thenReturn(Mono.empty());
        var registry = new BackgroundTaskRegistry();
        var scheduler = new RecoveryScheduler(lockHeal, jobRecovery, Duration.ofSeconds(60),
            registry);

        scheduler.start();
        assertThat(registry.activeCount()).isEqualTo(2);

        scheduler.stop();

        assertThat(cancelled).isTrue();
        assertThat(registry.activeCount()).isZero();
        assertThat(scheduler.isRunning()).isFalse();
    }
}
