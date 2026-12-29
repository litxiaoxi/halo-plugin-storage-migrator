package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.web.MigrationException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobProgressServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private TransferProgressService progressService;
    private JobProgressService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        progressService = new TransferProgressService();
        service = new JobProgressService(client, extensionOps, progressService);
    }

    private static MigrationJob job(JobPhase phase, boolean pauseRequested) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        job.ensureSpec();
        var status = job.ensureStatus();
        status.setPhase(phase);
        status.setPauseRequested(pauseRequested);
        return job;
    }

    private static MigrationItem item(String name, UploadState state, Long size, Long bytes) {
        var item = new MigrationItem();
        var metadata = new Metadata();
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
        status.setTotalBytes(size);
        status.setBytesTransferred(bytes);
        return item;
    }

    @Test
    void returns404WhenJobMissing() {
        when(client.fetch(MigrationJob.class, "missing")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.progress("missing").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.notFound");
                assertThat(migration.details()).containsEntry("jobName", "missing");
            });
    }

    @Test
    void runningJobWithTrackerReturnsLiveSnapshot() {
        var job = job(JobPhase.RUNNING, false);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        var items = List.of(item("item-a", UploadState.PENDING, 100L, 0L),
            item("item-b", UploadState.TRANSFERRED, 200L, 200L));
        progressService.open("job-1", items);
        progressService.itemStarted("job-1", "item-a", 100L);
        progressService.find("job-1").orElseThrow().addBytes("item-a", 40L);

        var snapshot = service.progress("job-1").block();
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.isAvailable()).isTrue();
        assertThat(snapshot.getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(snapshot.getItems().getTotal()).isEqualTo(2);
        assertThat(snapshot.getItems().getSucceeded()).isEqualTo(1);
        assertThat(snapshot.getItems().getInProgress()).isEqualTo(1);
        assertThat(snapshot.getBytes().getTotalBytes()).isEqualTo(300L);
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(240L);
        assertThat(snapshot.getBytes().getPercentBasis()).isEqualTo("BYTES");
        assertThat(snapshot.getActiveItems()).hasSize(1);
        assertThat(snapshot.getActiveItems().get(0).getItemName()).isEqualTo("item-a");
        verify(extensionOps, never()).update(any(), any(), any(), any());
        verify(client, never()).update(any(MigrationJob.class));
    }

    @Test
    void pausedJobKeepsTrackerAvailableWithZeroSpeed() {
        var job = job(JobPhase.PAUSED, false);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        progressService.open("job-1", List.of(item("item-a", UploadState.PENDING, 100L, 0L)));
        progressService.find("job-1").orElseThrow().addBytes("item-a", 30L);

        var snapshot = service.progress("job-1").block();
        assertThat(snapshot.isAvailable()).isTrue();
        assertThat(snapshot.isPaused()).isTrue();
        assertThat(snapshot.getSpeedBytesPerSecond()).isZero();
        assertThat(snapshot.getEtaSeconds()).isNull();
    }

    @Test
    void nonTransferPhaseReturnsUnavailableWithPersistedCounts() {
        var job = job(JobPhase.AWAITING_CONFIRM, false);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        progressService.open("job-1", List.of(item("item-a", UploadState.TRANSFERRED, 100L, 100L)));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", UploadState.TRANSFERRED, 100L, 100L),
            item("item-b", UploadState.FAILED, 100L, 0L))));

        var snapshot = service.progress("job-1").block();
        assertThat(snapshot.isAvailable()).isFalse();
        assertThat(snapshot.getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(snapshot.getItems().getTotal()).isEqualTo(2);
        assertThat(snapshot.getItems().getSucceeded()).isEqualTo(1);
        assertThat(snapshot.getItems().getFailed()).isEqualTo(1);
        assertThat(snapshot.getItems().getCompleted()).isEqualTo(2);
        assertThat(snapshot.getBytes().getTotalBytes()).isEqualTo(200L);
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(100L);
        assertThat(snapshot.getBytes().getPercent()).isEqualTo(50.0);
        assertThat(snapshot.getSpeedBytesPerSecond()).isZero();
        assertThat(snapshot.getEtaSeconds()).isNull();
        assertThat(snapshot.getActiveItems()).isEmpty();
    }

    @Test
    void runningJobWithoutTrackerIsUnavailable() {
        var job = job(JobPhase.RUNNING, true);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", UploadState.UPLOADING, 100L, 20L))));
        progressService.open("other-job", List.of());

        var snapshot = service.progress("job-1").block();
        assertThat(snapshot.isAvailable()).isFalse();
        assertThat(snapshot.getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(snapshot.isPauseRequested()).isTrue();
        assertThat(snapshot.getItems().getInProgress()).isZero();
        assertThat(snapshot.getBytes().getTransferredBytes()).isEqualTo(20L);
    }

    @Test
    void unknownTotalsUseItemBasedPercent() {
        var job = job(JobPhase.CANCELLED, false);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", UploadState.ABANDONED, null, 0L),
            item("item-b", UploadState.PENDING, null, 0L))));

        var snapshot = service.progress("job-1").block();
        assertThat(snapshot.isAvailable()).isFalse();
        assertThat(snapshot.getBytes().getTotalBytes()).isNull();
        assertThat(snapshot.getBytes().getPercentBasis()).isEqualTo("ITEMS");
        assertThat(snapshot.getBytes().getPercent()).isEqualTo(50.0);
        assertThat(snapshot.getItems().getAbandoned()).isEqualTo(1);
    }
}
