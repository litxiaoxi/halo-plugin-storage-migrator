package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.CancelRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobCancellationServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private CancellationRunner cancellationRunner;
    private JobCancellationService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        progressService = new TransferProgressService();
        pauseCoordinator = new JobPauseCoordinator();
        cancellationRunner = mock(CancellationRunner.class);
        service = new JobCancellationService(client, extensionOps, jobQueryService,
            progressService, pauseCoordinator, cancellationRunner);

        when(client.fetch(MigrationJob.class, "job-1"))
            .thenAnswer(invocation -> Mono.just(jobRef.get()));
        when(client.fetch(MigrationJob.class, "missing")).thenReturn(Mono.empty());
        when(extensionOps.listRewriteItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(rewriteItems)));
        when(extensionOps.update(org.mockito.ArgumentMatchers.eq(MigrationJob.class),
            org.mockito.ArgumentMatchers.eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(jobRef.get());
                return Mono.just(jobRef.get());
            });
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
    }

    private static MigrationJob job(JobPhase phase) {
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
        var status = job.ensureStatus();
        status.setPhase(phase);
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
        rewriteItems.clear();
        progressService.open("job-1", new ArrayList<>(items));
    }

    private static CancelRequest request(String disposition) {
        var request = new CancelRequest();
        request.setNewAttachmentDisposition(disposition);
        return request;
    }

    // ------------------------------------------------------------------ acceptance

    @Test
    void cancelMissingJobReturns404() {
        assertThatThrownBy(() -> service.cancel("missing", request("KEEP_NEW"), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.notFound"));
    }

    @Test
    void cancelRequiresDispositionWithoutChangingState() {
        var job = job(JobPhase.RUNNING);
        useJob(job, item("item-1", UploadState.PENDING));

        for (var request : List.of(new CancelRequest(), request(""), request("delete_new"),
            request("DELETE"))) {
            assertThatThrownBy(() -> service.cancel("job-1", request, "alice").block())
                .isInstanceOf(MigrationException.class)
                .satisfies(error -> {
                    var migration = (MigrationException) error;
                    assertThat(migration.code()).isEqualTo("migration.job.dispositionRequired");
                    assertThat(migration.status().value()).isEqualTo(422);
                    assertThat(migration.details())
                        .containsEntry("field", "newAttachmentDisposition")
                        .containsEntry("allowedValues", List.of("KEEP_NEW", "DELETE_NEW"));
                });
        }
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getNewAttachmentDisposition()).isNull();
        assertThat(job.getStatus().getCancelledBy()).isNull();
        assertThat(progressService.isTracked("job-1")).isTrue();
        verify(cancellationRunner, never()).start(anyString());
    }

    @Test
    void cancelRejectedInDisallowedPhases() {
        for (var phase : List.of(JobPhase.REWRITING, JobPhase.AWAITING_CONFIRM,
            JobPhase.CLEANING, JobPhase.CANCELLING, JobPhase.CANCEL_CLEANING,
            JobPhase.ROLLING_BACK, JobPhase.ROLLBACK_AWAITING_CONFLICT,
            JobPhase.ROLLBACK_AWAITING_CHOICE, JobPhase.ROLLBACK_CLEANING,
            JobPhase.COMPLETED, JobPhase.ROLLED_BACK, JobPhase.CANCELLED,
            JobPhase.ABORTED)) {
            useJob(job(phase), item("item-1", UploadState.PENDING));
            assertThatThrownBy(() -> service.cancel("job-1", request("KEEP_NEW"), "alice").block())
                .isInstanceOf(MigrationException.class)
                .satisfies(error -> {
                    var migration = (MigrationException) error;
                    assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                    assertThat(migration.details())
                        .containsEntry("currentPhase", phase.name())
                        .containsEntry("action", "cancel")
                        .containsEntry("allowedPhases",
                            List.of("RUNNING", "PAUSED", "PARTIALLY_FAILED"));
                });
            verify(cancellationRunner, never()).start(anyString());
        }
    }

    @Test
    void cancelRunningWithPauseFinalizingAcceptedAndStopsUploads() {
        var job = job(JobPhase.RUNNING);
        job.getStatus().setPauseRequested(true);
        useJob(job, item("item-1", UploadState.UPLOADING));
        pauseCoordinator.markPauseRequested("job-1", "alice");
        pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService);

        service.cancel("job-1", request("KEEP_NEW"), "bob").block();

        var status = job.getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.CANCELLING);
        assertThat(status.getNewAttachmentDisposition()).isEqualTo(NewAttachmentDisposition.KEEP_NEW);
        assertThat(status.getCancelledBy()).isEqualTo("bob");
        assertThat(status.getCancelledAt()).isNotNull();
        assertThat(status.getCancelledFromPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(status.getPauseRequested()).isFalse();
        assertThat(status.getPausedAt()).isNull();
        assertThat(status.getPausedBy()).isNull();
        assertThat(pauseCoordinator.isStopRequested("job-1")).isTrue();
        assertThat(pauseCoordinator.isPauseRequested("job-1")).isFalse();
        assertThat(progressService.isTracked("job-1")).isFalse();
        verify(cancellationRunner).start("job-1");
        verify(jobQueryService).detail("job-1", false);
    }

    @Test
    void cancelPausedAndPartiallyFailedAcceptedWithSourcePhase() {
        var paused = job(JobPhase.PAUSED);
        paused.getStatus().setPausedAt(Instant.now());
        paused.getStatus().setPausedBy("alice");
        useJob(paused, item("item-1", UploadState.PENDING));
        service.cancel("job-1", request("DELETE_NEW"), "bob").block();
        assertThat(paused.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLING);
        assertThat(paused.getStatus().getCancelledFromPhase()).isEqualTo(JobPhase.PAUSED);
        assertThat(paused.getStatus().getNewAttachmentDisposition())
            .isEqualTo(NewAttachmentDisposition.DELETE_NEW);
        assertThat(paused.getStatus().getPausedAt()).isNull();
        assertThat(paused.getStatus().getPausedBy()).isNull();
        verify(cancellationRunner).start("job-1");

        var partial = job(JobPhase.PARTIALLY_FAILED);
        useJob(partial, item("item-1", UploadState.FAILED));
        service.cancel("job-1", request("KEEP_NEW"), "carol").block();
        assertThat(partial.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLING);
        assertThat(partial.getStatus().getCancelledFromPhase())
            .isEqualTo(JobPhase.PARTIALLY_FAILED);
        assertThat(partial.getStatus().getCancelledBy()).isEqualTo("carol");
    }

    @Test
    void cancelRejectedWhenRewriteItemsExist() {
        var job = job(JobPhase.RUNNING);
        useJob(job, item("item-1", UploadState.TRANSFERRED));
        var rewriteItem = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName("rewrite-1");
        rewriteItem.setMetadata(metadata);
        rewriteItems.add(rewriteItem);

        assertThatThrownBy(() -> service.cancel("job-1", request("KEEP_NEW"), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.status().value()).isEqualTo(409);
                assertThat(migration.details())
                    .containsEntry("rewriteItemNames", List.of("rewrite-1"));
            });
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getNewAttachmentDisposition()).isNull();
        verify(cancellationRunner, never()).start(anyString());
    }

    @Test
    void repeatedCancelReturns409WhenAlreadyCancelling() {
        var job = job(JobPhase.CANCELLING);
        useJob(job, item("item-1", UploadState.PENDING));

        assertThatThrownBy(() -> service.cancel("job-1", request("KEEP_NEW"), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.details())
                    .containsEntry("currentPhase", "CANCELLING");
            });
        verify(cancellationRunner, never()).start(anyString());
    }

    @Test
    void phaseChangedBeforeUpdateReturnsConflict() {
        var job = job(JobPhase.RUNNING);
        useJob(job, item("item-1", UploadState.PENDING));
        // Simulate a concurrent transition before the optimistic update runs.
        when(extensionOps.update(org.mockito.ArgumentMatchers.eq(MigrationJob.class),
            org.mockito.ArgumentMatchers.eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                job.getStatus().setPhase(JobPhase.AWAITING_CONFIRM);
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                return Mono.just(job);
            });

        assertThatThrownBy(() -> service.cancel("job-1", request("KEEP_NEW"), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.details())
                    .containsEntry("currentPhase", "AWAITING_CONFIRM");
            });
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(job.getStatus().getNewAttachmentDisposition()).isNull();
        verify(cancellationRunner, never()).start(anyString());
    }
}
