package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.CleanupRetryRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Acceptance of {@code POST /jobs/{name}/cleanup-retry} (implementation §6.6
 * basic version): validates the request/terminal cleanup conditions,
 * atomically acquires the {@code CLEANUP_RETRY} temporary lock, returns the
 * current {@link JobDetail} immediately and runs the idempotent cleanup loop
 * in the background.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CleanupRetryService {

    static final String ACTION = "cleanup-retry";
    private static final List<String> TERMINAL_PHASES = List.of(
        JobPhase.COMPLETED.name(), JobPhase.ROLLED_BACK.name(),
        JobPhase.CANCELLED.name(), JobPhase.ABORTED.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final MigrationLockService lockService;
    private final AttachmentAccessor attachmentAccessor;
    private final JobQueryService jobQueryService;
    private final CleanupRetryRegistry cleanupRetryRegistry;
    private final CleanupRetryRunner cleanupRetryRunner;

    public Mono<JobDetail> retry(String jobName, CleanupRetryRequest request, String operator) {
        var req = request == null ? new CleanupRetryRequest() : request;
        boolean includeRetainedReferenced =
            Boolean.TRUE.equals(req.getIncludeRetainedReferenced());
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> validatePrerequisite(includeRetainedReferenced, req)
                .then(Mono.defer(() -> validateRetryable(jobName, job, includeRetainedReferenced))))
            .flatMap(job -> lockService.tryAcquire(jobName, LockPurpose.CLEANUP_RETRY, operator)
                .flatMap(acquire -> {
                    if (!acquire.acquired()) {
                        return anotherTaskRunning(acquire.lock());
                    }
                    if (includeRetainedReferenced) {
                        log.info("Administrator cleanup-retry with re-scan requested for job {} "
                                + "by {} (reason={})", jobName,
                            Texts.defaultIfBlank(operator, "system"),
                            Texts.trimToNull(req.getReason()));
                    }
                    cleanupRetryRegistry.register(jobName);
                    var by = Texts.defaultIfBlank(operator, "system");
                    return jobQueryService.detail(jobName, false)
                        .doOnNext(detail -> cleanupRetryRunner.start(jobName,
                            includeRetainedReferenced, by))
                        .onErrorResume(error -> Mono
                            .fromRunnable(() -> cleanupRetryRegistry.unregister(jobName))
                            .then(lockService.releaseBestEffort(jobName,
                                LockPurpose.CLEANUP_RETRY))
                            .then(Mono.error(error)));
                }));
    }

    private Mono<Void> validatePrerequisite(boolean includeRetainedReferenced,
        CleanupRetryRequest request) {
        if (!includeRetainedReferenced) {
            return Mono.empty();
        }
        if (!Boolean.TRUE.equals(request.getConfirm())) {
            return Mono.error(MigrationException.confirmRequired(ACTION));
        }
        if (Texts.isBlank(request.getReason())) {
            return Mono.error(MigrationException.reasonRequired(ACTION));
        }
        return Mono.empty();
    }

    private Mono<MigrationJob> validateRetryable(String jobName, MigrationJob job,
        boolean includeRetainedReferenced) {
        var phase = JobStatusCalculator.phaseOf(job);
        if (phase == null || !phase.isTerminal()) {
            return Mono.error(invalidState(phase));
        }
        return extensionOps.listItems(jobName).flatMap(items ->
            hasRetryableCleanup(job, items, includeRetainedReferenced).flatMap(retryable ->
                retryable ? Mono.just(job) : Mono.error(invalidState(phase))));
    }

    private Mono<Boolean> hasRetryableCleanup(MigrationJob job, List<MigrationItem> items,
        boolean includeRetainedReferenced) {
        var status = job.getStatus();
        var phase = JobStatusCalculator.phaseOf(job);
        var oldDisposition = status == null ? null : status.getOldAttachmentDisposition();
        if (JobStatusCalculator.hasPendingCleanup(phase, oldDisposition, items)) {
            return Mono.just(true);
        }
        if (includeRetainedReferenced && JobStatusCalculator.hasRetainedReferenced(items)) {
            return Mono.just(true);
        }
        if (phase != JobPhase.ABORTED) {
            return Mono.just(false);
        }
        var spec = job.getSpec();
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        var jobName = job.getMetadata() == null ? null : job.getMetadata().getName();
        var protectedNames = JobStatusCalculator.transferredNewAttachmentNames(items);
        return attachmentAccessor.listForJob(targetPolicy, jobName)
            .map(AttachmentAccessor::nameOf)
            .filter(Texts::isNotBlank)
            .filter(name -> !protectedNames.contains(name))
            .hasElements()
            .onErrorResume(error -> Mono.just(false));
    }

    private Mono<JobDetail> anotherTaskRunning(MigrationLock lock) {
        String activeJobName = null;
        String purpose = null;
        if (lock != null && lock.getSpec() != null) {
            activeJobName = lock.getSpec().getActiveJobName();
            purpose = lock.getSpec().getPurpose() == null
                ? null : lock.getSpec().getPurpose().name();
        }
        if (Texts.isBlank(activeJobName)) {
            return Mono.error(MigrationException.cleanupAnotherTaskRunning(null, purpose, null));
        }
        var holder = activeJobName;
        var holderPurpose = purpose;
        return client.fetch(MigrationJob.class, holder)
            .map(job -> job.getStatus() == null || job.getStatus().getPhase() == null
                ? null : job.getStatus().getPhase().name())
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(phase -> Mono.error(MigrationException.cleanupAnotherTaskRunning(
                holder, holderPurpose, phase.orElse(null))));
    }

    private static MigrationException invalidState(JobPhase phase) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), ACTION,
            TERMINAL_PHASES);
    }
}
