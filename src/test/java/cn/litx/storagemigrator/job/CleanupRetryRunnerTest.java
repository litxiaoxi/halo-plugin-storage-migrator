package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class CleanupRetryRunnerTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private MigrationLockService lockService;
    private AttachmentCleanupService cleanupService;
    private AttachmentAccessor attachmentAccessor;
    private ReferenceScanService referenceScanService;
    private CleanupRetryRegistry registry;
    private CleanupRetryRunner runner;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final AtomicReference<MigrationLock> lockRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<Attachment> attachments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        lockService = mock(MigrationLockService.class);
        cleanupService = mock(AttachmentCleanupService.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        referenceScanService = mock(ReferenceScanService.class);
        registry = new CleanupRetryRegistry();
        runner = new CleanupRetryRunner(client, extensionOps, lockService, cleanupService,
            attachmentAccessor, registry, referenceScanService, Duration.ofMillis(5),
            new BackgroundTaskRegistry());

        when(client.fetch(MigrationJob.class, "job-1"))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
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
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                var job = jobRef.get();
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                return Mono.just(job);
            });
        when(extensionOps.update(eq(MigrationLock.class), eq(MigrationConstants.LOCK_NAME),
            any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationLock> mutation = invocation.getArgument(2);
                mutation.accept(lockRef.get());
                return Mono.just(lockRef.get());
            });
        when(attachmentAccessor.listByPolicy("target"))
            .thenAnswer(invocation -> Flux.fromIterable(attachments));
        when(cleanupService.cleanupNewAttachmentChecked(any(), any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            ReferenceScanService.ScanResult.empty()));
    }

    private MigrationJob job(JobPhase phase) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(false);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("target-config", 1L, 1L,
            new PolicyConstraints(1000L, null, null)));
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item(String name, String oldAttachment, UploadState state,
        TargetCleanupState cleanup, String newAttachmentName) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName(oldAttachment);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("a.txt");
        snapshot.setSize(100L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(cleanup);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        status.setNewAttachmentName(newAttachmentName);
        items.add(item);
        return item;
    }

    private Attachment attachment(String name, String jobName, String migratedFrom) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        var annotations = new LinkedHashMap<String, String>();
        annotations.put(MigrationConstants.ANNOTATION_MIGRATION_JOB, jobName);
        annotations.put(MigrationConstants.ANNOTATION_MIGRATED_FROM, migratedFrom);
        metadata.setAnnotations(annotations);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName("target");
        attachment.setSpec(spec);
        attachments.add(attachment);
        return attachment;
    }

    private static MigrationLock lock(String jobName, LockPurpose purpose, Instant heartbeat) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(purpose);
        spec.setCreatedAt(Instant.now().minusSeconds(120));
        spec.setCreatedBy("admin");
        spec.setLastHeartbeatAt(heartbeat);
        return lock;
    }

    @Test
    void retriesRetryableNewAttachmentCleanupsOnly() {
        job(JobPhase.COMPLETED);
        var pending = item("item-1", "old-1", UploadState.TRANSFERRED,
            TargetCleanupState.PENDING, "new-1");
        var failed = item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.FAILED, "new-2");
        var cleaned = item("item-3", "old-3", UploadState.TRANSFERRED,
            TargetCleanupState.CLEANED, "new-3");
        item("item-4", "old-4", UploadState.TRANSFERRED,
            TargetCleanupState.RETAINED_SHARED_OBJECT, "new-4");
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-4"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.RETAINED_SHARED_OBJECT, null)));

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any());
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any());
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-4"), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("new-3"), any());
        assertThat(pending.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(failed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(cleaned.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void abortedJobScansAnnotatedResiduesAndKeepsProtectedTransferred() {
        job(JobPhase.ABORTED);
        item("item-1", "old-1", UploadState.TRANSFERRED, TargetCleanupState.NONE, "new-kept");
        var crashed = item("item-2", "old-1", UploadState.PENDING, TargetCleanupState.NONE,
            null);
        attachment("new-kept", "job-1", "old-1");
        attachment("residue-1", "job-1", "old-1");
        attachment("foreign", "job-other", "old-1");

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("residue-1"), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("new-kept"), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("foreign"), any());
        assertThat(crashed.getStatus().getNewAttachmentName()).isEqualTo("residue-1");
        assertThat(crashed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void refreshHeartbeatOnlyRefreshesOwnedCleanupLock() {
        var old = Instant.now().minusSeconds(120);
        var owned = lock("job-1", LockPurpose.CLEANUP_RETRY, old);
        lockRef.set(owned);

        runner.refreshHeartbeat("job-1").block();

        assertThat(owned.getSpec().getLastHeartbeatAt()).isAfter(old);

        var foreignTime = Instant.now().minusSeconds(120);
        var foreign = lock("job-2", LockPurpose.CLEANUP_RETRY, foreignTime);
        lockRef.set(foreign);
        runner.refreshHeartbeat("job-1").block();
        assertThat(foreign.getSpec().getLastHeartbeatAt()).isEqualTo(foreignTime);
    }

    @Test
    void runReleasesLockAndUnregistersEvenOnPassFailure() {
        registry.register("job-1");
        when(client.fetch(MigrationJob.class, "job-1"))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        runner.run("job-1", false, "admin").block();

        verify(lockService).releaseBestEffort("job-1", LockPurpose.CLEANUP_RETRY);
        assertThat(registry.isActive("job-1")).isFalse();
    }

    @Test
    void runReleasesLockWhenCleanupCompletes() {
        job(JobPhase.CANCELLED);
        registry.register("job-1");

        runner.run("job-1", false, "admin").block();

        verify(lockService).releaseBestEffort("job-1", LockPurpose.CLEANUP_RETRY);
        assertThat(registry.isActive("job-1")).isFalse();
    }

    // ------------------------------------------------------------------ old attachments

    private MigrationItem oldRetryItem(String name, OldAttachmentCleanupState oldState) {
        var item = item(name, "old-" + name, UploadState.TRANSFERRED,
            TargetCleanupState.NONE, "new-" + name);
        item.getStatus().setOldAttachmentCleanupState(oldState);
        item.getSpec().getSourceSnapshot().setPermalink("/upload/old-" + name + ".png");
        return item;
    }

    @Test
    void completedJobRetriesOldCleanupAfterZeroReferenceScan() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var item = oldRetryItem("item-1", OldAttachmentCleanupState.CLEANUP_FAILED);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.DELETED, null)));

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(referenceScanService).scanByName(any());
        verify(cleanupService).cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any());
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
    }

    @Test
    void completedJobRetainsOldAttachmentStillReferenced() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var item = oldRetryItem("item-1", OldAttachmentCleanupState.CLEANUP_FAILED);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of("item-1"))));

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_REFERENCED);
    }

    @Test
    void rewriteDisabledOldCleanupDeletesWithoutReferenceScan() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(false);
        var item = oldRetryItem("item-1", OldAttachmentCleanupState.CLEANUP_FAILED);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.DELETED, null)));

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(referenceScanService, never()).scanByName(any());
        verify(cleanupService).cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any());
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
    }

    @Test
    void scanErrorAbortsCleanupRetryAndRetainsAttachments() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var oldItem = oldRetryItem("item-1", OldAttachmentCleanupState.CLEANUP_FAILED);
        var newItem = item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.PENDING, "new-2");
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(),
                List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1")),
                Set.of())));

        assertThatThrownBy(() -> runner.cleanupOnce("job-1", false, "admin").block())
            .hasMessageContaining("引用扫描失败");

        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString(), any());
        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        assertThat(newItem.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(oldItem.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.CLEANUP_FAILED);
    }

    @Test
    void includeRetainedReferencedScanErrorAbortsAndRetainsAttachments() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var oldItem = oldRetryItem("item-1", OldAttachmentCleanupState.RETAINED_REFERENCED);
        var newItem = item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.RETAINED_REFERENCED, "new-2");
        newItem.getStatus().setNewPermalink("/upload/new-2.png");
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(),
                List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1")),
                Set.of())));

        assertThatThrownBy(() -> runner.cleanupOnce("job-1", true, "admin").block())
            .hasMessageContaining("引用扫描失败");

        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString(), any());
        assertThat(oldItem.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_REFERENCED);
        assertThat(newItem.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_REFERENCED);
    }

    @Test
    void abortedJobRetriesOldCleanupOnlyWithDeleteOldDisposition() {
        var job = job(JobPhase.ABORTED);
        job.getStatus().setOldAttachmentDisposition(OldAttachmentDisposition.DELETE_OLD);
        var pending = oldRetryItem("item-1", OldAttachmentCleanupState.PENDING_CLEANUP);
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.DELETED, null)));

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(cleanupService).cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any());
        assertThat(pending.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);

        var keepJob = job(JobPhase.ABORTED);
        keepJob.getStatus().setOldAttachmentDisposition(OldAttachmentDisposition.KEEP_OLD);
        var kept = oldRetryItem("item-2", OldAttachmentCleanupState.PENDING_CLEANUP);
        runner.cleanupOnce("job-1", false, "admin").block();
        assertThat(kept.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.PENDING_CLEANUP);
        verify(cleanupService, never()).cleanupOldAttachmentChecked(eq("source"), eq("old-item-2"), any());
    }

    @Test
    void normalRetrySkipsRetainedReferencedOldAndNewItems() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        oldRetryItem("item-1", OldAttachmentCleanupState.RETAINED_REFERENCED);
        item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.RETAINED_REFERENCED, "new-2");

        runner.cleanupOnce("job-1", false, "admin").block();

        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString(), any());
    }

    @Test
    void includeRetainedReferencedRescansAndDeletesZeroReferenceItems() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var oldItem = oldRetryItem("item-1", OldAttachmentCleanupState.RETAINED_REFERENCED);
        var newItem = item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.RETAINED_REFERENCED, "new-2");
        newItem.getStatus().setNewPermalink("/upload/new-2.png");
        when(cleanupService.cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.OldCleanupResult(
                OldAttachmentCleanupState.DELETED, null)));
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));

        runner.cleanupOnce("job-1", true, "admin").block();

        verify(cleanupService).cleanupOldAttachmentChecked(eq("source"), eq("old-item-1"), any());
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any());
        assertThat(oldItem.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(newItem.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void includeRetainedReferencedKeepsStillReferencedItems() {
        var job = job(JobPhase.COMPLETED);
        job.getSpec().getOptions().setRewriteReferences(true);
        var oldItem = oldRetryItem("item-1", OldAttachmentCleanupState.RETAINED_REFERENCED);
        var newItem = item("item-2", "old-2", UploadState.TRANSFERRED,
            TargetCleanupState.RETAINED_REFERENCED, "new-2");
        newItem.getStatus().setNewPermalink("/upload/new-2.png");
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(),
                Set.of("item-1", "item-2"))));

        runner.cleanupOnce("job-1", true, "admin").block();

        verify(cleanupService, never()).cleanupOldAttachmentChecked(anyString(), anyString(), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString(), any());
        assertThat(oldItem.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.RETAINED_REFERENCED);
        assertThat(newItem.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_REFERENCED);
    }
}
