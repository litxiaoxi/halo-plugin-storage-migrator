package cn.litx.storagemigrator.confirm;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.model.ForceFinalizeTarget;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.ErrorCodes;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ForceFinalizeRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Administrator force-finalize of a failed cleanup item (implementation §6.6,
 * api.md §3.6): for an {@code OLD_ATTACHMENT} item in {@code CLEANUP_FAILED}
 * or a {@code NEW_ATTACHMENT} item in {@code FAILED} whose attachment record
 * still exists (including records stuck in {@code Terminating} or undeletable
 * because the policy/ConfigMap/handler is missing), removes any finalizers,
 * deletes the record, marks that side {@code FORCE_REMOVED} and records the
 * audit fields. Audits that storage objects may remain.
 */
@Slf4j
@Service
public class ForceFinalizeService {

    static final String ACTION = "force-finalize";
    public static final Duration DEFAULT_DELETE_WAIT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(200);
    static final List<String> TERMINAL_PHASES = Arrays.stream(JobPhase.values())
        .filter(JobPhase::isTerminal)
        .map(Enum::name)
        .toList();

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final Duration deleteWait;
    private final Duration pollInterval;

    @Autowired
    public ForceFinalizeService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        JobQueryService jobQueryService) {
        this(client, extensionOps, jobQueryService, DEFAULT_DELETE_WAIT, DEFAULT_POLL_INTERVAL);
    }

    ForceFinalizeService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        JobQueryService jobQueryService, Duration deleteWait, Duration pollInterval) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.jobQueryService = jobQueryService;
        this.deleteWait = deleteWait;
        this.pollInterval = pollInterval;
    }

    public Mono<JobDetail> forceFinalize(String jobName, String itemName, ForceFinalizeRequest request,
        String operator) {
        var req = request == null ? new ForceFinalizeRequest() : request;
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> loadItem(jobName, itemName)
                .flatMap(item -> {
                    var target = parseTarget(req.getTarget());
                    if (target == null) {
                        return Mono.error(MigrationException.requestInvalid("target",
                            "required_or_invalid"));
                    }
                    if (!Boolean.TRUE.equals(req.getConfirm())) {
                        return Mono.error(MigrationException.confirmRequired(ACTION));
                    }
                    var reason = Texts.trimToNull(req.getReason());
                    if (reason == null) {
                        return Mono.error(MigrationException.reasonRequired(ACTION));
                    }
                    var phase = JobStatusCalculator.phaseOf(job);
                    if (phase == null || !phase.isTerminal()) {
                        return Mono.error(invalidCleanupState(phase, itemName, target));
                    }
                    return forceRemoveSide(jobName, itemName, phase, item, target, reason,
                        Texts.defaultIfBlank(operator, "system"));
                }));
    }

    private Mono<JobDetail> forceRemoveSide(String jobName, String itemName, JobPhase phase,
        MigrationItem item, ForceFinalizeTarget target, String reason, String operator) {
        var status = item.getStatus();
        var spec = item.getSpec();
        if (status == null) {
            return Mono.error(invalidCleanupState(phase, itemName, target));
        }
        boolean failureState = target == ForceFinalizeTarget.OLD_ATTACHMENT
            ? status.getOldAttachmentCleanupState() == OldAttachmentCleanupState.CLEANUP_FAILED
            : status.getTargetCleanupState() == TargetCleanupState.FAILED;
        var attachmentName = target == ForceFinalizeTarget.OLD_ATTACHMENT
            ? (spec == null ? null : spec.getAttachmentName())
            : status.getNewAttachmentName();
        if (Texts.isBlank(attachmentName)) {
            return Mono.error(invalidCleanupState(phase, itemName, target));
        }
        return client.fetch(Attachment.class, attachmentName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.error(invalidCleanupState(phase, itemName, target));
                }
                var attachment = optional.get();
                boolean terminating = AttachmentAccessor.isTerminating(attachment);
                if (!failureState && !terminating) {
                    return Mono.error(invalidCleanupState(phase, itemName, target));
                }
                return removeRecord(attachment)
                    .then(waitForDisappearance(attachmentName,
                        System.nanoTime() + deleteWait.toNanos()))
                    .then(Mono.defer(() -> updateItem(itemName, target, reason, operator)))
                    .flatMap(updated -> {
                        log.warn(
                            "Administrator {} force-finalized cleanup item {} of job {} "
                                + "(target={}, reason={}); storage object may remain",
                            operator, itemName, jobName, target, reason);
                        return jobQueryService.refreshDerivedStatus(jobName)
                            .then(jobQueryService.detail(jobName, false));
                    });
            });
    }

    private Mono<MigrationItem> updateItem(String itemName, ForceFinalizeTarget target,
        String reason, String operator) {
        var now = Times.now();
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (target == ForceFinalizeTarget.OLD_ATTACHMENT) {
                    status.setOldAttachmentCleanupState(OldAttachmentCleanupState.FORCE_REMOVED);
                    status.setOldAttachmentCleanupError(null);
                } else {
                    status.setTargetCleanupState(TargetCleanupState.FORCE_REMOVED);
                    status.setTargetCleanupError(null);
                }
                status.setForceFinalizedBy(operator);
                status.setForceFinalizedAt(now);
                status.setForceFinalizeReason(reason);
                status.setForceFinalizeTarget(target);
            }, ModelValidator::requireItem);
    }

    /**
     * Removes all finalizers of the attachment record (if any) and issues the
     * delete. Retries optimistic conflicts by re-reading.
     */
    private Mono<Void> removeRecord(Attachment attachment) {
        var name = AttachmentAccessor.nameOf(attachment);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return Mono.defer(() -> client.fetch(Attachment.class, name)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                var current = optional.get();
                var metadata = current.getMetadata();
                if (metadata != null && metadata.getFinalizers() != null
                    && !metadata.getFinalizers().isEmpty()) {
                    metadata.setFinalizers(new LinkedHashSet<>());
                    return client.update(current)
                        .then(Mono.defer(() -> deleteRecordIfNeeded(name)));
                }
                return deleteRecordIfNeeded(name);
            })
            .retryWhen(Retry.max(2).filter(error ->
                ErrorClassification.isOptimisticConflict(error)
                    || ErrorClassification.isNotFound(error)))
            .onErrorResume(error -> {
                log.warn("Force-finalize record removal failed for attachment {}: {}", name,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private Mono<Void> deleteRecordIfNeeded(String name) {
        return client.fetch(Attachment.class, name)
            .flatMap(current -> {
                if (AttachmentAccessor.isTerminating(current)) {
                    return Mono.empty();
                }
                return client.delete(current).then();
            })
            .switchIfEmpty(Mono.empty());
    }

    private Mono<Void> waitForDisappearance(String name, long deadlineNanos) {
        return client.fetch(Attachment.class, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                if (System.nanoTime() >= deadlineNanos) {
                    log.warn("Force-finalize delete of attachment {} did not complete before "
                        + "timeout; record may still be terminating", name);
                    return Mono.empty();
                }
                return Mono.delay(pollInterval)
                    .then(waitForDisappearance(name, deadlineNanos));
            })
            .onErrorResume(error -> Mono.empty());
    }

    private Mono<MigrationItem> loadItem(String jobName, String itemName) {
        if (Texts.isBlank(itemName)) {
            return Mono.error(MigrationException.itemNotFound(jobName, itemName));
        }
        return client.fetch(MigrationItem.class, itemName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.error(MigrationException.itemNotFound(jobName, itemName));
                }
                var item = optional.get();
                if (item.getSpec() == null || !jobName.equals(item.getSpec().getJobName())) {
                    return Mono.error(MigrationException.itemNotFound(jobName, itemName));
                }
                return Mono.just(item);
            });
    }

    private static ForceFinalizeTarget parseTarget(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        for (var candidate : ForceFinalizeTarget.values()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        return null;
    }

    private static MigrationException invalidCleanupState(JobPhase phase, String itemName,
        ForceFinalizeTarget target) {
        return MigrationException.builder(HttpStatus.CONFLICT, ErrorCodes.JOB_INVALID_STATE)
            .message("当前状态不允许该操作")
            .detail("currentPhase", phase == null ? null : phase.name())
            .detail("action", ACTION)
            .detail("allowedPhases", TERMINAL_PHASES)
            .detail("itemName", itemName)
            .detail("target", target == null ? null : target.name())
            .build();
    }
}
