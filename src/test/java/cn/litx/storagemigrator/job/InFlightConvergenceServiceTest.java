package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class InFlightConvergenceServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private TransferItemProcessor itemProcessor;
    private AttachmentCleanupService cleanupService;
    private AttachmentAccessor attachmentAccessor;
    private JobPauseCoordinator pauseCoordinator;
    private TransferProgressService progressService;
    private InFlightConvergenceService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        itemProcessor = mock(TransferItemProcessor.class);
        cleanupService = mock(AttachmentCleanupService.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        pauseCoordinator = new JobPauseCoordinator();
        progressService = new TransferProgressService();
        service = new InFlightConvergenceService(client, extensionOps, itemProcessor,
            cleanupService, attachmentAccessor, pauseCoordinator, Duration.ofMillis(40),
            Duration.ofMillis(5));

        jobRef.set(job());
        when(client.fetch(MigrationJob.class, "job-1"))
            .thenAnswer(invocation -> Mono.just(jobRef.get()));
        when(client.fetch(MigrationItem.class, "item-1"))
            .thenAnswer(invocation -> Mono.just(items.get(0)));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.update(eq(MigrationItem.class), anyString(), any(), any()))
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
        when(attachmentAccessor.listByPolicy(any())).thenReturn(Flux.empty());
        when(cleanupService.cleanupNewAttachmentChecked(any(), any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
    }

    private static MigrationJob job() {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-item-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(false);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("target-config", 1L, 1L,
            new PolicyConstraints(1000L, null, null)));
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(JobPhase.CANCELLING);
        return job;
    }

    private static MigrationItem item(String state) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-item-1");
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("a.txt");
        snapshot.setSize(100L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.valueOf(state));
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    private void useItem(MigrationItem item) {
        items.clear();
        items.add(item);
    }

    private static Attachment candidate(String name, String migratedFrom, boolean terminating) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        if (terminating) {
            metadata.setDeletionTimestamp(Instant.now());
        }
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

    @Test
    void noUncertainItemsConvergesImmediately() {
        useItem(item("PENDING"));

        assertThat(service.converge("job-1").block()).isTrue();

        verify(attachmentAccessor, never()).listByPolicy(any());
        verify(itemProcessor, never()).adoptAndVerify(any(), any(), any());
    }

    @Test
    void pendingItemWithInProcessHandleIsWaitedFor() {
        var item = item("PENDING");
        useItem(item);
        progressService.open("job-1", List.of(item));
        assertThat(pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService))
            .isTrue();

        assertThat(service.converge("job-1").block()).isFalse();
        verify(itemProcessor, never()).adoptAndVerify(any(), any(), any());
    }

    @Test
    void activeInProcessUploadTimesOutAndReturnsFalse() {
        var item = item("UPLOADING");
        useItem(item);
        progressService.open("job-1", List.of(item));
        pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService);

        assertThat(service.converge("job-1").block()).isFalse();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.UPLOADING);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
    }

    @Test
    void interruptedItemWithoutCandidateIsMarkedFailed() {
        var item = item("UPLOADING");
        useItem(item);

        assertThat(service.converge("job-1").block()).isTrue();

        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.UPLOAD_FAILED);
        assertThat(item.getStatus().getError().getMessage())
            .isEqualTo(InFlightConvergenceService.UPLOAD_INTERRUPTED_MESSAGE);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
    }

    @Test
    void uncertainItemClaimsAnnotatedCandidateAndVerifies() {
        var item = item("UPLOADING");
        useItem(item);
        var candidate = candidate("new-1", "old-item-1", false);
        when(attachmentAccessor.listByPolicy("target")).thenReturn(Flux.just(candidate));
        when(itemProcessor.adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            any(Attachment.class))).thenAnswer(invocation -> {
                item.getStatus().setUploadState(UploadState.TRANSFERRED);
                item.getStatus().setNewAttachmentName("new-1");
                return Mono.just(true);
            });

        assertThat(service.converge("job-1").block()).isTrue();

        verify(itemProcessor).adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            eq(candidate));
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
    }

    @Test
    void preferredCandidateIsClaimedAndExtrasAreCleaned() {
        var item = item("VERIFYING");
        item.getStatus().setNewAttachmentName("new-b");
        useItem(item);
        var first = candidate("new-a", "old-item-1", false);
        var preferred = candidate("new-b", "old-item-1", false);
        when(attachmentAccessor.listByPolicy("target")).thenReturn(Flux.just(first, preferred));
        when(itemProcessor.adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            any(Attachment.class))).thenAnswer(invocation -> {
                item.getStatus().setUploadState(UploadState.TRANSFERRED);
                return Mono.just(true);
            });

        assertThat(service.converge("job-1").block()).isTrue();

        verify(itemProcessor).adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            eq(preferred));
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-a"), any());
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("new-b"), any());
        assertThat(item.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.NONE);
    }

    @Test
    void onlyTerminatingCandidateIsCleanedAndItemMarkedFailed() {
        var item = item("UPLOADING");
        useItem(item);
        var terminating = candidate("new-1", "old-item-1", true);
        when(attachmentAccessor.listByPolicy("target")).thenReturn(Flux.just(terminating));

        assertThat(service.converge("job-1").block()).isTrue();

        verify(cleanupService, times(1)).cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any());
        verify(itemProcessor, never()).adoptAndVerify(any(), any(), any());
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void recordedNewAttachmentNameIsCleanedWhenCandidateAbsent() {
        var item = item("VERIFYING");
        item.getStatus().setNewAttachmentName("new-missing");
        useItem(item);

        assertThat(service.converge("job-1").block()).isTrue();

        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-missing"), any());
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    @Test
    void extraCleanupFailureIsRecordedOnTransferredItem() {
        var item = item("UPLOADING");
        useItem(item);
        var chosen = candidate("new-1", "old-item-1", false);
        var extra = candidate("new-2", "old-item-1", false);
        when(attachmentAccessor.listByPolicy("target")).thenReturn(Flux.just(extra, chosen));
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, "delete_timeout")));
        when(itemProcessor.adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            any(Attachment.class))).thenAnswer(invocation -> {
                item.getStatus().setUploadState(UploadState.TRANSFERRED);
                return Mono.just(true);
            });

        assertThat(service.converge("job-1").block()).isTrue();

        verify(itemProcessor).adoptAndVerify(any(MigrationJob.class), eq("item-1"),
            eq(chosen));
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(item.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(item.getStatus().getTargetCleanupError()).isEqualTo("delete_timeout");
    }
}
