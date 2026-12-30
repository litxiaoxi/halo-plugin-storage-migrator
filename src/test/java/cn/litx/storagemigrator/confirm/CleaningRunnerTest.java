package cn.litx.storagemigrator.confirm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class CleaningRunnerTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private AttachmentCleanupService cleanupService;
    private ReferenceScanService referenceScanService;
    private MigrationLockService lockService;
    private BackgroundTaskRegistry backgroundTasks;
    private CleaningRunner runner;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        cleanupService = mock(AttachmentCleanupService.class);
        referenceScanService = mock(ReferenceScanService.class);
        lockService = mock(MigrationLockService.class);
        backgroundTasks = new BackgroundTaskRegistry();
        runner = new CleaningRunner(client, extensionOps, cleanupService, referenceScanService,
            lockService, new TransferProgressService(), new JobPauseCoordinator(),
            new RewriteCoordinator(), Duration.ofMillis(5), Duration.ofMillis(5),
            backgroundTasks);

        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                var job = jobRef.get();
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                return Mono.just(job);
            });
        when(extensionOps.update(eq(MigrationItem.class), anyString(), any(), any()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                var item = items.stream()
                    .filter(candidate -> name.equals(candidate.getMetadata().getName()))
                    .findFirst().orElseThrow();
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of())));
        when(cleanupService.cleanupOldAttachmentChecked(anyString(), anyString(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.DELETED, null)));
    }

    private MigrationJob job(JobPhase phase, boolean rewrite) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(rewrite);
        spec.setOptions(options);
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item(OldAttachmentCleanupState oldState) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-1");
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("a.txt");
        snapshot.setPermalink("/upload/old.txt");
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(oldState);
        items.add(item);
        return item;
    }

    @Test
    void referencedOldAttachmentIsRetainedAndJobCompletes() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of("item-1"))));

        var done = runner.processOnce("job-1").block();

        assertThat(done).isTrue();
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_REFERENCED);
        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
        assertThat(job.getStatus().getFinishedAt()).isNotNull();
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void unreferencedOldAttachmentIsDeletedAndJobCompletes() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);

        runner.processOnce("job-1").block();

        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(item.getStatus().getOldAttachmentCleanupError()).isNull();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void cleanupFailureIsRecordedAndCompletes() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.CLEANUP_FAILED,
                AttachmentCleanupService.OLD_POLICY_MISSING)));

        runner.processOnce("job-1").block();

        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(item.getStatus().getOldAttachmentCleanupError())
            .isEqualTo(AttachmentCleanupService.OLD_POLICY_MISSING);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void pendingItemsShareOneReferenceScan() {
        var job = job(JobPhase.CLEANING, true);
        var itemOne = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        var itemTwo = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        itemTwo.getMetadata().setName("item-2");
        itemTwo.getSpec().setAttachmentName("old-2");
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of("item-2"))));

        runner.processOnce("job-1").block();

        verify(referenceScanService).scanByName(org.mockito.ArgumentMatchers.argThat(urls ->
            urls.containsKey("item-1") && urls.containsKey("item-2")));
        assertThat(itemOne.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(itemTwo.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_REFERENCED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
    }

    @Test
    void scanErrorAbortsPassAndRetainsOldAttachments() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(),
                List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1")),
                Set.of())));

        assertThatThrownBy(() -> runner.processOnce("job-1").block())
            .hasMessageContaining("引用扫描失败");

        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.PENDING_CLEANUP);
        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CLEANING);
        verify(lockService, never()).releaseBestEffort(anyString(), any(LockPurpose.class));
    }

    @Test
    void rewriteDisabledSkipsReferenceScan() {
        var job = job(JobPhase.CLEANING, false);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);

        runner.processOnce("job-1").block();

        verify(referenceScanService, never()).scanByName(any());
        verify(cleanupService).cleanupOldAttachmentChecked(eq("source"), eq("old-1"), any());
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
    }

    @Test
    void sharedObjectIsRetained() {
        job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.RETAINED_SHARED_OBJECT, null)));

        runner.processOnce("job-1").block();

        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_SHARED_OBJECT);
    }

    @Test
    void unexpectedErrorIsRecordedAsCleanupFailed() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.PENDING_CLEANUP);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-1"), any()))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        runner.processOnce("job-1").block();

        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(item.getStatus().getOldAttachmentCleanupError()).startsWith("cleanup_failed");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
    }

    @Test
    void concludedItemsAreNotReprocessed() {
        var job = job(JobPhase.CLEANING, true);
        var item = item(OldAttachmentCleanupState.DELETED);

        runner.processOnce("job-1").block();

        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
    }

    @Test
    void nonCleaningPhaseIsNoOp() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        item(OldAttachmentCleanupState.PENDING_CLEANUP);

        var done = runner.processOnce("job-1").block();

        assertThat(done).isTrue();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        verify(lockService, never()).releaseBestEffort(anyString(), any(LockPurpose.class));
    }

    @Test
    void closingBackgroundTasksCancelsRunningLoop() {
        when(client.fetch(eq(MigrationJob.class), eq("job-1"))).thenReturn(Mono.never());

        runner.start("job-1");
        assertThat(runner.isActive("job-1")).isTrue();

        backgroundTasks.close();

        assertThat(runner.isActive("job-1")).isFalse();
    }
}
