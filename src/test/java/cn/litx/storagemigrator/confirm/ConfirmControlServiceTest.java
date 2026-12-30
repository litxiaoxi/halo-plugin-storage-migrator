package cn.litx.storagemigrator.confirm;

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
import cn.litx.storagemigrator.model.HealthCheckCode;
import cn.litx.storagemigrator.model.HealthCheckIssue;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ConfirmRequest;
import cn.litx.storagemigrator.web.dto.HealthCheckProgressView;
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

class ConfirmControlServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private HealthCheckService healthCheckService;
    private MigrationLockService lockService;
    private CleaningRunner cleaningRunner;
    private ConfirmControlService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        healthCheckService = mock(HealthCheckService.class);
        lockService = mock(MigrationLockService.class);
        cleaningRunner = mock(CleaningRunner.class);
        service = new ConfirmControlService(client, extensionOps, jobQueryService,
            healthCheckService, lockService, cleaningRunner, new TransferProgressService(),
            new JobPauseCoordinator(), new RewriteCoordinator());

        when(client.fetch(eq(MigrationJob.class), anyString())).thenReturn(Mono.empty());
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
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(healthCheckService.evaluateAndPersist(anyString(), any(), any()))
            .thenReturn(Mono.just(passedResult()));
    }

    private static HealthCheckResult passedResult() {
        return new HealthCheckResult(Instant.parse("2026-12-27T00:00:00Z"), true,
            new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
            new ArrayList<>(), null);
    }

    private MigrationJob job(JobPhase phase, boolean rewrite) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(rewrite);
        spec.setOptions(options);
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item() {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        item.ensureSpec().setJobName("job-1");
        item.ensureSpec().setAttachmentName("old-1");
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        items.add(item);
        return item;
    }

    private static ConfirmRequest request(String disposition, Boolean ackUnverifiable,
        Boolean ackBreak) {
        var request = new ConfirmRequest();
        request.setOldAttachmentDisposition(disposition);
        request.setAcknowledgeUnverifiableHealth(ackUnverifiable);
        request.setAcknowledgeOldLinksWillBreak(ackBreak);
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
    void healthCheckProgressRequiresExistingJob() {
        assertMigrationError(() -> service.healthCheckProgress("missing").block(),
            404, "migration.job.notFound");
        job(JobPhase.AWAITING_CONFIRM, true);
        var progress = new HealthCheckProgressView();
        progress.setAvailable(true);
        progress.setRunning(true);
        progress.setStage("CHECKING_NEW_ATTACHMENTS");
        when(healthCheckService.healthCheckProgress("job-1")).thenReturn(progress);
        var result = service.healthCheckProgress("job-1").block();
        assertThat(result).isNotNull();
        assertThat(result.isRunning()).isTrue();
    }

    @Test
    void missingJobReturns404() {
        assertMigrationError(() -> service.confirm("missing", request("KEEP_OLD", true, true),
            "admin").block(), 404, "migration.job.notFound");
    }

    @Test
    void wrongPhaseReturns409() {
        job(JobPhase.REWRITING, true);
        assertMigrationError(() -> service.confirm("job-1", request("KEEP_OLD", true, true),
            "admin").block(), 409, "migration.job.invalidState");
        verify(healthCheckService, never()).evaluateAndPersist(anyString(), any(), any());
    }

    @Test
    void rollbackConflictRewriteItemRejectsWithNames() {
        job(JobPhase.AWAITING_CONFIRM, true);
        var conflict = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName("rw-1");
        conflict.setMetadata(metadata);
        conflict.ensureSpec().setJobName("job-1");
        conflict.ensureStatus().setState(RewriteItemState.ROLLBACK_CONFLICT);
        rewriteItems.add(conflict);

        assertThatThrownBy(() -> service.confirm("job-1", request("KEEP_OLD", true, true),
            "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(409);
                assertThat(migrationError.code()).isEqualTo("migration.job.invalidState");
                assertThat(migrationError.details()).containsEntry("rewriteItemNames",
                    List.of("rw-1"));
            });
        verify(healthCheckService, never()).evaluateAndPersist(anyString(), any(), any());
    }

    @Test
    void missingDispositionReturns422WithoutHealthCheck() {
        job(JobPhase.AWAITING_CONFIRM, true);
        assertMigrationError(() -> service.confirm("job-1", request(null, true, true),
            "admin").block(), 422, "migration.job.dispositionRequired");
        assertMigrationError(() -> service.confirm("job-1", request("BOGUS", true, true),
            "admin").block(), 422, "migration.job.dispositionRequired");
        verify(healthCheckService, never()).evaluateAndPersist(anyString(), any(), any());
    }

    @Test
    void healthFailuresReturn412AndKeepState() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        item();
        var failure = new HealthCheckIssue("item-1", "old-1",
            HealthCheckCode.NEW_URL_UNREACHABLE, "新附件链接不可访问（http_404）");
        var result = new HealthCheckResult(Instant.parse("2026-12-27T00:00:00Z"), false,
            List.of(failure), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
            new ArrayList<>(), null);
        when(healthCheckService.evaluateAndPersist(anyString(), any(), any()))
            .thenReturn(Mono.just(result));

        assertThatThrownBy(() -> service.confirm("job-1", request("KEEP_OLD", true, true),
            "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(412);
                assertThat(migrationError.code()).isEqualTo("migration.confirm.healthCheckFailed");
                assertThat(migrationError.details()).containsKey("failures");
            });
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(job.getStatus().getOldAttachmentDisposition()).isNull();
        assertThat(job.getStatus().getConfirmedBy()).isNull();
    }

    @Test
    void unverifiableRequiresAcknowledgement() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        var issue = new HealthCheckIssue("item-1", "old-1",
            HealthCheckCode.NEW_URL_UNVERIFIABLE, "新附件链接无法验证（timeout）");
        var result = new HealthCheckResult(Instant.parse("2026-12-27T00:00:00Z"), true,
            new ArrayList<>(), List.of(issue), new ArrayList<>(), new ArrayList<>(),
            new ArrayList<>(), null);
        when(healthCheckService.evaluateAndPersist(anyString(), any(), any()))
            .thenReturn(Mono.just(result));

        assertMigrationError(() -> service.confirm("job-1", request("KEEP_OLD", false, true),
            "admin").block(), 422, "migration.job.unverifiableAckRequired");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
    }

    @Test
    void deleteOldWithoutRewriteRequiresOldLinksAck() {
        var job = job(JobPhase.AWAITING_CONFIRM, false);
        item();

        assertMigrationError(() -> service.confirm("job-1", request("DELETE_OLD", true, false),
            "admin").block(), 422, "migration.job.ackRequired");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);

        service.confirm("job-1", request("DELETE_OLD", true, true), "admin").block();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CLEANING);
    }

    @Test
    void keepOldCompletesAndReleasesLock() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        var item = item();

        service.confirm("job-1", request("KEEP_OLD", true, true), "admin").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.COMPLETED);
        assertThat(job.getStatus().getOldAttachmentDisposition())
            .isEqualTo(OldAttachmentDisposition.KEEP_OLD);
        assertThat(job.getStatus().getConfirmedBy()).isEqualTo("admin");
        assertThat(job.getStatus().getConfirmedAt()).isNotNull();
        assertThat(job.getStatus().getFinishedAt()).isNotNull();
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.KEPT);
        verify(lockService).releaseBestEffort(eq("job-1"), eq(LockPurpose.MIGRATION));
        verify(cleaningRunner, never()).start(anyString());
    }

    @Test
    void deleteOldEntersCleaningAndStartsRunner() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        var item = item();

        service.confirm("job-1", request("DELETE_OLD", true, true), "admin").block();

        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.CLEANING);
        assertThat(job.getStatus().getOldAttachmentDisposition())
            .isEqualTo(OldAttachmentDisposition.DELETE_OLD);
        assertThat(job.getStatus().getConfirmedBy()).isEqualTo("admin");
        assertThat(job.getStatus().getFinishedAt()).isNull();
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.PENDING_CLEANUP);
        assertThat(item.getStatus().getOldAttachmentCleanupError()).isNull();
        verify(lockService, never()).releaseBestEffort(anyString(), any(LockPurpose.class));
        verify(cleaningRunner).start("job-1");
        verify(extensionOps, org.mockito.Mockito.times(1)).listItems("job-1");
    }
}
