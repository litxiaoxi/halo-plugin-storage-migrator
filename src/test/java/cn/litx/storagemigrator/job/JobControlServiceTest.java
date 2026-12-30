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

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import cn.litx.storagemigrator.rewrite.RewriteControlService;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.AbandonRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.RetryRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobControlServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private TransferRunner transferRunner;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private AttachmentCleanupService cleanupService;
    private MigrationLockService lockService;
    private RewriteControlService rewriteControlService;
    private RewriteRunner rewriteRunner;
    private JobControlService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        transferRunner = mock(TransferRunner.class);
        progressService = new TransferProgressService();
        pauseCoordinator = new JobPauseCoordinator();
        cleanupService = mock(AttachmentCleanupService.class);
        lockService = mock(MigrationLockService.class);
        rewriteControlService = mock(RewriteControlService.class);
        rewriteRunner = mock(RewriteRunner.class);
        service = new JobControlService(client, extensionOps, jobQueryService, transferRunner,
            progressService, pauseCoordinator, cleanupService, lockService,
            rewriteControlService, rewriteRunner);

        when(client.fetch(MigrationJob.class, "job-1"))
            .thenAnswer(invocation -> Mono.just(jobRef.get()));
        when(client.fetch(MigrationJob.class, "missing")).thenReturn(Mono.empty());
        when(client.update(any(MigrationJob.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(extensionOps.listItems("job-1")).thenAnswer(invocation ->
            Mono.just(new ArrayList<>(items)));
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
                    .findFirst()
                    .orElseThrow();
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(jobQueryService.refreshDerivedStatus("job-1")).thenReturn(Mono.empty());
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(cleanupService.cleanupNewAttachmentChecked(any(), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
    }

    private static MigrationJob job(JobPhase phase, boolean rewriteReferences) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(rewriteReferences);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new cn.litx.storagemigrator.model.TargetPolicySnapshot(
            "target-config", 1L, 1L,
            new cn.litx.storagemigrator.model.PolicyConstraints(1000L, null, null)));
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
        status.setBytesTransferred(0L);
        status.setTotalBytes(100L);
        return item;
    }

    private void useJob(MigrationJob job, MigrationItem... initialItems) {
        jobRef.set(job);
        items.clear();
        for (var item : initialItems) {
            items.add(item);
        }
        progressService.open("job-1", new ArrayList<>(items));
    }

    // ------------------------------------------------------------------ pause/resume

    @Test
    void pauseImmediatelyTransitionsToPausedWhenIdle() {
        var job = job(JobPhase.RUNNING, false);
        useJob(job, item("item-1", UploadState.PENDING));

        service.pause("job-1", "alice").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.PAUSED);
        assertThat(job.getStatus().getPauseRequested()).isFalse();
        assertThat(job.getStatus().getPausedAt()).isNotNull();
        assertThat(job.getStatus().getPausedBy()).isEqualTo("alice");
        assertThat(pauseCoordinator.isPauseRequested("job-1")).isFalse();
        assertThat(progressService.isTracked("job-1")).isTrue();
    }

    @Test
    void pauseWithInFlightUploadKeepsRunningUntilItSettles() {
        var job = job(JobPhase.RUNNING, false);
        useJob(job, item("item-1", UploadState.PENDING));
        progressService.itemStarted("job-1", "item-1", 100L);

        service.pause("job-1", "alice").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getPauseRequested()).isTrue();
        assertThat(job.getStatus().getPausedAt()).isNull();
        assertThat(pauseCoordinator.isPauseRequested("job-1")).isTrue();
        assertThat(pauseCoordinator.requestedBy("job-1")).isEqualTo("alice");
    }

    @Test
    void pauseIsIdempotentAndRejectsOtherPhases() {
        var job = job(JobPhase.RUNNING, false);
        useJob(job, item("item-1", UploadState.PENDING));
        job.getStatus().setPauseRequested(true);
        service.pause("job-1", "alice").block();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getPauseRequested()).isTrue();

        var paused = job(JobPhase.PAUSED, false);
        useJob(paused, item("item-1", UploadState.PENDING));
        assertThatThrownBy(() -> service.pause("job-1", "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.details()).containsEntry("currentPhase", "PAUSED")
                    .containsEntry("action", "pause")
                    .containsEntry("allowedPhases", List.of("RUNNING"));
            });
    }

    @Test
    void pauseOnMissingJobReturns404() {
        assertThatThrownBy(() -> service.pause("missing", "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.notFound"));
    }

    @Test
    void resumeClearsPauseFieldsResetsWindowAndRestartsRunner() {
        var job = job(JobPhase.PAUSED, false);
        job.getStatus().setPausedAt(java.time.Instant.now());
        job.getStatus().setPausedBy("alice");
        useJob(job, item("item-1", UploadState.PENDING));
        progressService.itemStarted("job-1", "item-1", 100L);
        progressService.find("job-1").orElseThrow().resetItem("item-1", 100L);

        service.resume("job-1", "bob").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getPauseRequested()).isFalse();
        assertThat(job.getStatus().getPausedAt()).isNull();
        assertThat(job.getStatus().getPausedBy()).isNull();
        verify(transferRunner).start("job-1");
    }

    @Test
    void resumeRejectsNonPausedPhase() {
        useJob(job(JobPhase.RUNNING, false), item("item-1", UploadState.PENDING));
        assertThatThrownBy(() -> service.resume("job-1", "bob").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.details()).containsEntry("currentPhase", "RUNNING")
                    .containsEntry("allowedPhases", List.of("PAUSED"));
            });
    }

    // ------------------------------------------------------------------ retry

    @Test
    void retryFailedItemResetsItAndStartsRunner() {
        var job = job(JobPhase.PARTIALLY_FAILED, false);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setError(ErrorInfo.of("UPLOAD_FAILED", "boom"));
        failed.getStatus().setBytesTransferred(50L);
        useJob(job, failed);
        var request = new RetryRequest();
        request.setItemName("item-1");

        service.retry("job-1", request, "alice").block();

        assertThat(failed.getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(failed.getStatus().getError()).isNull();
        assertThat(failed.getStatus().getBytesTransferred()).isZero();
        assertThat(failed.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.NONE);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        verify(transferRunner).start("job-1");
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any());
        assertThat(progressService.find("job-1").orElseThrow().inFlightCount()).isZero();
    }

    @Test
    void retryCleansResidualBeforeResetting() {
        var job = job(JobPhase.RUNNING, false);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-1");
        failed.getStatus().setNewPermalink("/upload/new-1.png");
        failed.getStatus().setVerifyStatus(VerifyStatus.VERIFIED);
        failed.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        useJob(job, failed);

        service.retry("job-1", new RetryRequest(), "alice").block();

        verify(cleanupService).cleanupNewAttachmentChecked("target", "new-1");
        assertThat(failed.getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(failed.getStatus().getNewAttachmentName()).isNull();
        assertThat(failed.getStatus().getNewPermalink()).isNull();
        assertThat(failed.getStatus().getVerifyStatus()).isNull();
        assertThat(failed.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.NONE);
    }

    @Test
    void retryRejectsWhenResidualCleanupStillFails() {
        var job = job(JobPhase.PARTIALLY_FAILED, false);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-1");
        failed.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        useJob(job, failed);
        when(cleanupService.cleanupNewAttachmentChecked("target", "new-1"))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, "delete_timeout")));

        assertThatThrownBy(() -> service.retry("job-1", new RetryRequest(), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.cleanup.pending");
                assertThat(migration.details())
                    .containsEntry("itemName", "item-1")
                    .containsEntry("targetCleanupState", "FAILED")
                    .containsEntry("targetCleanupError", "delete_timeout");
            });
        assertThat(failed.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(failed.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(failed.getStatus().getTargetCleanupError()).isEqualTo("delete_timeout");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.PARTIALLY_FAILED);
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void retryRejectsPausedPhaseAndInvalidTargets() {
        var paused = job(JobPhase.PAUSED, false);
        useJob(paused, item("item-1", UploadState.FAILED));
        assertThatThrownBy(() -> service.retry("job-1", new RetryRequest(), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.job.invalidState");
                assertThat(migration.details()).containsEntry("currentPhase", "PAUSED")
                    .containsEntry("allowedPhases",
                        List.of("RUNNING", "PARTIALLY_FAILED"));
            });

        useJob(job(JobPhase.RUNNING, false), item("item-1", UploadState.TRANSFERRED));
        var named = new RetryRequest();
        named.setItemName("item-1");
        assertThatThrownBy(() -> service.retry("job-1", named, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));

        var missing = new RetryRequest();
        missing.setItemName("nope");
        assertThatThrownBy(() -> service.retry("job-1", missing, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.item.notFound");
                assertThat(migration.details()).containsEntry("itemName", "nope");
            });

        // Omitting both with no failed items is rejected as well.
        assertThatThrownBy(() -> service.retry("job-1", new RetryRequest(), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));
    }

    @Test
    void retryRewriteItemDelegatesToRewriteControlService() {
        useJob(job(JobPhase.RUNNING, true));
        when(rewriteControlService.retry("job-1", "rewrite-1", "alice"))
            .thenReturn(Mono.just(new JobDetail()));
        var request = new RetryRequest();
        request.setRewriteItemName("rewrite-1");

        service.retry("job-1", request, "alice").block();

        verify(rewriteControlService).retry("job-1", "rewrite-1", "alice");
    }

    @Test
    void retryWithoutTargetsInRewritingDelegatesToRewriteControlService() {
        useJob(job(JobPhase.REWRITING, true));
        when(rewriteControlService.retry("job-1", null, "alice"))
            .thenReturn(Mono.just(new JobDetail()));

        service.retry("job-1", new RetryRequest(), "alice").block();

        verify(rewriteControlService).retry("job-1", null, "alice");
    }

    @Test
    void retryAttachmentItemInRewritingIsRejected() {
        useJob(job(JobPhase.REWRITING, true), item("item-1", UploadState.FAILED));
        var request = new RetryRequest();
        request.setItemName("item-1");

        assertThatThrownBy(() -> service.retry("job-1", request, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));
        verify(rewriteControlService, never()).retry(anyString(), any(), anyString());
    }

    @Test
    void retryRejectsBothTargetsProvided() {
        useJob(job(JobPhase.RUNNING, false), item("item-1", UploadState.FAILED));
        var request = new RetryRequest();
        request.setItemName("item-1");
        request.setRewriteItemName("rewrite-1");
        assertThatThrownBy(() -> service.retry("job-1", request, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.request.invalid");
                assertThat(migration.details()).containsEntry("field", "rewriteItemName");
            });
    }

    @Test
    void retryWithoutItemNameRetriesAllFailedItems() {
        var job = job(JobPhase.PARTIALLY_FAILED, false);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.FAILED),
            item("item-3", UploadState.TRANSFERRED));

        service.retry("job-1", new RetryRequest(), "alice").block();

        assertThat(items.get(0).getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(items.get(1).getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(items.get(2).getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
    }

    // ------------------------------------------------------------------ abandon

    @Test
    void abandonLastFailedWithZeroTransferredAutoCancelsAndReleasesLock() {
        var job = job(JobPhase.PARTIALLY_FAILED, true);
        useJob(job, item("item-1", UploadState.FAILED));

        service.abandon("job-1", new AbandonRequest(), "alice").block();

        var abandoned = items.get(0);
        assertThat(abandoned.getStatus().getUploadState()).isEqualTo(UploadState.ABANDONED);
        assertThat(abandoned.getStatus().getAbandonedBy()).isEqualTo("alice");
        assertThat(abandoned.getStatus().getAbandonedAt()).isNotNull();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
        assertThat(job.getStatus().getFinishedAt()).isNotNull();
        assertThat(job.getStatus().getTransferredCount()).isZero();
        assertThat(job.getStatus().getAbandonedCount()).isEqualTo(1);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
        assertThat(progressService.isTracked("job-1")).isFalse();
    }

    @Test
    void abandonBestEffortCleanupFailureIsRecordedWithoutBlocking() {
        var job = job(JobPhase.PARTIALLY_FAILED, false);
        var failed = item("item-1", UploadState.FAILED);
        failed.getStatus().setNewAttachmentName("new-1");
        useJob(job, failed);
        when(cleanupService.cleanupNewAttachmentChecked("target", "new-1"))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, "delete_timeout")));

        service.abandon("job-1", new AbandonRequest(), "alice").block();

        assertThat(failed.getStatus().getUploadState()).isEqualTo(UploadState.ABANDONED);
        assertThat(failed.getStatus().getTargetCleanupState()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(failed.getStatus().getTargetCleanupError()).isEqualTo("delete_timeout");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CANCELLED);
    }

    @Test
    void abandonInPausedWithPendingItemsKeepsPaused() {
        var job = job(JobPhase.PAUSED, false);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.PENDING));

        service.abandon("job-1", new AbandonRequest(), "alice").block();

        assertThat(items.get(0).getStatus().getUploadState()).isEqualTo(UploadState.ABANDONED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.PAUSED);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
        assertThat(progressService.isTracked("job-1")).isTrue();
    }

    @Test
    void abandonInPausedWithoutPendingEntersGate() {
        var job = job(JobPhase.PAUSED, false);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.TRANSFERRED));

        service.abandon("job-1", new AbandonRequest(), "alice").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
        assertThat(progressService.isTracked("job-1")).isFalse();
    }

    @Test
    void abandonWithRemainingFailedStaysPartiallyFailed() {
        var job = job(JobPhase.PARTIALLY_FAILED, false);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.FAILED),
            item("item-3", UploadState.TRANSFERRED));
        var request = new AbandonRequest();
        request.setItemNames(List.of("item-1"));

        service.abandon("job-1", request, "alice").block();

        assertThat(items.get(0).getStatus().getUploadState()).isEqualTo(UploadState.ABANDONED);
        assertThat(items.get(1).getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.PARTIALLY_FAILED);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void abandonAllFailedAfterTransferredEntersRewritingWhenEnabled() {
        var job = job(JobPhase.PARTIALLY_FAILED, true);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.TRANSFERRED));

        service.abandon("job-1", new AbandonRequest(), "alice").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        assertThat(job.getStatus().getFinishedAt()).isNull();
    }

    @Test
    void abandonValidatesTargetsAndPhase() {
        useJob(job(JobPhase.REWRITING, false), item("item-1", UploadState.FAILED));
        assertThatThrownBy(() -> service.abandon("job-1", new AbandonRequest(), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));

        useJob(job(JobPhase.RUNNING, false), item("item-1", UploadState.TRANSFERRED),
            item("item-2", UploadState.PENDING));
        // Omitting itemNames with no FAILED items is rejected.
        assertThatThrownBy(() -> service.abandon("job-1", new AbandonRequest(), "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));

        var nonFailed = new AbandonRequest();
        nonFailed.setItemNames(List.of("item-1"));
        assertThatThrownBy(() -> service.abandon("job-1", nonFailed, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.invalidState"));

        var missing = new AbandonRequest();
        missing.setItemNames(List.of("nope"));
        assertThatThrownBy(() -> service.abandon("job-1", missing, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.item.notFound");
                assertThat(migration.details()).containsEntry("itemName", "nope");
            });
    }

    @Test
    void abandonSpecifiedItemsOnly() {
        var job = job(JobPhase.RUNNING, false);
        useJob(job, item("item-1", UploadState.FAILED), item("item-2", UploadState.FAILED),
            item("item-3", UploadState.PENDING));
        var request = new AbandonRequest();
        request.setItemNames(List.of("item-2"));

        service.abandon("job-1", request, "alice").block();

        assertThat(items.get(0).getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(items.get(1).getStatus().getUploadState()).isEqualTo(UploadState.ABANDONED);
        assertThat(items.get(2).getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        verify(jobQueryService).detail("job-1", false);
    }
}
