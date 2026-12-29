package cn.litx.storagemigrator.rollback;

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
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.model.ConflictAction;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteConflictReason;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RollbackControlServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private MigrationLockService lockService;
    private RollbackItemProcessor itemProcessor;
    private RollbackRunner rollbackRunner;
    private JobPauseCoordinator pauseCoordinator;
    private RewriteCoordinator rewriteCoordinator;
    private TransferProgressService progressService;
    private RollbackControlService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        lockService = mock(MigrationLockService.class);
        itemProcessor = mock(RollbackItemProcessor.class);
        rollbackRunner = mock(RollbackRunner.class);
        pauseCoordinator = new JobPauseCoordinator();
        rewriteCoordinator = new RewriteCoordinator();
        progressService = new TransferProgressService();
        service = new RollbackControlService(client, extensionOps, jobQueryService,
            pauseCoordinator, rewriteCoordinator, progressService, lockService, itemProcessor,
            rollbackRunner);

        when(client.fetch(eq(MigrationJob.class), anyString()))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(client.fetch(eq(RewriteItem.class), anyString()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                return Mono.justOrEmpty(rewriteItems.stream()
                    .filter(item -> name.equals(item.getMetadata().getName()))
                    .findFirst().orElse(null));
            });
        when(extensionOps.update(eq(MigrationJob.class), anyString(), any(), any()))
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
        when(extensionOps.listItems(anyString()))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.listRewriteItems(anyString()))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(rewriteItems)));
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(jobQueryService.refreshDerivedStatus("job-1")).thenReturn(Mono.empty());
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(rollbackRunner.kick(anyString())).thenReturn(Mono.empty());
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
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private RewriteItem rewriteItem(String name, RewriteItemState state) {
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-1");
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = item.ensureStatus();
        status.setState(state);
        status.setReplacedCount(1);
        if (state == RewriteItemState.ROLLBACK_CONFLICT) {
            var conflict = new RewriteItem.RewriteConflict();
            var field = new RewriteItem.RewriteConflictField();
            field.setPath("/spec/cover");
            field.setReason(RewriteConflictReason.MODIFIED);
            field.setCurrentHash("a".repeat(64));
            field.setExpectedHash("b".repeat(64));
            conflict.setFields(List.of(field));
            status.setConflict(conflict);
        }
        rewriteItems.add(item);
        return item;
    }

    private MigrationItem transferredItem(String name) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-1");
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        items.add(item);
        return item;
    }

    // ------------------------------------------------------------------ whole rollback

    @Test
    void rollbackRejectsMissingJobAndUnsupportedPhases() {
        assertCode(() -> service.rollback("missing", "alice").block(),
            "migration.job.notFound");
        for (var phase : List.of(JobPhase.CANCELLING, JobPhase.CANCEL_CLEANING,
            JobPhase.ROLLING_BACK, JobPhase.ROLLBACK_AWAITING_CONFLICT,
            JobPhase.ROLLBACK_CLEANING, JobPhase.COMPLETED, JobPhase.ROLLED_BACK,
            JobPhase.CANCELLED, JobPhase.ABORTED)) {
            job(phase);
            assertCode(() -> service.rollback("job-1", "alice").block(),
                "migration.job.invalidState");
        }
        verify(rollbackRunner, never()).kick(anyString());
    }

    @Test
    void rollbackFromTransferPhasePersistsAuditStopsAndKicks() {
        for (var phase : List.of(JobPhase.RUNNING, JobPhase.PAUSED,
            JobPhase.PARTIALLY_FAILED, JobPhase.REWRITING, JobPhase.AWAITING_CONFIRM)) {
            var job = job(phase);
            job.getStatus().setPauseRequested(true);
            pauseCoordinator = new JobPauseCoordinator();
            rewriteCoordinator = new RewriteCoordinator();
            rebuildService();

            service.rollback("job-1", "alice").block();

            var status = job.getStatus();
            assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
            assertThat(status.getRollbackStartedBy()).isEqualTo("alice");
            assertThat(status.getRollbackStartedAt()).isNotNull();
            assertThat(status.getPauseRequested()).isFalse();
            assertThat(pauseCoordinator.isStopRequested("job-1")).isTrue();
            assertThat(rewriteCoordinator.isStopRequested("job-1")).isTrue();
        }
        verify(rollbackRunner, org.mockito.Mockito.times(5)).kick("job-1");
    }

    private void rebuildService() {
        service = new RollbackControlService(client, extensionOps, jobQueryService,
            pauseCoordinator, rewriteCoordinator, progressService, lockService, itemProcessor,
            rollbackRunner);
    }

    // ------------------------------------------------------------------ rollback-resolve

    @Test
    void resolveConflictValidatesInputAndState() {
        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        assertCode(() -> service.resolveConflict("job-1", " ", "OVERWRITE", "alice").block(),
            "migration.request.invalid");
        assertCode(() -> service.resolveConflict("job-1", "rw-1", "NOPE", "alice").block(),
            "migration.job.dispositionRequired");

        jobRef.set(null);
        assertCode(() -> service.resolveConflict("job-1", "rw-1", "SKIP", "alice").block(),
            "migration.job.notFound");

        job(JobPhase.REWRITING);
        assertCode(() -> service.resolveConflict("job-1", "rw-1", "SKIP", "alice").block(),
            "migration.job.invalidState");

        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        assertCode(() -> service.resolveConflict("job-1", "nope", "SKIP", "alice").block(),
            "migration.rewriteItem.notFound");

        rewriteItem("rw-1", RewriteItemState.ROLLED_BACK);
        assertCode(() -> service.resolveConflict("job-1", "rw-1", "SKIP", "alice").block(),
            "migration.job.invalidState");
        verify(itemProcessor, never()).applyConflictAction(any(), any(), any());
    }

    @Test
    void resolveConflictInAwaitingConfirmUpdatesItemAndKeepsPhase() {
        job(JobPhase.AWAITING_CONFIRM);
        var conflict = rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);
        var resolved = rewriteItem("rw-2", RewriteItemState.ROLLED_BACK);
        when(itemProcessor.applyConflictAction(any(), any(), eq(ConflictAction.SKIP)))
            .thenReturn(Mono.just(resolved));

        service.resolveConflict("job-1", "rw-1", "SKIP", "alice").block();

        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
        verify(itemProcessor).applyConflictAction(any(), eq(conflict), eq(ConflictAction.SKIP));
        verify(jobQueryService).detail("job-1", false);
    }

    @Test
    void resolveLastConflictInWholeRollbackWithTransferredEntersChoice() {
        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);
        transferredItem("item-1");
        when(itemProcessor.applyConflictAction(any(), any(), any()))
            .thenAnswer(invocation -> {
                var item = (RewriteItem) invocation.getArgument(1);
                item.getStatus().setState(RewriteItemState.ROLLED_BACK);
                item.getStatus().setConflict(null);
                return Mono.just(item);
            });

        service.resolveConflict("job-1", "rw-1", "OVERWRITE", "alice").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLBACK_AWAITING_CHOICE);
        assertThat(status.getFinishedAt()).isNull();
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void resolveLastConflictInWholeRollbackWithoutTransferredReleasesLock() {
        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);
        when(itemProcessor.applyConflictAction(any(), any(), any()))
            .thenAnswer(invocation -> {
                var item = (RewriteItem) invocation.getArgument(1);
                item.getStatus().setState(RewriteItemState.ROLLBACK_SKIPPED_USER);
                item.getStatus().setConflict(null);
                return Mono.just(item);
            });

        service.resolveConflict("job-1", "rw-1", "SKIP", "alice").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
        assertThat(status.getFinishedAt()).isNotNull();
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void resolveConflictKeepsAwaitingConflictWhileOthersRemain() {
        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);
        rewriteItem("rw-2", RewriteItemState.ROLLBACK_CONFLICT);
        when(itemProcessor.applyConflictAction(any(), any(), any()))
            .thenAnswer(invocation -> {
                var item = (RewriteItem) invocation.getArgument(1);
                item.getStatus().setState(RewriteItemState.ROLLED_BACK);
                item.getStatus().setConflict(null);
                return Mono.just(item);
            });

        service.resolveConflict("job-1", "rw-1", "OVERWRITE", "alice").block();

        assertThat(jobRef.get().getStatus().getPhase())
            .isEqualTo(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    // ------------------------------------------------------------------ single record rollback

    @Test
    void singleRollbackValidatesPhaseStateAndAction() {
        job(JobPhase.AWAITING_CONFIRM);
        rewriteItem("rw-1", RewriteItemState.PENDING);
        assertCode(() -> service.rollbackRewriteItem("job-1", "rw-1", null, "alice").block(),
            "migration.job.invalidState");
        assertCode(() -> service.rollbackRewriteItem("job-1", "rw-1", "BAD", "alice").block(),
            "migration.job.dispositionRequired");

        job(JobPhase.REWRITING);
        assertCode(() -> service.rollbackRewriteItem("job-1", "rw-1", null, "alice").block(),
            "migration.job.invalidState");

        job(JobPhase.AWAITING_CONFIRM);
        assertCode(() -> service.rollbackRewriteItem("job-1", "missing", null, "alice").block(),
            "migration.rewriteItem.notFound");
        verify(itemProcessor, never()).rollbackRewritten(any(), any());
    }

    @Test
    void singleRollbackRewrittenRestoresAndReturnsItemDetail() {
        job(JobPhase.AWAITING_CONFIRM);
        var item = rewriteItem("rw-1", RewriteItemState.REWRITTEN);
        item.getSpec().setPermalink("/archives/p");
        when(itemProcessor.rollbackRewritten(any(), eq(item)))
            .thenAnswer(invocation -> {
                item.getStatus().setState(RewriteItemState.ROLLED_BACK);
                return Mono.just(item);
            });

        var detail = service.rollbackRewriteItem("job-1", "rw-1", null, "alice").block();

        assertThat(detail).isNotNull();
        assertThat(detail.getName()).isEqualTo("rw-1");
        assertThat(detail.getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void singleRollbackConflictWithoutActionReturns409WithDetails() {
        job(JobPhase.AWAITING_CONFIRM);
        var item = rewriteItem("rw-1", RewriteItemState.REWRITTEN);
        when(itemProcessor.rollbackRewritten(any(), eq(item)))
            .thenAnswer(invocation -> {
                item.getStatus().setState(RewriteItemState.ROLLBACK_CONFLICT);
                var conflict = new RewriteItem.RewriteConflict();
                var field = new RewriteItem.RewriteConflictField();
                field.setPath("/spec/cover");
                field.setReason(RewriteConflictReason.MODIFIED);
                field.setCurrentHash("c".repeat(64));
                field.setExpectedHash("d".repeat(64));
                conflict.setFields(List.of(field));
                item.getStatus().setConflict(conflict);
                return Mono.just(item);
            });

        assertThatThrownBy(() -> service.rollbackRewriteItem("job-1", "rw-1", null, "alice")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migration = (MigrationException) error;
                assertThat(migration.code()).isEqualTo("migration.rollback.conflict");
                assertThat(migration.details()).containsKeys("rewriteItemName", "record",
                    "conflicts");
            });
        verify(itemProcessor, never()).applyConflictAction(any(), any(), any());
    }

    @Test
    void singleRollbackConflictWithActionResolves() {
        job(JobPhase.AWAITING_CONFIRM);
        var item = rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);
        when(itemProcessor.applyConflictAction(any(), eq(item), eq(ConflictAction.OVERWRITE)))
            .thenAnswer(invocation -> {
                item.getStatus().setState(RewriteItemState.ROLLED_BACK);
                item.getStatus().setConflict(null);
                return Mono.just(item);
            });

        var detail = service.rollbackRewriteItem("job-1", "rw-1", "OVERWRITE", "alice").block();

        assertThat(detail.getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
    }

    @Test
    void singleRollbackAlreadyConflictWithoutActionReturns409() {
        job(JobPhase.AWAITING_CONFIRM);
        rewriteItem("rw-1", RewriteItemState.ROLLBACK_CONFLICT);

        assertThatThrownBy(() -> service.rollbackRewriteItem("job-1", "rw-1", null, "alice")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.rollback.conflict"));
    }

    // ------------------------------------------------------------------ rollback disposition

    @Test
    void rollbackDispositionValidatesAndParses() {
        jobRef.set(null);
        assertCode(() -> service.setRollbackDisposition("job-1", "KEEP_NEW", "alice").block(),
            "migration.job.notFound");

        job(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        assertCode(() -> service.setRollbackDisposition("job-1", "KEEP_NEW", "alice").block(),
            "migration.job.invalidState");

        job(JobPhase.ROLLBACK_AWAITING_CHOICE);
        assertCode(() -> service.setRollbackDisposition("job-1", null, "alice").block(),
            "migration.job.dispositionRequired");
        assertCode(() -> service.setRollbackDisposition("job-1", "BOTH", "alice").block(),
            "migration.job.dispositionRequired");
        assertThat(jobRef.get().getStatus().getPhase())
            .isEqualTo(JobPhase.ROLLBACK_AWAITING_CHOICE);
    }

    @Test
    void rollbackDispositionKeepNewTransitionsRolledBackAndReleasesLock() {
        job(JobPhase.ROLLBACK_AWAITING_CHOICE);
        transferredItem("item-1");

        service.setRollbackDisposition("job-1", "KEEP_NEW", "alice").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
        assertThat(status.getNewAttachmentDisposition())
            .isEqualTo(NewAttachmentDisposition.KEEP_NEW);
        assertThat(status.getRollbackDispositionBy()).isEqualTo("alice");
        assertThat(status.getRollbackDispositionAt()).isNotNull();
        assertThat(status.getFinishedAt()).isNotNull();
        assertThat(items.get(0).getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
        verify(rollbackRunner, never()).start(anyString());
    }

    @Test
    void rollbackDispositionDeleteNewEntersCleaningMarksPendingAndStartsRunner() {
        job(JobPhase.ROLLBACK_AWAITING_CHOICE);
        var transferred = transferredItem("item-1");
        var pending = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-2");
        pending.setMetadata(metadata);
        pending.ensureSpec().setJobName("job-1");
        pending.ensureStatus().setUploadState(UploadState.PENDING);
        pending.getStatus().setTargetCleanupState(TargetCleanupState.NONE);
        items.add(pending);

        service.setRollbackDisposition("job-1", "DELETE_NEW", "alice").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLBACK_CLEANING);
        assertThat(status.getNewAttachmentDisposition())
            .isEqualTo(NewAttachmentDisposition.DELETE_NEW);
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(pending.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        verify(rollbackRunner).start("job-1");
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void rollbackDispositionDoesNotOverwriteConcurrentRunnerCleanupState() {
        job(JobPhase.ROLLBACK_AWAITING_CHOICE);
        var transferred = transferredItem("item-1");
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                var job = jobRef.get();
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                // Simulate the recovery patrol's RollbackRunner finishing this
                // item while the disposition request was still running.
                if (job.getStatus().getPhase() == JobPhase.ROLLBACK_CLEANING) {
                    transferred.getStatus().setTargetCleanupState(TargetCleanupState.CLEANED);
                }
                return Mono.just(job);
            });

        service.setRollbackDisposition("job-1", "DELETE_NEW", "alice").block();

        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLBACK_CLEANING);
        assertThat(transferred.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable,
        String code) {
        assertThatThrownBy(callable)
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code()).isEqualTo(code));
    }
}
