package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.CleanupRetryRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class CleanupRetryServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private MigrationLockService lockService;
    private AttachmentAccessor attachmentAccessor;
    private JobQueryService jobQueryService;
    private CleanupRetryRegistry registry;
    private CleanupRetryRunner runner;
    private CleanupRetryService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final AtomicReference<MigrationJob> holderRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        lockService = mock(MigrationLockService.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        jobQueryService = mock(JobQueryService.class);
        registry = new CleanupRetryRegistry();
        runner = mock(CleanupRetryRunner.class);
        service = new CleanupRetryService(client, extensionOps, lockService,
            attachmentAccessor, jobQueryService, registry, runner);

        when(client.fetch(org.mockito.ArgumentMatchers.eq(MigrationJob.class), anyString()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                if (jobRef.get() != null && name.equals(jobRef.get().getMetadata().getName())) {
                    return Mono.just(jobRef.get());
                }
                if (holderRef.get() != null
                    && name.equals(holderRef.get().getMetadata().getName())) {
                    return Mono.just(holderRef.get());
                }
                return Mono.empty();
            });
        when(extensionOps.listItems(anyString()))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(lockService.tryAcquire(anyString(), any(LockPurpose.class), anyString()))
            .thenAnswer(invocation -> Mono.just(new MigrationLockService.AcquireResult(true,
                lock((String) invocation.getArgument(0), (LockPurpose) invocation.getArgument(1)))));
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(attachmentAccessor.listForJob(any(), any())).thenReturn(Flux.empty());
    }

    private static MigrationLock lock(String jobName, LockPurpose purpose) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(purpose);
        return lock;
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
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item(TargetCleanupState targetCleanup) {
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
        snapshot.setSize(10L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        status.setTargetCleanupState(targetCleanup);
        status.setNewAttachmentName("new-1");
        items.add(item);
        return item;
    }

    private static CleanupRetryRequest request(boolean include, Boolean confirm, String reason) {
        var request = new CleanupRetryRequest();
        request.setIncludeRetainedReferenced(include);
        request.setConfirm(confirm);
        request.setReason(reason);
        return request;
    }

    private static void assertMigrationError(Runnable action, int status, String code) {
        assertThatThrownBy(action::run).isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(status);
                assertThat(migrationError.code()).isEqualTo(code);
            });
    }

    @Test
    void missingJobReturns404() {
        assertMigrationError(() -> service.retry("job-1", request(false, null, null), "admin")
            .block(), 404, "migration.job.notFound");
    }

    @Test
    void includeRetainedReferencedRequiresConfirmAndReason() {
        job(JobPhase.COMPLETED);
        item(TargetCleanupState.FAILED);

        assertThatThrownBy(() -> service.retry("job-1", request(true, false, "reason"), "admin")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.job.confirmRequired");
                assertThat(migrationError.details()).containsEntry("action", "cleanup-retry");
            });
        assertThatThrownBy(() -> service.retry("job-1", request(true, true, "  "), "admin")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.job.reasonRequired");
                assertThat(migrationError.details()).containsEntry("action", "cleanup-retry");
            });
        verify(lockService, never()).tryAcquire(anyString(), any(), anyString());
    }

    @Test
    void nonTerminalJobIsRejected() {
        job(JobPhase.RUNNING);
        item(TargetCleanupState.FAILED);

        assertThatThrownBy(() -> service.retry("job-1", request(false, null, null), "admin")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.job.invalidState");
                assertThat(migrationError.details())
                    .containsEntry("action", "cleanup-retry")
                    .containsEntry("currentPhase", "RUNNING");
            });
        verify(lockService, never()).tryAcquire(anyString(), any(), anyString());
    }

    @Test
    void terminalJobWithoutRetryableItemsIsRejected() {
        job(JobPhase.COMPLETED);
        item(TargetCleanupState.NONE);

        assertMigrationError(() -> service.retry("job-1", request(false, null, null), "admin")
            .block(), 409, "migration.job.invalidState");
        verify(lockService, never()).tryAcquire(anyString(), any(), anyString());
    }

    @Test
    void abortedJobWithAnnotatedResidueIsRetryable() {
        job(JobPhase.ABORTED);
        item(TargetCleanupState.NONE);
        var residue = new Attachment();
        var metadata = new Metadata();
        metadata.setName("residue-1");
        var annotations = new LinkedHashMap<String, String>();
        annotations.put(MigrationConstants.ANNOTATION_MIGRATION_JOB, "job-1");
        metadata.setAnnotations(annotations);
        residue.setMetadata(metadata);
        when(attachmentAccessor.listForJob("target", "job-1")).thenReturn(Flux.just(residue));

        var detail = service.retry("job-1", request(false, null, null), "admin").block();

        assertThat(detail).isNotNull();
        verify(runner).start("job-1", false, "admin");
    }

    @Test
    void busyLockReturns409WithHolderInfo() {
        job(JobPhase.COMPLETED);
        item(TargetCleanupState.FAILED);
        var holder = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-2");
        holder.setMetadata(metadata);
        holder.ensureSpec();
        holder.ensureStatus().setPhase(JobPhase.COMPLETED);
        holderRef.set(holder);
        when(lockService.tryAcquire(anyString(), any(LockPurpose.class), anyString()))
            .thenReturn(Mono.just(new MigrationLockService.AcquireResult(false,
                lock("job-2", LockPurpose.CLEANUP_RETRY))));

        assertThatThrownBy(() -> service.retry("job-1", request(false, null, null), "admin")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(409);
                assertThat(migrationError.code()).isEqualTo("migration.cleanup.anotherTaskRunning");
                assertThat(migrationError.details())
                    .containsEntry("activeJobName", "job-2")
                    .containsEntry("purpose", "CLEANUP_RETRY");
            });
        verify(runner, never()).start(anyString(), org.mockito.ArgumentMatchers.anyBoolean(),
            anyString());
    }

    @Test
    void successAcquiresCleanupLockReturnsDetailAndStartsRunner() {
        job(JobPhase.CANCELLED);
        item(TargetCleanupState.PENDING);

        var detail = service.retry("job-1", request(false, null, null), "admin").block();

        assertThat(detail).isNotNull();
        verify(lockService).tryAcquire("job-1", LockPurpose.CLEANUP_RETRY, "admin");
        verify(runner).start("job-1", false, "admin");
        assertThat(registry.isActive("job-1")).isTrue();
        registry.unregister("job-1");
    }

    @Test
    void detailFailureReleasesLockAndUnregisters() {
        job(JobPhase.COMPLETED);
        item(TargetCleanupState.FAILED);
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.error(new IllegalStateException()));

        assertThatThrownBy(() -> service.retry("job-1", request(false, null, null), "admin")
            .block()).isInstanceOf(IllegalStateException.class);

        verify(lockService).releaseBestEffort("job-1", LockPurpose.CLEANUP_RETRY);
        assertThat(registry.isActive("job-1")).isFalse();
    }

    @Test
    void completedOldCleanupFailureIsRetryable() {
        job(JobPhase.COMPLETED);
        var item = item(TargetCleanupState.NONE);
        item.getStatus().setOldAttachmentCleanupState(OldAttachmentCleanupState.CLEANUP_FAILED);

        var detail = service.retry("job-1", request(false, null, null), "admin").block();

        assertThat(detail).isNotNull();
        verify(runner).start("job-1", false, "admin");
        registry.unregister("job-1");
    }

    @Test
    void abortedJobRetriesOldCleanupWithDeleteOldDisposition() {
        var job = job(JobPhase.ABORTED);
        job.getStatus().setOldAttachmentDisposition(
            cn.litx.storagemigrator.model.OldAttachmentDisposition.DELETE_OLD);
        var item = item(TargetCleanupState.NONE);
        item.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.PENDING_CLEANUP);

        var detail = service.retry("job-1", request(false, null, null), "admin").block();

        assertThat(detail).isNotNull();
        verify(runner).start("job-1", false, "admin");
        registry.unregister("job-1");
    }

    @Test
    void includeRetainedReferencedRequiresFlagForRetainedItems() {
        job(JobPhase.COMPLETED);
        var item = item(TargetCleanupState.NONE);
        item.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.RETAINED_REFERENCED);

        assertMigrationError(() -> service.retry("job-1", request(false, null, null), "admin")
            .block(), 409, "migration.job.invalidState");
        verify(lockService, never()).tryAcquire(anyString(), any(), anyString());

        var detail = service.retry("job-1", request(true, true, "rescan"), "admin").block();

        assertThat(detail).isNotNull();
        verify(runner).start("job-1", true, "admin");
        registry.unregister("job-1");
    }
}
