package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.confirm.CleaningRunner;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rewrite.RewriteCoordinator;
import cn.litx.storagemigrator.rewrite.RewriteRunner;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ForceAbortRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Administrator force-abort ({@code POST /jobs/{name}/force-abort},
 * implementation §6.7). Any non-terminal job can be forced to {@code ABORTED}
 * after confirmation and a non-empty reason:
 * <ol>
 *   <li>stops scheduling, signals in-flight uploads to abort and waits a
 *       bounded time (about 30s) for uploads and cancellation cleanup loops
 *       to settle;</li>
 *   <li>when the job was in {@code CLEANING}/{@code ROLLBACK_CLEANING}/
 *       {@code CANCEL_CLEANING}, normalizes unfinished cleanup states to
 *       {@code PENDING_CLEANUP}/{@code PENDING} (existing failure states are
 *       preserved) so {@code cleanup-retry} can cover them;</li>
 *   <li>persists {@code ABORTED} with operator/time/reason/from-phase audit
 *       fields and conditional-releases the migration lock.</li>
 * </ol>
 * Never modifies non-owned extension records and never deletes attachments;
 * residues are left to {@code cleanup-retry}.
 */
@Slf4j
@Service
public class JobForceAbortService {

    static final String ACTION = "force-abort";
    public static final Duration DEFAULT_SETTLE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(100);
    static final List<String> NON_TERMINAL_PHASES = Arrays.stream(JobPhase.values())
        .filter(phase -> !phase.isTerminal())
        .map(Enum::name)
        .toList();

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final MigrationLockService lockService;
    private final JobPauseCoordinator pauseCoordinator;
    private final CancellationRunner cancellationRunner;
    private final TransferRunner transferRunner;
    private final TransferProgressService progressService;
    private final RewriteCoordinator rewriteCoordinator;
    private final RewriteRunner rewriteRunner;
    private final RollbackRunner rollbackRunner;
    private final CleaningRunner cleaningRunner;
    private final Duration settleTimeout;
    private final Duration pollInterval;

    @Autowired
    public JobForceAbortService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        JobQueryService jobQueryService, MigrationLockService lockService,
        JobPauseCoordinator pauseCoordinator, CancellationRunner cancellationRunner,
        TransferRunner transferRunner, TransferProgressService progressService,
        RewriteCoordinator rewriteCoordinator, RewriteRunner rewriteRunner,
        RollbackRunner rollbackRunner, CleaningRunner cleaningRunner) {
        this(client, extensionOps, jobQueryService, lockService, pauseCoordinator,
            cancellationRunner, transferRunner, progressService, rewriteCoordinator,
            rewriteRunner, rollbackRunner, cleaningRunner, DEFAULT_SETTLE_TIMEOUT,
            DEFAULT_POLL_INTERVAL);
    }

    JobForceAbortService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        JobQueryService jobQueryService, MigrationLockService lockService,
        JobPauseCoordinator pauseCoordinator, CancellationRunner cancellationRunner,
        TransferRunner transferRunner, TransferProgressService progressService,
        RewriteCoordinator rewriteCoordinator, RewriteRunner rewriteRunner,
        RollbackRunner rollbackRunner, CleaningRunner cleaningRunner, Duration settleTimeout,
        Duration pollInterval) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.jobQueryService = jobQueryService;
        this.lockService = lockService;
        this.pauseCoordinator = pauseCoordinator;
        this.cancellationRunner = cancellationRunner;
        this.transferRunner = transferRunner;
        this.progressService = progressService;
        this.rewriteCoordinator = rewriteCoordinator;
        this.rewriteRunner = rewriteRunner;
        this.rollbackRunner = rollbackRunner;
        this.cleaningRunner = cleaningRunner;
        this.settleTimeout = settleTimeout;
        this.pollInterval = pollInterval;
    }

    public Mono<JobDetail> forceAbort(String jobName, ForceAbortRequest request,
        String operator) {
        var req = request == null ? new ForceAbortRequest() : request;
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != null && phase.isTerminal()) {
                    return Mono.error(invalidState(phase));
                }
                if (!Boolean.TRUE.equals(req.getConfirm())) {
                    return Mono.error(MigrationException.confirmRequired(ACTION));
                }
                var reason = Texts.trimToNull(req.getReason());
                if (reason == null) {
                    return Mono.error(MigrationException.reasonRequired(ACTION));
                }
                var by = Texts.defaultIfBlank(operator, "system");
                return doAbort(jobName, reason, by);
            });
    }

    private Mono<JobDetail> doAbort(String jobName, String reason, String operator) {
        pauseCoordinator.markStopRequested(jobName);
        rewriteCoordinator.requestStop(jobName);
        progressService.close(jobName);
        log.warn("Administrator {} force-aborting job {}: {}", operator, jobName, reason);
        return waitForSettlement(jobName)
            .then(Mono.defer(() -> client.fetch(MigrationJob.class, jobName)))
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(latest -> {
                var phase = JobStatusCalculator.phaseOf(latest);
                if (phase != null && phase.isTerminal()) {
                    return Mono.error(invalidState(phase));
                }
                return normalizeUnfinishedCleanup(phase, jobName)
                    .then(extensionOps.listItems(jobName))
                    .flatMap(items -> transitionToAborted(jobName, phase, reason, operator,
                        items));
            });
    }

    /**
     * Bounded wait for in-flight uploads to abort/settle and for a running
     * cancellation cleanup loop of the job to finish its current pass.
     */
    private Mono<Void> waitForSettlement(String jobName) {
        return waitForSettlement(jobName, System.nanoTime() + settleTimeout.toNanos());
    }

    private Mono<Void> waitForSettlement(String jobName, long deadlineNanos) {
        return Mono.defer(() -> {
            boolean uploadsSettled = pauseCoordinator.inFlightItemNames(jobName).isEmpty();
            boolean cancellationSettled = !cancellationRunner.isActive(jobName);
            boolean transferSettled = !transferRunner.isActive(jobName);
            boolean rewriteSettled = rewriteCoordinator.inFlightCount(jobName) == 0
                && !rewriteRunner.isActive(jobName);
            boolean rollbackSettled = !rollbackRunner.isActive(jobName);
            boolean cleaningSettled = cleaningRunner == null || !cleaningRunner.isActive(jobName);
            if ((uploadsSettled && cancellationSettled && transferSettled && rewriteSettled
                && rollbackSettled && cleaningSettled) || System.nanoTime() >= deadlineNanos) {
                return Mono.empty();
            }
            return Mono.delay(pollInterval)
                .then(Mono.defer(() -> waitForSettlement(jobName, deadlineNanos)));
        });
    }

    private Mono<Void> normalizeUnfinishedCleanup(JobPhase fromPhase, String jobName) {
        if (fromPhase != JobPhase.CLEANING && fromPhase != JobPhase.ROLLBACK_CLEANING
            && fromPhase != JobPhase.CANCEL_CLEANING) {
            return Mono.empty();
        }
        return extensionOps.listItems(jobName)
            .flatMap(items -> Flux.fromIterable(items)
                .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED)
                .concatMap(item -> normalizeItem(fromPhase, item)
                    .onErrorResume(error -> {
                        log.warn("Failed to normalize cleanup state of job {} item {}: {}",
                            jobName, itemName(item), ErrorClassification.safeReason(error));
                        return Mono.empty();
                    }))
                .then());
    }

    private Mono<Void> normalizeItem(JobPhase fromPhase, MigrationItem snapshot) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return extensionOps.update(MigrationItem.class, name, current -> {
                var status = current.ensureStatus();
                if (status.getUploadState() != UploadState.TRANSFERRED) {
                    return;
                }
                if (fromPhase == JobPhase.CLEANING) {
                    var state = status.getOldAttachmentCleanupState();
                    if (state == null || state == OldAttachmentCleanupState.KEPT
                        || state == OldAttachmentCleanupState.PENDING_CLEANUP) {
                        status.setOldAttachmentCleanupState(
                            OldAttachmentCleanupState.PENDING_CLEANUP);
                    }
                } else {
                    var state = status.getTargetCleanupState();
                    if (state == null || state == TargetCleanupState.NONE
                        || state == TargetCleanupState.PENDING) {
                        status.setTargetCleanupState(TargetCleanupState.PENDING);
                    }
                }
            }, ModelValidator::requireItem)
            .then();
    }

    private Mono<JobDetail> transitionToAborted(String jobName, JobPhase fromPhase,
        String reason, String operator, List<MigrationItem> items) {
        var applied = new AtomicBoolean(false);
        var now = Times.now();
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                applied.set(false);
                var status = current.ensureStatus();
                var phase = status.getPhase();
                if (phase == null || phase.isTerminal()) {
                    return;
                }
                status.setPhase(JobPhase.ABORTED);
                status.setAbortedBy(operator);
                status.setAbortedAt(now);
                status.setAbortReason(reason);
                status.setAbortedFromPhase(fromPhase != null ? fromPhase : phase);
                status.setFinishedAt(now);
                status.setPauseRequested(false);
                status.setPausedAt(null);
                status.setPausedBy(null);
                status.setLastProgressAt(now);
                JobStatusCalculator.applyCounts(status, items);
                applied.set(true);
            }, ModelValidator::requireJob)
            .flatMap(updated -> {
                if (!applied.get()) {
                    return client.fetch(MigrationJob.class, jobName)
                        .map(JobStatusCalculator::phaseOf)
                        .defaultIfEmpty(JobPhase.ABORTED)
                        .flatMap(latest -> Mono.error(invalidState(latest)));
                }
                return lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION)
                    .then(Mono.fromRunnable(() -> {
                        progressService.close(jobName);
                        if (pauseCoordinator.inFlightItemNames(jobName).isEmpty()) {
                            pauseCoordinator.remove(jobName);
                        }
                        rewriteCoordinator.reset(jobName);
                    }))
                    .then(jobQueryService.detail(jobName, false));
            });
    }

    private static MigrationException invalidState(JobPhase phase) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), ACTION,
            NON_TERMINAL_PHASES);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
