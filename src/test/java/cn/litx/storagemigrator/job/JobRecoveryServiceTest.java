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
import cn.litx.storagemigrator.confirm.CleaningRunner;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobRecoveryServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private MigrationLockService lockService;
    private PolicyRecheckService policyRecheckService;
    private OrphanRecoveryService orphanRecoveryService;
    private TransferRunner transferRunner;
    private CancellationRunner cancellationRunner;
    private JobPauseCoordinator pauseCoordinator;
    private TransferProgressService progressService;
    private RewriteRunner rewriteRunner;
    private RollbackRunner rollbackRunner;
    private CleaningRunner cleaningRunner;
    private JobRecoveryService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        lockService = mock(MigrationLockService.class);
        policyRecheckService = mock(PolicyRecheckService.class);
        orphanRecoveryService = mock(OrphanRecoveryService.class);
        transferRunner = mock(TransferRunner.class);
        cancellationRunner = mock(CancellationRunner.class);
        pauseCoordinator = new JobPauseCoordinator();
        progressService = new TransferProgressService();
        rewriteRunner = mock(RewriteRunner.class);
        rollbackRunner = mock(RollbackRunner.class);
        cleaningRunner = mock(CleaningRunner.class);
        service = new JobRecoveryService(client, extensionOps, lockService,
            policyRecheckService, orphanRecoveryService, transferRunner, cancellationRunner,
            pauseCoordinator, progressService, rewriteRunner, rollbackRunner, cleaningRunner);

        when(client.fetch(eq(MigrationJob.class), anyString()))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.update(eq(MigrationJob.class), anyString(), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(jobRef.get());
                return Mono.just(jobRef.get());
            });
        when(policyRecheckService.ensureRechecked(anyString()))
            .thenAnswer(invocation -> Mono.just(jobRef.get()));
        when(orphanRecoveryService.recoverOrphans(anyString())).thenReturn(Mono.empty());
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(migrationLock("job-1"))));
        when(cancellationRunner.isActive(anyString())).thenReturn(false);
        when(rewriteRunner.isActive(anyString())).thenReturn(false);
        when(rollbackRunner.isActive(anyString())).thenReturn(false);
        when(cleaningRunner.isActive(anyString())).thenReturn(false);
    }

    private static MigrationLock migrationLock(String jobName) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(LockPurpose.MIGRATION);
        spec.setCreatedAt(Instant.parse("2026-01-01T00:00:00Z"));
        spec.setCreatedBy("admin");
        return lock;
    }

    private MigrationJob job(JobPhase phase) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        job.ensureSpec();
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    @Test
    void rewritingJobRestartsRewriteRunner() {
        job(JobPhase.REWRITING);

        service.recoverJob("job-1").block();

        verify(rewriteRunner).start("job-1");
    }

    @Test
    void rewritingJobDoesNotStartRunnerWhenAlreadyActive() {
        job(JobPhase.REWRITING);
        when(rewriteRunner.isActive("job-1")).thenReturn(true);

        service.recoverJob("job-1").block();

        verify(rewriteRunner, never()).start(anyString());
    }

    @Test
    void skipsRecoveryWhenMigrationLockNotOwned() {
        job(JobPhase.RUNNING);
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(migrationLock("job-other"))));

        service.recoverJob("job-1").block();

        verify(policyRecheckService, never()).ensureRechecked(anyString());
        verify(orphanRecoveryService, never()).recoverOrphans(anyString());
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void runningJobRedoesRecheckRecoversOrphansAndResumesRunner() {
        job(JobPhase.RUNNING);

        service.recoverJob("job-1").block();

        verify(policyRecheckService).ensureRechecked("job-1");
        verify(orphanRecoveryService).recoverOrphans("job-1");
        verify(transferRunner).start("job-1");
    }

    @Test
    void runningJobWithActiveRunnerIsLeftAlone() {
        job(JobPhase.RUNNING);
        when(transferRunner.isActive("job-1")).thenReturn(true);

        service.recoverJob("job-1").block();

        verify(policyRecheckService, never()).ensureRechecked(anyString());
        verify(orphanRecoveryService, never()).recoverOrphans(anyString());
    }

    @Test
    void runningPauseFinalizingWithoutInFlightNormalizesToPaused() {
        var job = job(JobPhase.RUNNING);
        job.getStatus().setPauseRequested(true);

        service.recoverJob("job-1").block();

        var status = jobRef.get().getStatus();
        assertThat(status.getPhase()).isEqualTo(JobPhase.PAUSED);
        assertThat(status.getPauseRequested()).isFalse();
        assertThat(status.getPausedAt()).isNotNull();
        assertThat(status.getPausedBy()).isEqualTo("system");
        verify(transferRunner, never()).start(anyString());
        verify(orphanRecoveryService, never()).recoverOrphans(anyString());
    }

    @Test
    void runningPauseFinalizingWithInFlightWaitsForSettlement() {
        var job = job(JobPhase.RUNNING);
        job.getStatus().setPauseRequested(true);
        pauseCoordinator.tryStartItem("job-1", "item-1", 100L, progressService);

        service.recoverJob("job-1").block();

        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(jobRef.get().getStatus().getPauseRequested()).isTrue();
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void pausedJobClearsResidualPauseRequested() {
        var job = job(JobPhase.PAUSED);
        job.getStatus().setPauseRequested(true);

        service.recoverJob("job-1").block();

        assertThat(jobRef.get().getStatus().getPauseRequested()).isFalse();
        assertThat(jobRef.get().getStatus().getPausedAt()).isNotNull();
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void cancellingAndCancelCleaningResumeCancellationRunner() {
        job(JobPhase.CANCELLING);
        service.recoverJob("job-1").block();
        verify(cancellationRunner).start("job-1");

        var cleaning = job(JobPhase.CANCEL_CLEANING);
        when(cancellationRunner.isActive("job-1")).thenReturn(true);
        service.recoverJob("job-1").block();
        assertThat(cleaning.getStatus().getPhase()).isEqualTo(JobPhase.CANCEL_CLEANING);
        verify(cancellationRunner).start("job-1"); // still once
    }

    @Test
    void rollingBackAndRollbackCleaningResumeRollbackRunner() {
        job(JobPhase.ROLLING_BACK);
        service.recoverJob("job-1").block();
        verify(rollbackRunner).start("job-1");

        job(JobPhase.ROLLBACK_CLEANING);
        when(rollbackRunner.isActive("job-1")).thenReturn(true);
        service.recoverJob("job-1").block();
        verify(rollbackRunner).start("job-1"); // still once
    }

    @Test
    void cleaningPhaseResumesCleaningRunner() {
        job(JobPhase.CLEANING);

        service.recoverJob("job-1").block();

        verify(cleaningRunner).start("job-1");

        when(cleaningRunner.isActive("job-1")).thenReturn(true);
        service.recoverJob("job-1").block();
        verify(cleaningRunner).start("job-1"); // still once
    }

    @Test
    void waitingAndTerminalPhasesAreUntouched() {
        for (var phase : List.of(JobPhase.PARTIALLY_FAILED, JobPhase.AWAITING_CONFIRM,
            JobPhase.ROLLBACK_AWAITING_CONFLICT, JobPhase.ROLLBACK_AWAITING_CHOICE,
            JobPhase.COMPLETED, JobPhase.ABORTED, JobPhase.ROLLED_BACK)) {
            job(phase);
            service.recoverJob("job-1").block();
        }
        verify(policyRecheckService, never()).ensureRechecked(anyString());
        verify(orphanRecoveryService, never()).recoverOrphans(anyString());
        verify(transferRunner, never()).start(anyString());
        verify(cancellationRunner, never()).start(anyString());
        verify(rollbackRunner, never()).start(anyString());
    }

    @Test
    void recoverActiveRecoversTheJobNamedByTheMigrationLock() {
        job(JobPhase.RUNNING);

        service.recoverActive().block();

        verify(transferRunner).start("job-1");
        verify(lockService, org.mockito.Mockito.times(1)).findLock();
        verify(extensionOps, never()).listJobs();
    }

    @Test
    void recoverActiveDoesNothingWithoutALock() {
        job(JobPhase.RUNNING);
        when(lockService.findLock()).thenReturn(Mono.just(Optional.empty()));

        service.recoverActive().block();

        verify(transferRunner, never()).start(anyString());
        verify(cancellationRunner, never()).start(anyString());
        verify(rewriteRunner, never()).start(anyString());
        verify(rollbackRunner, never()).start(anyString());
        verify(cleaningRunner, never()).start(anyString());
        verify(extensionOps, never()).listJobs();
    }

    @Test
    void recoverActiveIgnoresCleanupRetryLocks() {
        job(JobPhase.RUNNING);
        var lock = migrationLock("job-1");
        lock.getSpec().setPurpose(LockPurpose.CLEANUP_RETRY);
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(lock)));

        service.recoverActive().block();

        verify(transferRunner, never()).start(anyString());
        verify(extensionOps, never()).listJobs();
    }

    @Test
    void recoverActiveSkipsTerminalJob() {
        job(JobPhase.COMPLETED);

        service.recoverActive().block();

        verify(transferRunner, never()).start(anyString());
        verify(cancellationRunner, never()).start(anyString());
        verify(extensionOps, never()).listJobs();
    }
}
