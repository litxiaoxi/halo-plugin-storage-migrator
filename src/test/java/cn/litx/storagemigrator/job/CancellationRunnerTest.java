package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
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
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class CancellationRunnerTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private InFlightConvergenceService convergenceService;
    private AttachmentCleanupService cleanupService;
    private AttachmentAccessor attachmentAccessor;
    private UrlLedgerService ledgerService;
    private MigrationLockService lockService;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private CancellationRunner runner;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        convergenceService = mock(InFlightConvergenceService.class);
        cleanupService = mock(AttachmentCleanupService.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        ledgerService = mock(UrlLedgerService.class);
        lockService = mock(MigrationLockService.class);
        progressService = new TransferProgressService();
        pauseCoordinator = new JobPauseCoordinator();
        runner = new CancellationRunner(client, extensionOps, convergenceService, cleanupService,
            attachmentAccessor, ledgerService, lockService, progressService, pauseCoordinator,
            Duration.ofMillis(1), Duration.ofMillis(1), new BackgroundTaskRegistry());

        when(client.fetch(MigrationJob.class, "job-1"))
            .thenAnswer(invocation -> Mono.just(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.update(org.mockito.ArgumentMatchers.eq(MigrationJob.class),
            org.mockito.ArgumentMatchers.eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(jobRef.get());
                return Mono.just(jobRef.get());
            });
        when(extensionOps.update(org.mockito.ArgumentMatchers.eq(MigrationItem.class),
            anyString(), any(), any()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                var item = items.stream()
                    .filter(candidate -> name.equals(candidate.getMetadata().getName()))
                    .findFirst()
                    .orElseThrow();
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(convergenceService.converge("job-1")).thenReturn(Mono.just(true));
        when(cleanupService.cleanupNewAttachmentChecked(any(), any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
        when(attachmentAccessor.listByPolicy(any())).thenReturn(Flux.empty());
        when(ledgerService.revokeJobGenerations("job-1")).thenReturn(Mono.just(0));
        when(lockService.releaseBestEffort(any(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
    }

    private static MigrationJob job(JobPhase phase, NewAttachmentDisposition disposition) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-item-1", "old-item-2"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(false);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("target-config", 1L, 1L,
            new PolicyConstraints(1000L, null, null)));
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(phase);
        status.setNewAttachmentDisposition(disposition);
        status.setPauseRequested(false);
        return job;
    }

    private static MigrationItem item(String name, UploadState state) {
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
        snapshot.setDisplayName("a.txt");
        snapshot.setSize(100L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    private void useJob(MigrationJob job, MigrationItem... initialItems) {
        jobRef.set(job);
        items.clear();
        items.addAll(List.of(initialItems));
        progressService.open("job-1", new ArrayList<>(items));
    }

    private static Attachment attachment(String name, String migratedFrom) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        var annotations = new LinkedHashMap<String, String>();
        annotations.put(MigrationConstants.ANNOTATION_MIGRATION_JOB, "job-1");
        annotations.put(MigrationConstants.ANNOTATION_MIGRATED_FROM, migratedFrom);
        metadata.setAnnotations(annotations);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName("target");
        attachment.setSpec(spec);
        return attachment;
    }

    // ------------------------------------------------------------------ branches

    @Test
    void nonCancellingJobIsNoop() {
        useJob(job(JobPhase.AWAITING_CONFIRM, null), item("item-1", UploadState.TRANSFERRED));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        verify(convergenceService, never()).converge(anyString());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        verify(ledgerService, never()).revokeJobGenerations(anyString());
        verify(lockService, never()).releaseBestEffort(anyString(), any());
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
    }

    @Test
    void convergeUnfinishedReturnsFalseWithoutSideEffects() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        useJob(job, item("item-1", UploadState.UPLOADING));
        when(convergenceService.converge("job-1")).thenReturn(Mono.just(false));

        assertThat(runner.convergeOnce("job-1").block()).isFalse();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLING);
        assertThat(job.getStatus().getFinishedAt()).isNull();
        verify(ledgerService, never()).revokeJobGenerations(anyString());
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void keepNewWithTransferredFinalizesCancelledAndKeepsNewAttachment() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-1");
        useJob(job, transferred, item("item-2", UploadState.PENDING));
        pauseCoordinator.markStopRequested("job-1");

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        var status = job.getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(status.getFinishedAt()).isNotNull();
        assertThat(status.getAttachmentCount()).isEqualTo(2);
        assertThat(status.getTransferredCount()).isEqualTo(1);
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        assertThat(items.get(1).getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        verify(ledgerService).revokeJobGenerations("job-1");
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
        assertThat(progressService.isTracked("job-1")).isFalse();
        assertThat(pauseCoordinator.isStopRequested("job-1")).isFalse();
    }

    @Test
    void deleteNewCleansTransferredAndFinalizesCancelled() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.DELETE_NEW);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-1");
        useJob(job, transferred);

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(job.getStatus().getFinishedAt()).isNotNull();
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(transferred.getStatus().getTargetCleanupError()).isNull();
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any());
        verify(ledgerService).revokeJobGenerations("job-1");
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void deleteNewRecordsSharedObjectRetentionAndCleanupFailure() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.DELETE_NEW);
        var shared = item("item-1", UploadState.TRANSFERRED);
        shared.getStatus().setNewAttachmentName("new-shared");
        var failing = item("item-2", UploadState.TRANSFERRED);
        failing.getStatus().setNewAttachmentName("new-fail");
        useJob(job, shared, failing);
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-shared"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.RETAINED_SHARED_OBJECT, null)));
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-fail"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, AttachmentCleanupService.DELETE_TIMEOUT)));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(shared.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
        assertThat(shared.getStatus().getTargetCleanupError()).isNull();
        assertThat(failing.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FAILED);
        assertThat(failing.getStatus().getTargetCleanupError())
            .isEqualTo(AttachmentCleanupService.DELETE_TIMEOUT);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void zeroTransferredSkipsCancelCleaningAndCleansFailedResidue() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.DELETE_NEW);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-1");
        failed.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        useJob(job, failed, item("item-2", UploadState.PENDING));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(job.getStatus().getFinishedAt()).isNotNull();
        assertThat(failed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any());
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void failedItemResidueDiscoveredByAnnotationsIsRecordedAndCleaned() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var failed = item("item-1", UploadState.FAILED);
        useJob(job, failed);
        when(attachmentAccessor.listByPolicy("target"))
            .thenReturn(Flux.just(attachment("residue-1", "old-item-1")));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(failed.getStatus().getNewAttachmentName()).isEqualTo("residue-1");
        assertThat(failed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("residue-1"), any());
    }

    @Test
    void alreadyCleanedFailedItemIsNotDeletedAgain() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-1");
        failed.getStatus().setTargetCleanupState(TargetCleanupState.CLEANED);
        useJob(job, failed);

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
    }

    @Test
    void transferredNewAttachmentIsNotScannedAsResidue() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-1");
        var failed = item("item-2", UploadState.ABANDONED);
        useJob(job, transferred, failed);
        when(attachmentAccessor.listByPolicy("target"))
            .thenReturn(Flux.just(attachment("new-1", "old-item-1")));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
    }

    @Test
    void cleanupExceptionIsRecordedAsFailed() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.DELETE_NEW);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-1");
        useJob(job, transferred);
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any()))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FAILED);
        assertThat(transferred.getStatus().getTargetCleanupError()).startsWith("cleanup_failed:");
    }

    @Test
    void cancelCleaningPhaseRecoveryIdempotentlyCleansAndFinalizes() {
        var job = job(JobPhase.CANCEL_CLEANING, NewAttachmentDisposition.DELETE_NEW);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-1");
        transferred.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        useJob(job, transferred);

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        verify(convergenceService, never()).converge(anyString());
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void residualCleanupSharedObjectResultIsPersisted() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-shared");
        failed.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        useJob(job, failed);
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-shared"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.RETAINED_SHARED_OBJECT, null)));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(failed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
    }

    @Test
    void failedItemNewAttachmentScanUsesAttachmentMarkedWithJobAnnotations() {
        var job = job(JobPhase.CANCELLING, NewAttachmentDisposition.KEEP_NEW);
        var failed = item("item-1", UploadState.FAILED);
        useJob(job, failed);
        var annotated = attachment("residue-2", "old-item-1");
        Map<String, String> annotations = annotated.getMetadata().getAnnotations();
        annotations.put(MigrationConstants.ANNOTATION_MIGRATION_JOB, "other-job");
        when(attachmentAccessor.listByPolicy("target")).thenReturn(Flux.just(annotated));

        assertThat(runner.convergeOnce("job-1").block()).isTrue();

        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        assertThat(failed.getStatus().getNewAttachmentName()).isNull();
    }
}
