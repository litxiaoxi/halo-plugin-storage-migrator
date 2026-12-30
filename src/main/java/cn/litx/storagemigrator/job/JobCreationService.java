package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.PolicyRecheckState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.policy.PolicyCompatibilityService;
import cn.litx.storagemigrator.scan.MigrationSelectionService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Ids;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobCreateRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.JobOptions;
import cn.litx.storagemigrator.web.dto.PrecheckFailureItem;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Job creation: request validation, latest-policy compatibility recheck,
 * atomic global lock acquisition, job/item creation and background transfer
 * start. Any failure after acquiring the lock releases it and cleans up
 * partially created records.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobCreationService {

    /** Bounded parallelism for creating migration item records. */
    static final int CREATE_CONCURRENCY = 8;

    private final ReactiveExtensionClient client;
    private final MigrationSelectionService selectionService;
    private final PolicyCompatibilityService compatibilityService;
    private final MigrationLockService lockService;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final TransferRunner transferRunner;
    private final TransferProgressService progressService;

    public Mono<JobDetail> create(JobCreateRequest request, String operator) {
        return validateRequest(request)
            .then(Mono.defer(() -> selectionService.resolve(
                    request.getSourcePolicyName(),
                    request.getTargetPolicyName(),
                    request.getAttachmentNames())
                .flatMap(selection -> {
                    var failures = incompatibleItems(selection);
                    if (!failures.isEmpty()) {
                        return Mono.error(MigrationException.precheckIncompatible(failures));
                    }
                    return createWithLock(selection, operator);
                })));
    }

    private Mono<Void> validateRequest(JobCreateRequest request) {
        if (request == null) {
            return Mono.error(MigrationException.requestInvalid("body", "required"));
        }
        if (request.getOldAttachmentDisposition() != null) {
            return Mono.error(MigrationException.requestInvalid(
                "oldAttachmentDisposition", "not_allowed_at_creation"));
        }
        if (request.getNewAttachmentDisposition() != null) {
            return Mono.error(MigrationException.requestInvalid(
                "newAttachmentDisposition", "not_allowed_at_creation"));
        }
        var options = request.getOptions();
        if (options != null) {
            if (options.getOldAttachmentDisposition() != null) {
                return Mono.error(MigrationException.requestInvalid(
                    "options.oldAttachmentDisposition", "not_allowed_at_creation"));
            }
            if (options.getNewAttachmentDisposition() != null) {
                return Mono.error(MigrationException.requestInvalid(
                    "options.newAttachmentDisposition", "not_allowed_at_creation"));
            }
            if (options.getRewriteReferences() != null) {
                return Mono.error(MigrationException.requestInvalid(
                    "options.rewriteReferences", "not_allowed_at_creation"));
            }
        }
        return Mono.empty();
    }

    private List<PrecheckFailureItem> incompatibleItems(MigrationSelectionService.Selection selection) {
        var failures = new ArrayList<PrecheckFailureItem>();
        for (var attachment : selection.attachments()) {
            var reasons = compatibilityService.check(attachment, selection.targetPolicy());
            if (reasons.isEmpty()) {
                continue;
            }
            var name = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getName();
            for (var reason : reasons) {
                failures.add(new PrecheckFailureItem(name, reason.getCode(),
                    reason.getMessage()));
            }
        }
        return failures;
    }

    private Mono<JobDetail> createWithLock(MigrationSelectionService.Selection selection,
        String operator) {
        var jobName = Ids.named("job");
        return lockService.tryAcquire(jobName, LockPurpose.MIGRATION, operator)
            .flatMap(acquire -> {
                if (!acquire.acquired()) {
                    return activeTaskError(acquire.lock());
                }
                return createJobRecords(jobName, selection, operator)
                    .onErrorResume(error -> rollbackCreation(jobName, error));
            });
    }

    private Mono<JobDetail> activeTaskError(cn.litx.storagemigrator.extension.MigrationLock lock) {
        String activeJobName = null;
        String purpose = null;
        if (lock != null && lock.getSpec() != null) {
            activeJobName = lock.getSpec().getActiveJobName();
            purpose = lock.getSpec().getPurpose() == null
                ? null : lock.getSpec().getPurpose().name();
        }
        if (Texts.isBlank(activeJobName)) {
            return Mono.error(MigrationException.taskAlreadyActive(null, null, purpose));
        }
        var holderJobName = activeJobName;
        var holderPurpose = purpose;
        return client.fetch(MigrationJob.class, holderJobName)
            .map(job -> job.getStatus() == null || job.getStatus().getPhase() == null
                ? null : job.getStatus().getPhase().name())
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(phase -> Mono.error(MigrationException.taskAlreadyActive(
                holderJobName, phase.orElse(null), holderPurpose)));
    }

    private Mono<JobDetail> createJobRecords(String jobName,
        MigrationSelectionService.Selection selection, String operator) {
        var configMapName = selection.targetPolicy().configMapName();
        return fetchConfigMapVersion(configMapName)
            .flatMap(configMapVersion -> {
                var job = buildJob(jobName, selection, operator, configMapVersion);
                return client.create(job)
                    .flatMap(created -> createItems(jobName, selection)
                        .then(refreshDerivedStatusBestEffort(jobName))
                        .thenReturn(created));
            })
            .flatMap(created -> {
                transferRunner.start(jobName);
                return jobQueryService.detail(jobName, false);
            });
    }

    private Mono<Long> fetchConfigMapVersion(String configMapName) {
        if (Texts.isBlank(configMapName)) {
            return Mono.error(MigrationException.internal(Ids.traceId()));
        }
        return client.fetch(ConfigMap.class, configMapName)
            .switchIfEmpty(Mono.error(() -> MigrationException.internal(Ids.traceId())))
            .map(configMap -> configMap.getMetadata() == null
                    || configMap.getMetadata().getVersion() == null
                ? 0L : configMap.getMetadata().getVersion());
    }

    private MigrationJob buildJob(String jobName, MigrationSelectionService.Selection selection,
        String operator, long configMapVersion) {
        var now = Times.now();
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName(jobName);
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName(selection.sourcePolicyName());
        spec.setTargetPolicyName(selection.targetPolicyName());
        var names = new ArrayList<String>();
        for (var attachment : selection.attachments()) {
            names.add(attachment.getMetadata().getName());
        }
        spec.setAttachmentNames(names);
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(null);
        spec.setOptions(options);
        var constraints = selection.targetPolicy().config().constraints() == null
            ? new cn.litx.storagemigrator.model.PolicyConstraints()
            : selection.targetPolicy().config().constraints().copy();
        var snapshot = new TargetPolicySnapshot(
            Texts.trimToNull(selection.targetPolicy().configMapName()),
            configMapVersion,
            selection.targetPolicy().policyVersion() == null
                ? 0L : selection.targetPolicy().policyVersion(),
            constraints);
        spec.setTargetPolicySnapshot(snapshot);
        spec.setCreatedBy(operator);
        var status = job.ensureStatus();
        status.setPhase(JobPhase.RUNNING);
        status.setAttachmentCount(names.size());
        status.setTransferredCount(0);
        status.setFailedCount(0);
        status.setAbandonedCount(0);
        status.setTotalBytes(sumKnownSizes(selection.attachments()));
        status.setTransferredBytes(0L);
        status.setRewriteItemCount(0);
        status.setRewrittenCount(0);
        status.setFailedRewriteItemCount(0);
        status.setInFlightCount(0);
        status.setRollbackConflictCount(0);
        status.setExcludedRewriteCount(0);
        status.setOldAttachmentCleanupSummary(new LinkedHashMap<>());
        status.setTargetCleanupSummary(new LinkedHashMap<>());
        status.setPolicyRecheck(new PolicyRecheck(PolicyRecheckState.PENDING, null, null, null,
            List.of()));
        status.setPauseRequested(false);
        status.setStartedAt(now);
        status.setLastProgressAt(now);
        ModelValidator.requireJob(job);
        return job;
    }

    private static long sumKnownSizes(List<run.halo.app.core.extension.attachment.Attachment> attachments) {
        long total = 0L;
        for (var attachment : attachments) {
            if (attachment.getSpec() != null && attachment.getSpec().getSize() != null
                && attachment.getSpec().getSize() > 0) {
                total += attachment.getSpec().getSize();
            }
        }
        return total;
    }

    private Mono<Void> createItems(String jobName, MigrationSelectionService.Selection selection) {
        return Flux.fromIterable(selection.attachments())
            .index()
            .map(tuple -> buildItem(jobName, selection, tuple.getT2(),
                Math.toIntExact(tuple.getT1())))
            .collectList()
            .flatMap(items -> {
                var failed = new java.util.concurrent.atomic.AtomicBoolean(false);
                return Flux.fromIterable(items)
                    // Let every in-flight create settle before propagating the
                    // first error so rollbackCreation's list-then-delete sees
                    // every record that already reached the extension store, but
                    // stop scheduling new creates once a failure is observed.
                    .flatMap(item -> Mono.defer(() -> {
                            if (failed.get()) {
                                return Mono.just(Optional.<Throwable>empty());
                            }
                            return client.create(item)
                                .thenReturn(Optional.<Throwable>empty())
                                .onErrorResume(error -> {
                                    failed.set(true);
                                    return Mono.just(Optional.of(error));
                                });
                        }),
                        CREATE_CONCURRENCY)
                    .collectList()
                    .flatMap(results -> {
                        var firstError = results.stream().flatMap(Optional::stream).findFirst();
                        if (firstError.isPresent()) {
                            return Mono.error(firstError.get());
                        }
                        return Mono.fromRunnable(() -> progressService.open(jobName, items));
                    });
            });
    }

    /**
     * Persists the initial derived counters/summaries so the creation response
     * and subsequent lightweight detail polls report the same values as the
     * item-based paths. Best effort: on failure lightweight detail falls back
     * to deriving from items.
     */
    private Mono<Void> refreshDerivedStatusBestEffort(String jobName) {
        return jobQueryService.refreshDerivedStatus(jobName)
            .onErrorResume(error -> {
                log.warn("Failed to persist derived counters of job {}: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private MigrationItem buildItem(String jobName, MigrationSelectionService.Selection selection,
        run.halo.app.core.extension.attachment.Attachment attachment, int index) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        // The zero-padded suffix keeps selection order when items are paged by name.
        metadata.setName(jobName + "-i" + String.format("%06d", index + 1));
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName(jobName);
        spec.setAttachmentName(attachment.getMetadata().getName());
        spec.setSourcePolicyName(selection.sourcePolicyName());
        spec.setSourceSnapshot(AttachmentAccessor.toSourceSnapshot(attachment));
        spec.setTargetPolicyName(selection.targetPolicyName());
        var status = item.ensureStatus();
        status.setUploadState(UploadState.PENDING);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        status.setBytesTransferred(0L);
        var size = attachment.getSpec() == null ? null : attachment.getSpec().getSize();
        if (size != null && size > 0) {
            status.setTotalBytes(size);
        }
        ModelValidator.requireItem(item);
        return item;
    }

    private Mono<JobDetail> rollbackCreation(String jobName, Throwable error) {
        log.warn("Job {} creation failed, releasing lock and cleaning up: {}", jobName,
            ErrorClassification.safeReason(error));
        return extensionOps.listItems(jobName)
            .flatMap(items -> Flux.fromIterable(items)
                .concatMap(item -> extensionOps.deleteIfExists(MigrationItem.class,
                    item.getMetadata().getName()))
                .then())
            .then(extensionOps.deleteIfExists(MigrationJob.class, jobName))
            .then(lockService.releaseBestEffort(jobName, LockPurpose.MIGRATION))
            .then(Mono.error(error));
    }
}
