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
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class OrphanRecoveryServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private AttachmentAccessor attachmentAccessor;
    private AttachmentCleanupService cleanupService;
    private TransferItemProcessor itemProcessor;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private OrphanRecoveryService service;

    private final List<MigrationItem> items = new ArrayList<>();
    private final List<Attachment> attachments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        cleanupService = mock(AttachmentCleanupService.class);
        itemProcessor = mock(TransferItemProcessor.class);
        progressService = new TransferProgressService();
        pauseCoordinator = new JobPauseCoordinator();
        service = new OrphanRecoveryService(client, extensionOps, attachmentAccessor,
            cleanupService, itemProcessor, progressService, pauseCoordinator);

        var job = job();
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(attachmentAccessor.listByPolicy("target"))
            .thenAnswer(invocation -> Flux.fromIterable(attachments));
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
        when(cleanupService.cleanupNewAttachmentChecked(any(), any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
        when(itemProcessor.evaluateCandidate(any(), anyString(), any()))
            .thenReturn(Mono.just(TransferItemProcessor.CandidateEvaluation.ok()));
        when(itemProcessor.adoptAndVerify(any(), anyString(), any())).thenReturn(Mono.just(true));
    }

    private static MigrationJob job() {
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
        job.ensureStatus().setPhase(JobPhase.RUNNING);
        return job;
    }

    private MigrationItem addItem(String name, String oldAttachment, UploadState state) {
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
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        items.add(item);
        return item;
    }

    private Attachment addAttachment(String name, String jobName, String migratedFrom) {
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

    @Test
    void pendingItemWithoutCandidatesStaysUntouched() {
        addItem("item-1", "old-1", UploadState.PENDING);

        service.recoverOrphans("job-1").block();

        verify(extensionOps, never()).update(eq(MigrationItem.class), anyString(), any(), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
    }

    @Test
    void validCandidateIsClaimedAndExtrasCleaned() {
        addItem("item-1", "old-1", UploadState.VERIFYING);
        addAttachment("att-a", "job-1", "old-1");
        addAttachment("att-b", "job-1", "old-1");
        when(itemProcessor.evaluateCandidate(any(), eq("item-1"), any()))
            .thenAnswer(invocation -> {
                Attachment candidate = invocation.getArgument(2);
                return Mono.just("att-b".equals(candidate.getMetadata().getName())
                    ? TransferItemProcessor.CandidateEvaluation.ok()
                    : TransferItemProcessor.CandidateEvaluation.invalid("mismatch"));
            });

        service.recoverOrphans("job-1").block();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("att-a"), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("att-b"), any());
        verify(itemProcessor).adoptAndVerify(any(), eq("item-1"),
            org.mockito.ArgumentMatchers.argThat(
                candidate -> candidate != null && candidate.getMetadata() != null
                    && "att-b".equals(candidate.getMetadata().getName())));
    }

    @Test
    void allCandidatesInvalidResetItemToPending() {
        var item = addItem("item-1", "old-1", UploadState.UPLOADED);
        item.getStatus().setError(new cn.litx.storagemigrator.model.ErrorInfo("UPLOAD_FAILED", "x"));
        addAttachment("att-a", "job-1", "old-1");
        when(itemProcessor.evaluateCandidate(any(), anyString(), any()))
            .thenReturn(Mono.just(TransferItemProcessor.CandidateEvaluation.invalid("bad")));

        service.recoverOrphans("job-1").block();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("att-a"), any());
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(item.getStatus().getNewAttachmentName()).isNull();
        assertThat(item.getStatus().getError()).isNull();
        assertThat(item.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.NONE);
        verify(itemProcessor, never()).adoptAndVerify(any(), anyString(), any());
    }

    @Test
    void allCandidatesInvalidWithCleanupFailureMarksItemFailed() {
        var item = addItem("item-1", "old-1", UploadState.UPLOADED);
        addAttachment("att-a", "job-1", "old-1");
        when(itemProcessor.evaluateCandidate(any(), anyString(), any()))
            .thenReturn(Mono.just(TransferItemProcessor.CandidateEvaluation.invalid("bad")));
        when(cleanupService.cleanupNewAttachmentChecked(any(), any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, "TARGET_POLICY_MISSING")));

        service.recoverOrphans("job-1").block();

        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode()).isEqualTo("UPLOAD_FAILED");
        assertThat(item.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(item.getStatus().getTargetCleanupError()).isEqualTo("TARGET_POLICY_MISSING");
    }

    @Test
    void inFlightItemWithoutCandidatesResetsToPending() {
        var item = addItem("item-1", "old-1", UploadState.UPLOADING);

        service.recoverOrphans("job-1").block();

        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        verify(itemProcessor, never()).adoptAndVerify(any(), anyString(), any());
    }

    @Test
    void activelyUploadingItemIsNeverResetToPending() {
        var item = addItem("item-1", "old-1", UploadState.UPLOADING);
        assertThat(pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService))
            .isTrue();

        service.recoverOrphans("job-1").block();

        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.UPLOADING);
        verify(extensionOps, never()).update(eq(MigrationItem.class), anyString(), any(), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
    }

    @Test
    void failedItemAnnotatedMatchesAreCleanedAsResidue() {
        var item = addItem("item-1", "old-1", UploadState.FAILED);
        item.getStatus().setError(new cn.litx.storagemigrator.model.ErrorInfo("UPLOAD_FAILED", "x"));
        addAttachment("att-a", "job-1", "old-1");

        service.recoverOrphans("job-1").block();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("att-a"), any());
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getNewAttachmentName()).isEqualTo("att-a");
        assertThat(item.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void transferredItemIsSkippedEvenWithAnnotatedAttachment() {
        var item = addItem("item-1", "old-1", UploadState.TRANSFERRED);
        item.getStatus().setNewAttachmentName("att-new");
        addAttachment("att-new", "job-1", "old-1");

        service.recoverOrphans("job-1").block();

        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        verify(itemProcessor, never()).adoptAndVerify(any(), anyString(), any());
        verify(extensionOps, never()).update(eq(MigrationItem.class), anyString(), any(), any());
    }
}
