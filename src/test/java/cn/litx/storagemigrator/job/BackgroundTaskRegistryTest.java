package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

class BackgroundTaskRegistryTest {

    @Test
    void closeDisposesAllTrackedSubscriptions() {
        var registry = new BackgroundTaskRegistry();
        Disposable first = Flux.interval(Duration.ofMillis(50)).subscribe();
        Disposable second = Flux.interval(Duration.ofMillis(50)).subscribe();
        registry.track(first);
        registry.track(second);
        assertThat(registry.activeCount()).isEqualTo(2);

        registry.close();

        assertThat(first.isDisposed()).isTrue();
        assertThat(second.isDisposed()).isTrue();
        assertThat(registry.activeCount()).isZero();
        assertThat(registry.isClosed()).isTrue();
    }

    @Test
    void closedRegistryRejectsAndDisposesNewSubscriptions() {
        var registry = new BackgroundTaskRegistry();
        registry.close();

        Disposable task = Flux.interval(Duration.ofMillis(50)).subscribe();
        registry.track(task);

        assertThat(task.isDisposed()).isTrue();
        assertThat(registry.activeCount()).isZero();
    }

    @Test
    void openAllowsTrackingAfterRestart() {
        var registry = new BackgroundTaskRegistry();
        registry.close();
        registry.open();

        Disposable task = Flux.interval(Duration.ofMillis(50)).subscribe();
        registry.track(task);

        assertThat(task.isDisposed()).isFalse();
        assertThat(registry.activeCount()).isEqualTo(1);
        registry.close();
        assertThat(task.isDisposed()).isTrue();
    }

    @Test
    void untrackRemovesCompletedSubscription() {
        var registry = new BackgroundTaskRegistry();
        Disposable task = Flux.interval(Duration.ofMillis(50)).subscribe();
        registry.track(task);

        registry.untrack(task);
        assertThat(registry.activeCount()).isZero();

        task.dispose();
    }

    @Test
    void taskCompletedBetweenCheckAndAddIsNotRetained() {
        var registry = new BackgroundTaskRegistry();
        Disposable task = org.mockito.Mockito.mock(Disposable.class);
        // First check passes, then the task completes before it is added.
        org.mockito.Mockito.when(task.isDisposed()).thenReturn(false, true);

        registry.track(task);

        assertThat(registry.activeCount()).isZero();
        org.mockito.Mockito.verify(task).dispose();
    }
}
