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
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.InFlightConvergenceService;
import cn.litx.storagemigrator.job.JobPauseCoordinator;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.job.ResidualCleanupService;
import cn.litx.storagemigrator.job.TransferProgressService;
import cn.litx.storagemigrator.job.UrlLedgerService;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RollbackWarning;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.web.dto.RollbackWarningsResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RollbackRunnerTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private InFlightConvergenceService convergenceService;
    private ResidualCleanupService residualCleanupService;
    private RollbackWarningService warningService;
    private RollbackItemProcessor itemProcessor;
    private RewriteCoordinator rewriteCoordinator;
    private UrlLedgerService ledgerService;
    private MigrationLockService lockService;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private AttachmentCleanupService cleanupService;
    private ReferenceScanService referenceScanService;
    private AttachmentUrlService urlService;
    private RollbackRunner runner;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        convergenceService = mock(InFlightConvergenceService.class);
        residualCleanupService = mock(ResidualCleanupService.class);
        warningService = mock(RollbackWarningService.class);
        itemProcessor = mock(RollbackItemProcessor.class);
        rewriteCoordinator = new RewriteCoordinator();
        ledgerService = mock(UrlLedgerService.class);
        lockService = mock(MigrationLockService.class);
        progressService = new TransferProgressService();
        pauseCoordinator = new JobPauseCoordinator();
        cleanupService = mock(AttachmentCleanupService.class);
        referenceScanService = mock(ReferenceScanService.class);
        urlService = mock(AttachmentUrlService.class);
        when(urlService.siteOrigin()).thenReturn(Optional.empty());
        runner = new RollbackRunner(client, extensionOps, convergenceService,
            residualCleanupService, warningService, itemProcessor, rewriteCoordinator,
            ledgerService, lockService, progressService, pauseCoordinator, cleanupService,
            referenceScanService, urlService, Duration.ofMillis(20),
            Duration.ofMillis(5), Duration.ofMillis(5),
            new cn.litx.storagemigrator.job.BackgroundTaskRegistry());

        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.listRewriteItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(rewriteItems)));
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
        when(convergenceService.converge("job-1")).thenReturn(Mono.just(true));
        when(residualCleanupService.cleanupFailedResiduals("job-1")).thenReturn(Mono.empty());
        when(ledgerService.revokeJobGenerations("job-1")).thenReturn(Mono.just(1));
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(itemProcessor.inverseReplacer(any(MigrationJob.class)))
            .thenReturn(UrlReplacer.empty());
        when(warningService.evaluate(any())).thenReturn(Mono.just(emptyEvaluation()));
        when(referenceScanService.scanByName(any()))
            .thenReturn(Mono.just(ReferenceScanService.ScanResult.empty()));
    }

    private static RollbackWarningService.RollbackEvaluation emptyEvaluation() {
        return new RollbackWarningService.RollbackEvaluation(
            new RollbackWarningsResult("2026-12-27T00:00:00Z", new ArrayList<>(),
                new ArrayList<>()),
            Map.of());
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
        spec.setName("post-" + name);
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = item.ensureStatus();
        status.setState(state);
        status.setReplacedCount(1);
        rewriteItems.add(item);
        return item;
    }

    private MigrationItem item(String name, UploadState state) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-" + name);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        items.add(item);
        return item;
    }

    // ------------------------------------------------------------------ ROLLING_BACK

    @Test
    void rollingBackWithConflictsEntersAwaitingConflictAndPersistsChecks() {
        job(JobPhase.ROLLING_BACK);
        var rw1 = rewriteItem("rw-1", RewriteItemState.REWRITTEN);
        var rw2 = rewriteItem("rw-2", RewriteItemState.PENDING);
        var transferred = item("item-1", UploadState.TRANSFERRED);
        when(itemProcessor.rollbackRewrittenUsing(any(), eq(rw1)))
            .thenAnswer(invocation -> {
                rw1.getStatus().setState(RewriteItemState.ROLLBACK_CONFLICT);
                return Mono.just(rw1);
            });
        when(itemProcessor.markSkippedUnwritten(eq(rw2)))
            .thenAnswer(invocation -> {
                rw2.getStatus().setState(RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN);
                return Mono.just(rw2);
            });
        var check = new SourceCheck(Instant.parse("2026-12-27T00:00:00Z"),
            SourceCheckStatus.MISSING, List.of());
        var warning = new RollbackWarning("item-1", "old-item-1", SourceCheckStatus.MISSING,
            List.of());
        var evaluation = new RollbackWarningService.RollbackEvaluation(
            new RollbackWarningsResult("2026-12-27T00:00:00Z", List.of(warning),
                new ArrayList<>()),
            Map.of("item-1", check));
        when(warningService.evaluate(any())).thenReturn(Mono.just(evaluation));

        var done = runner.processOnce("job-1").block();

        assertThat(done).isTrue();
        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLBACK_AWAITING_CONFLICT);
        assertThat(status.getFinishedAt()).isNull();
        assertThat(status.getRollbackWarnings()).hasSize(1);
        assertThat(status.getRollbackWarnings().get(0).getStatus())
            .isEqualTo(SourceCheckStatus.MISSING);
        assertThat(transferred.getStatus().getSourceCheck()).isEqualTo(check);
        assertThat(rw1.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        assertThat(rw2.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN);
        verify(residualCleanupService).cleanupFailedResiduals("job-1");
        verify(ledgerService).revokeJobGenerations("job-1");
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void rollingBackWithoutConflictsWithTransferredEntersChoice() {
        job(JobPhase.ROLLING_BACK);
        var rw1 = rewriteItem("rw-1", RewriteItemState.REWRITTEN);
        item("item-1", UploadState.TRANSFERRED);
        when(itemProcessor.rollbackRewrittenUsing(any(), eq(rw1)))
            .thenAnswer(invocation -> {
                rw1.getStatus().setState(RewriteItemState.ROLLED_BACK);
                return Mono.just(rw1);
            });

        runner.processOnce("job-1").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLBACK_AWAITING_CHOICE);
        assertThat(status.getFinishedAt()).isNull();
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void rollingBackWithoutTransferredOrConflictsReleasesLock() {
        job(JobPhase.ROLLING_BACK);

        runner.processOnce("job-1").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
        assertThat(status.getFinishedAt()).isNotNull();
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void rollingBackReturnsFalseWhenInFlightUploadsNotConverged() {
        job(JobPhase.ROLLING_BACK);
        when(convergenceService.converge("job-1")).thenReturn(Mono.just(false));

        var done = runner.processOnce("job-1").block();

        assertThat(done).isFalse();
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
        verify(itemProcessor, never()).rollbackRewrittenUsing(any(), any());
        verify(ledgerService, never()).revokeJobGenerations(anyString());
    }

    @Test
    void rollingBackReturnsFalseWhenRewriteInFlightTimesOut() {
        job(JobPhase.ROLLING_BACK);
        rewriteCoordinator.tryStart("job-1", "rw-inflight");

        var done = runner.processOnce("job-1").block();

        assertThat(done).isFalse();
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
        verify(ledgerService, never()).revokeJobGenerations(anyString());
    }

    @Test
    void rollingBackItemErrorKeepsRollingBackPhase() {
        job(JobPhase.ROLLING_BACK);
        var rw1 = rewriteItem("rw-1", RewriteItemState.REWRITTEN);
        when(itemProcessor.rollbackRewrittenUsing(any(), eq(rw1)))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        var done = runner.processOnce("job-1").block();

        assertThat(done).isFalse();
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
        verify(ledgerService, never()).revokeJobGenerations(anyString());
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void nonRollbackPhaseIsNoop() {
        job(JobPhase.AWAITING_CONFIRM);

        var done = runner.processOnce("job-1").block();

        assertThat(done).isTrue();
        verify(convergenceService, never()).converge(anyString());
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
    }

    // ------------------------------------------------------------------ ROLLBACK_CLEANING

    @Test
    void rollbackCleaningRetainsReferencedAndCleansOthers() {
        job(JobPhase.ROLLBACK_CLEANING);
        var referenced = item("item-1", UploadState.TRANSFERRED);
        referenced.getStatus().setNewAttachmentName("new-1");
        referenced.getStatus().setNewPermalink("/upload/new-1.png");
        referenced.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        var cleanable = item("item-2", UploadState.TRANSFERRED);
        cleanable.getStatus().setNewAttachmentName("new-2");
        cleanable.getStatus().setNewPermalink("/upload/new-2.png");
        cleanable.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        var failedUpload = item("item-3", UploadState.FAILED);

        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of("item-1"))));
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));

        runner.processOnce("job-1").block();

        assertThat(referenced.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_REFERENCED);
        assertThat(cleanable.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(failedUpload.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        verify(referenceScanService).scanByName(org.mockito.ArgumentMatchers.argThat(
            urls -> urls.containsKey("item-1") && urls.containsKey("item-2")));
        verify(cleanupService, never()).cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any());
        verify(cleanupService).cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any());
        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
        assertThat(status.getFinishedAt()).isNotNull();
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void rollbackCleaningScanErrorAbortsPassAndRetainsNewAttachments() {
        job(JobPhase.ROLLBACK_CLEANING);
        var referenced = item("item-1", UploadState.TRANSFERRED);
        referenced.getStatus().setNewAttachmentName("new-1");
        referenced.getStatus().setNewPermalink("/upload/new-1.png");
        referenced.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        var cleanable = item("item-2", UploadState.TRANSFERRED);
        cleanable.getStatus().setNewAttachmentName("new-2");
        cleanable.getStatus().setNewPermalink("/upload/new-2.png");
        cleanable.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(),
                List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1")),
                Set.of())));

        assertThatThrownBy(() -> runner.processOnce("job-1").block())
            .hasMessageContaining("引用扫描失败");

        assertThat(referenced.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        assertThat(cleanable.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.PENDING);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString(), any());
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLBACK_CLEANING);
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void rollbackCleaningRecordsSharedObjectAndFailureThenFinalizes() {
        job(JobPhase.ROLLBACK_CLEANING);
        var shared = item("item-1", UploadState.TRANSFERRED);
        shared.getStatus().setNewAttachmentName("new-1");
        shared.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);
        var failure = item("item-2", UploadState.TRANSFERRED);
        failure.getStatus().setNewAttachmentName("new-2");
        failure.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);

        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-1"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.RETAINED_SHARED_OBJECT, null)));
        when(cleanupService.cleanupNewAttachmentChecked(eq("target"), eq("new-2"), any()))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, "TARGET_POLICY_MISSING")));

        runner.processOnce("job-1").block();

        assertThat(shared.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
        assertThat(failure.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FAILED);
        assertThat(failure.getStatus().getTargetCleanupError())
            .isEqualTo("TARGET_POLICY_MISSING");
        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
        verify(lockService).releaseBestEffort("job-1", LockPurpose.MIGRATION);
    }

    @Test
    void rollbackCleaningSkipsAlreadyConcludedItems() {
        job(JobPhase.ROLLBACK_CLEANING);
        var alreadyCleaned = item("item-1", UploadState.TRANSFERRED);
        alreadyCleaned.getStatus().setNewAttachmentName("new-1");
        alreadyCleaned.getStatus().setTargetCleanupState(TargetCleanupState.CLEANED);
        var alreadyFailed = item("item-2", UploadState.TRANSFERRED);
        alreadyFailed.getStatus().setNewAttachmentName("new-2");
        alreadyFailed.getStatus().setTargetCleanupState(TargetCleanupState.FAILED);

        runner.processOnce("job-1").block();

        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        verify(referenceScanService, never()).scanByName(any());
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
    }

    @Test
    void rollbackCleaningBlankAttachmentMarksCleaned() {
        job(JobPhase.ROLLBACK_CLEANING);
        var item = item("item-1", UploadState.TRANSFERRED);
        item.getStatus().setTargetCleanupState(TargetCleanupState.PENDING);

        runner.processOnce("job-1").block();

        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        verify(cleanupService, never()).cleanupNewAttachmentChecked(any(), any(), any());
        verify(referenceScanService, never()).scanByName(any());
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.ROLLED_BACK);
    }
}
