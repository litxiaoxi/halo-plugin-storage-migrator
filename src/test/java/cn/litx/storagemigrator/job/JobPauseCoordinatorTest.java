package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JobPauseCoordinatorTest {

    @Test
    void inFlightStateIsSharedAcrossInstances() {
        var first = new JobPauseCoordinator();
        var second = new JobPauseCoordinator();
        var progress = new TransferProgressService();

        assertThat(first.tryStartItem("job-1", "item-1", 100L, progress)).isTrue();
        assertThat(second.isInFlight("job-1", "item-1")).isTrue();
        assertThat(second.inFlightItemNames("job-1")).containsExactly("item-1");

        second.markStopRequested("job-1");
        assertThat(first.isStopRequested("job-1")).isTrue();
        assertThat(first.cancelSignal("job-1", "item-1"))
            .isInstanceOf(reactor.core.publisher.Mono.class);
    }

    @Test
    void duplicateStartForSameItemIsRejected() {
        var first = new JobPauseCoordinator();
        var second = new JobPauseCoordinator();
        var progress = new TransferProgressService();

        assertThat(first.tryStartItem("job-1", "item-1", 100L, progress)).isTrue();
        assertThat(second.tryStartItem("job-1", "item-1", 100L, progress)).isFalse();

        first.finishItem("job-1", "item-1");
        assertThat(second.tryStartItem("job-1", "item-1", 100L, progress)).isTrue();
    }

    @Test
    void progressTrackersAreSharedAcrossInstances() {
        var first = new TransferProgressService();
        var second = new TransferProgressService();

        first.open("job-1", java.util.List.of());
        assertThat(second.isTracked("job-1")).isTrue();
    }
}
