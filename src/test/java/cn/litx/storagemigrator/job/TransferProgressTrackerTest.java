package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

class TransferProgressTrackerTest {

    private static final long MS = 1_000_000L;

    private final AtomicLong clock = new AtomicLong(10_000 * MS);

    private final TransferProgressTracker tracker =
        new TransferProgressTracker("job-1", clock::get);

    private static MigrationItem item(String name, UploadState state, Long size) {
        var item = new MigrationItem();
        var metadata = new run.halo.app.extension.Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-" + name);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setSize(size);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    @Test
    void reportsBytesSpeedEtaAndActiveItems() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, 1000L),
            item("item-b", UploadState.PENDING, 2000L)));
        tracker.itemStarted("item-a", 1000L);
        tracker.addBytes("item-a", 500L);

        var snapshot = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(snapshot.isAvailable()).isTrue();
        assertThat(snapshot.getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(snapshot.isPaused()).isFalse();
        assertThat(snapshot.getItems().getTotal()).isEqualTo(2);
        assertThat(snapshot.getItems().getInProgress()).isEqualTo(1);
        assertThat(snapshot.getItems().getCompleted()).isZero();
        assertThat(snapshot.getBytes().getTotalBytes()).isEqualTo(3000L);
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(500L);
        assertThat(snapshot.getBytes().getPercent()).isEqualTo(16.7);
        assertThat(snapshot.getBytes().getPercentBasis()).isEqualTo("BYTES");
        // 500 bytes over the 2-second window
        assertThat(snapshot.getSpeedBytesPerSecond()).isEqualTo(250L);
        assertThat(snapshot.getEtaSeconds()).isEqualTo(10L);
        assertThat(snapshot.getActiveItems()).hasSize(1);
        var active = snapshot.getActiveItems().get(0);
        assertThat(active.getItemName()).isEqualTo("item-a");
        assertThat(active.getState()).isEqualTo(UploadState.UPLOADING);
        assertThat(active.getBytesTransferred()).isEqualTo(500L);
        assertThat(active.getTotalBytes()).isEqualTo(1000L);
        assertThat(active.getSpeedBytesPerSecond()).isEqualTo(250L);
        assertThat(active.getPercent()).isEqualTo(50.0);
    }

    @Test
    void speedDropsToZeroWhenWindowExpiresAndIsZeroWhenPaused() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, 1000L),
            item("item-b", UploadState.PENDING, 2000L)));
        tracker.itemStarted("item-a", 1000L);
        tracker.addBytes("item-a", 500L);
        clock.addAndGet(3000 * MS);

        var idle = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(idle.getSpeedBytesPerSecond()).isZero();
        assertThat(idle.getEtaSeconds()).isNull();

        tracker.itemStarted("item-b", 2000L);
        tracker.addBytes("item-b", 400L);
        var paused = tracker.snapshot(JobPhase.PAUSED, false, Instant.now());
        assertThat(paused.isPaused()).isTrue();
        assertThat(paused.getSpeedBytesPerSecond()).isZero();
        assertThat(paused.getEtaSeconds()).isNull();
        assertThat(paused.getActiveItems()).extracting(a -> a.getItemName())
            .containsExactly("item-a", "item-b");
        assertThat(paused.getActiveItems().get(1).getSpeedBytesPerSecond()).isZero();

        tracker.resetSpeedWindow();
        tracker.itemStarted("item-b", 2000L);
        tracker.addBytes("item-b", 400L);
        clock.addAndGet(400 * MS);
        var running = tracker.snapshot(JobPhase.RUNNING, true, Instant.now());
        assertThat(running.isPauseRequested()).isTrue();
        // Only item-b is transferring now (item-a is still in flight but idle).
        assertThat(running.getSpeedBytesPerSecond()).isEqualTo(200L);
    }

    @Test
    void aggregateSpeedIsSumOfInFlightItems() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, 1000L),
            item("item-b", UploadState.PENDING, 1000L)));
        tracker.itemStarted("item-a", 1000L);
        tracker.itemStarted("item-b", 1000L);
        tracker.addBytes("item-a", 500L);
        tracker.addBytes("item-b", 500L);
        var snapshot = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(snapshot.getSpeedBytesPerSecond()).isEqualTo(500L);
        assertThat(snapshot.getActiveItems()).extracting(a -> a.getSpeedBytesPerSecond())
            .containsExactly(250L, 250L);
    }

    @Test
    void finishItemClearsInFlightAndCountsCompleted() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, 1000L),
            item("item-b", UploadState.PENDING, 2000L)));
        tracker.itemStarted("item-a", 1000L);
        tracker.addBytes("item-a", 800L);
        tracker.finishItem("item-a", UploadState.TRANSFERRED, 1000L, 1000L);

        var snapshot = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(snapshot.getItems().getSucceeded()).isEqualTo(1);
        assertThat(snapshot.getItems().getCompleted()).isEqualTo(1);
        assertThat(snapshot.getItems().getInProgress()).isZero();
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(1000L);
        assertThat(snapshot.getActiveItems()).isEmpty();
        assertThat(snapshot.getSpeedBytesPerSecond()).isZero();
    }

    @Test
    void percentFallsBackToItemsWhenTotalUnknown() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, null),
            item("item-b", UploadState.PENDING, null)));
        tracker.finishItem("item-a", UploadState.FAILED, 0L, null);
        var snapshot = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(snapshot.getBytes().getTotalBytes()).isNull();
        assertThat(snapshot.getBytes().getPercentBasis()).isEqualTo("ITEMS");
        assertThat(snapshot.getBytes().getPercent()).isEqualTo(50.0);
        assertThat(snapshot.getItems().getFailed()).isEqualTo(1);
        assertThat(snapshot.getItems().getCompleted()).isEqualTo(1);
        assertThat(snapshot.getActiveItems()).isEmpty();
        assertThat(snapshot.getEtaSeconds()).isNull();
    }

    @Test
    void seedPreservesPersistedCheckpointsAndResetItemRestartsIt() {
        var done = item("item-a", UploadState.TRANSFERRED, 1000L);
        done.getStatus().setBytesTransferred(1000L);
        var failed = item("item-b", UploadState.FAILED, 500L);
        failed.getStatus().setBytesTransferred(200L);
        tracker.seed(List.of(done, failed));
        var snapshot = tracker.snapshot(JobPhase.RUNNING, false, Instant.now());
        assertThat(snapshot.getItems().getCompleted()).isEqualTo(2);
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(1200L);
        assertThat(snapshot.getSpeedBytesPerSecond()).isZero();

        tracker.resetItem("item-b", 500L);
        assertThat(tracker.currentBytes("item-b")).isZero();
        tracker.itemStarted("item-b", 500L);
        assertThat(tracker.inFlightCount()).isEqualTo(1);
        assertThat(tracker.hasInFlight()).isTrue();
    }

    @Test
    void countBytesWrapsStreamChunks() {
        tracker.seed(List.of(item("item-a", UploadState.PENDING, 5L)));
        tracker.itemStarted("item-a", 5L);
        var factory = new DefaultDataBufferFactory();
        Flux<DataBuffer> source = Flux.fromIterable(List.of(
            (DataBuffer) factory.wrap("ab".getBytes()),
            (DataBuffer) factory.wrap("cde".getBytes())));
        tracker.countBytes("item-a", source).collectList().block();
        assertThat(tracker.currentBytes("item-a")).isEqualTo(5L);
    }
}
