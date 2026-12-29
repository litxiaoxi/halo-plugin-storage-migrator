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

import cn.litx.storagemigrator.confirm.CleaningRunner;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ForceAbortRequest;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobForceAbortServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private MigrationLockService lockService;
    private JobPauseCoordinator pauseCoordinator;
    private CancellationRunner cancellationRunner;
    private TransferRunner transferRunner;
    private TransferProgressService progressService;
    private JobForceAbortService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        lockService = mock(MigrationLockService.class);
        pauseCoordinator = new JobPauseCoordinator();
        cancellationRunner = mock(CancellationRunner.class);
        transferRunner = mock(TransferRunner.class);
        progressService = new TransferProgressService();
        var rewriteCoordinator = new RewriteCoordinator();
        var rewriteRunner = mock(RewriteRunner.class);
        var rollbackRunner = mock(RollbackRunner.class);
        var cleaningRunner = mock(CleaningRunner.class);
        service = new JobForceAbortService(client, extensionOps, jobQueryService, lockService,
            pauseCoordinator, cancellationRunner, transferRunner, progressService,
            rewriteCoordinator, rewriteRunner, rollbackRunner, cleaningRunner,
            Duration.ofMillis(500), Duration.ofMillis(5));

        when(client.fetch(eq(MigrationJob.class), anyString()))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.update(eq(MigrationJob.class), anyString(), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(jobRef.get());
                return Mono.just(jobRef.get());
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
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(cancellationRunner.isActive(anyString())).thenReturn(false);
        when(transferRunner.isActive(anyString())).thenReturn(false);
    }

    private MigrationJob job(JobPhase phase, OldAttachmentDisposition oldDisposition) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        job.ensureSpec().setTargetPolicyName("target");
        var status = job.ensureStatus();
        status.setPhase(phase);
        status.setOldAttachmentDisposition(oldDisposition);
        status.setPauseRequested(false);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item(String name, UploadState state,
        OldAttachmentCleanupState oldCleanup, TargetCleanupState targetCleanup) {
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
        snapshot.setSize(10L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setOldAttachmentCleanupState(oldCleanup);
        status.setTargetCleanupState(targetCleanup);
        items.add(item);
        return item;
    }

    private static ForceAbortRequest request(Boolean confirm, String reason) {
        var request = new ForceAbortRequest();
        request.setConfirm(confirm);
        request.setReason(reason);
        return request;
    }

    private static MigrationException expectError(Mono<?> mono) {
        try {
            mono.block();
        } catch (MigrationException error) {
            return error;
        }
        throw new AssertionError("expected MigrationException");
    }

    @Test
    void missingJobReturns404() {
        var error = expectError(service.forceAbort("job-1", request(true, "x"), "admin"));
        assertThat(error.status().value()).isEqualTo(404);
        assertThat(error.code()).isEqualTo("migration.job.notFound");
    }

    @Test
    void terminalJobIsRejectedWith409() {
        job(JobPhase.COMPLETED, null);
        var error = expectError(service.forceAbort("job-1", request(true, "x"), "admin"));
        assertThat(error.status().value()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("migration.job.invalidState");
        assertThat(error.details()).containsEntry("action", "force-abort")
            .containsEntry("currentPhase", "COMPLETED");
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void confirmAndReasonAreRequired() {
        job(JobPhase.RUNNING, null);
        var confirmError = expectError(service.forceAbort("job-1", request(false, "x"), "admin"));
        assertThat(confirmError.status().value()).isEqualTo(422);
        assertThat(confirmError.code()).isEqualTo("migration.job.confirmRequired");
        assertThat(confirmError.details()).containsEntry("action", "force-abort");

        var reasonError = expectError(service.forceAbort("job-1", request(true, "  "), "admin"));
        assertThat(reasonError.status().value()).isEqualTo(422);
        assertThat(reasonError.code()).isEqualTo("migration.job.reasonRequired");

        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
    }

    @Test
    void runningJobTransitionsToAbortedWithAuditAndReleasesLock() {
        var job = job(JobPhase.RUNNING, null);
        var failedItem = item("item-1", UploadState.FAILED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);

        var detail = service.forceAbort("job-1", request(true, "  stuck forever "),
            "admin").block();

        assertThat(detail).isNotNull();
        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ABORTED);
        assertThat(status.getAbortedBy()).isEqualTo("admin");
        assertThat(status.getAbortedAt()).isNotNull();
        assertThat(status.getAbortReason()).isEqualTo("stuck forever");
        assertThat(status.getAbortedFromPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(status.getFinishedAt()).isNotNull();
        assertThat(status.getPauseRequested()).isFalse();
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
        assertThat(failedItem.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        assertThat(job.getStatus().getFailedCount()).isEqualTo(1);
    }

    @Test
    void cleaningJobNormalizesUnfinishedOldCleanupStates() {
        job(JobPhase.CLEANING, OldAttachmentDisposition.DELETE_OLD);
        var kept = item("item-1", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);
        var failed = item("item-2", UploadState.TRANSFERRED,
            OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        var deleted = item("item-3", UploadState.TRANSFERRED,
            OldAttachmentCleanupState.DELETED, TargetCleanupState.NONE);
        var nonTransferred = item("item-4", UploadState.FAILED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);

        service.forceAbort("job-1", request(true, "stuck"), "admin").block();

        assertThat(kept.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.PENDING_CLEANUP);
        assertThat(failed.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(deleted.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.DELETED);
        assertThat(nonTransferred.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.KEPT);
        assertThat(jobRef.get().getStatus().getAbortedFromPhase())
            .isEqualTo(JobPhase.CLEANING);
    }

    @Test
    void cancelCleaningJobNormalizesUnfinishedTargetCleanupStates() {
        job(JobPhase.CANCEL_CLEANING, null);
        var none = item("item-1", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);
        var failed = item("item-2", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.FAILED);
        var cleaned = item("item-3", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.CLEANED);
        var retained = item("item-4", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.RETAINED_SHARED_OBJECT);
        var nonTransferred = item("item-5", UploadState.FAILED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);

        service.forceAbort("job-1", request(true, "stuck"), "admin").block();

        assertThat(none.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(failed.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FAILED);
        assertThat(cleaned.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(retained.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
        assertThat(nonTransferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
    }

    @Test
    void rollbackCleaningJobNormalizesTargetCleanupStatesToo() {
        job(JobPhase.ROLLBACK_CLEANING, null);
        var pending = item("item-1", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.PENDING);
        var none = item("item-2", UploadState.TRANSFERRED, OldAttachmentCleanupState.KEPT,
            TargetCleanupState.NONE);

        service.forceAbort("job-1", request(true, "stuck"), "admin").block();

        assertThat(pending.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(none.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(jobRef.get().getStatus().getAbortedFromPhase())
            .isEqualTo(JobPhase.ROLLBACK_CLEANING);
    }

    @Test
    void waitsForInFlightUploadsBeforeAborting() {
        job(JobPhase.RUNNING, null);
        pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService);
        var finished = new AtomicReference<>(false);
        new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            finished.set(true);
            pauseCoordinator.finishItem("job-1", "item-1");
        }).start();

        var start = System.nanoTime();
        service.forceAbort("job-1", request(true, "stuck"), "admin").block();
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(finished.get()).isTrue();
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ABORTED);
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(20);
    }
}
