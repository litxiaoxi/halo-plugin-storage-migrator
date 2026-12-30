package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.PageParams;
import cn.litx.storagemigrator.web.dto.ActiveJobResponse;
import cn.litx.storagemigrator.web.dto.ItemDetail;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.JobOptions;
import cn.litx.storagemigrator.web.dto.JobSummary;
import cn.litx.storagemigrator.web.dto.LockInfo;
import cn.litx.storagemigrator.web.dto.RewriteConflictFieldView;
import cn.litx.storagemigrator.web.dto.RewriteConflictView;
import cn.litx.storagemigrator.web.dto.RewriteFieldView;
import cn.litx.storagemigrator.web.dto.RewriteItemDetail;
import cn.litx.storagemigrator.web.dto.SameLineageLiveAttachmentView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Read-only job queries: list summaries, full detail assembly and the
 * active-job view. {@code activeLock} and {@code sameLineageLiveAttachments}
 * are computed at read time and never persisted.
 */
@Service
@RequiredArgsConstructor
public class JobQueryService {

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentUrlService urlService;
    private final AttachmentLineageService lineageService;
    private final MigrationLockService lockService;
    private final AttachmentAccessor attachmentAccessor;
    private final TransferProgressService progressService;

    public Mono<ListResult<JobSummary>> list(PageParams pageParams) {
        return extensionOps.listJobs()
            .flatMap(jobs -> {
                var sorted = new ArrayList<>(jobs);
                sorted.sort(Comparator
                    .comparing(JobQueryService::creationTimestamp,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(JobQueryService::jobName,
                        Comparator.nullsLast(Comparator.naturalOrder())));
                var page = pageParams.slice(sorted);
                return Flux.fromIterable(page.getItems())
                    .concatMap(this::summaryOf)
                    .collectList()
                    .map(summaries -> new ListResult<>(page.getPage(), page.getSize(),
                        page.getTotal(), summaries));
            });
    }

    public Mono<JobDetail> detail(String name) {
        return detail(name, true);
    }

    /**
     * Assembles job detail. When {@code includeLists} is {@code false} the
     * detail is built from the job's persisted status only (no item/rewrite item
     * listing, no full-site attachment listing); embedded arrays stay empty and
     * same-lineage live attachments are served by
     * {@link #sameLineageAttachments(String)}. Clients read items through the
     * paginated sub-resource endpoints instead.
     */
    public Mono<JobDetail> detail(String name, boolean includeLists) {
        return requireJob(name).flatMap(job -> includeLists
            ? fullDetail(job)
            : lightweightDetail(job));
    }

    private Mono<JobDetail> fullDetail(MigrationJob job) {
        return detailFromItems(job, true);
    }

    /**
     * Builds the detail from the item and rewrite item lists. When
     * {@code includeLists} is {@code false} the embedded arrays stay empty and
     * no full-site same-lineage scan runs, so callers still get a lightweight
     * payload while derived counters are computed from the latest items.
     */
    private Mono<JobDetail> detailFromItems(MigrationJob job, boolean includeLists) {
        var name = jobName(job);
        return extensionOps.listItems(name)
            .flatMap(items -> extensionOps.listRewriteItems(name)
                .flatMap(rewriteItems -> lockService.findLock()
                    .flatMap(lock -> {
                        var sameLineage = includeLists
                            ? sameLineageLiveAttachments(items)
                            : Mono.just(List.<SameLineageLiveAttachmentView>of());
                        return sameLineage.flatMap(lineage -> abortedAnnotatedResidue(job, items)
                            .map(residue -> buildDetail(job, items, rewriteItems,
                                lock.orElse(null), lineage, residue, includeLists)));
                    })));
    }

    private Mono<JobDetail> lightweightDetail(MigrationJob job) {
        var status = job.getStatus();
        // Legacy statuses lack persisted derived counters, and ABORTED jobs need
        // the item list to detect annotated target residues; both fall back to
        // an item-derived detail that still honors includeLists=false.
        if (!hasPersistedDerived(status) || JobStatusCalculator.phaseOf(job) == JobPhase.ABORTED) {
            return detailFromItems(job, false);
        }
        return lockService.findLock()
            .map(lock -> buildLightweightDetail(job, lock.orElse(null)));
    }

    private static boolean hasPersistedDerived(MigrationJob.Status status) {
        return status != null
            && Integer.valueOf(JobStatusCalculator.DERIVED_SCHEMA_VERSION)
                .equals(status.getDerivedSchemaVersion())
            && status.getInFlightCount() != null
            && status.getRollbackConflictCount() != null
            && status.getExcludedRewriteCount() != null
            && status.getOldAttachmentCleanupSummary() != null
            && status.getTargetCleanupSummary() != null;
    }

    /** Same-lineage live attachments of a job, computed on demand. */
    public Mono<List<SameLineageLiveAttachmentView>> sameLineageAttachments(String jobName) {
        return requireJob(jobName).flatMap(job -> extensionOps.listItems(jobName)
            .flatMap(this::sameLineageLiveAttachments));
    }

    /**
     * Recomputes and persists the derived item/rewrite counters on the job
     * status so status-only detail reads stay accurate after low-frequency
     * mutations (e.g. force-finalize or terminal cleanup retry).
     */
    public Mono<Void> refreshDerivedStatus(String jobName) {
        return Mono.zip(extensionOps.listItems(jobName), extensionOps.listRewriteItems(jobName))
            .flatMap(tuple -> extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                JobStatusCalculator.applyCounts(status, tuple.getT1());
                JobStatusCalculator.applyRewriteCounts(status, tuple.getT2());
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob))
            .then();
    }

    /** Paginated attachment items of a job, ordered by selection order. */
    public Mono<ListResult<ItemDetail>> listItems(String jobName, String state,
        PageParams pageParams) {
        var filter = parseUploadState(state);
        var stateName = filter == null ? null : filter.name();
        return requireJob(jobName).flatMap(job -> {
            if (!pageParams.isPaged()) {
                return extensionOps.listItems(jobName)
                    .map(items -> itemPage(job, items, filter, pageParams, true));
            }
            return extensionOps.firstItemName(jobName)
                .flatMap(first -> {
                    if (first.isPresent() && !isCanonicalItemName(jobName, first.get())) {
                        // Legacy items use random names, so the database name order
                        // does not match the job's selection order.
                        return extensionOps.listItems(jobName)
                            .map(items -> itemPage(job, items, filter, pageParams, true));
                    }
                    return extensionOps.pageItems(jobName, stateName,
                            pageParams.page() - 1, pageParams.size())
                        .map(page -> new ListResult<>(pageParams.page(), pageParams.size(),
                            page.getTotal(), page.getItems().stream()
                                .map(JobQueryService::toItemDetail).toList()));
                });
        });
    }

    private ListResult<ItemDetail> itemPage(MigrationJob job, List<MigrationItem> items,
        UploadState filter, PageParams pageParams, boolean sortBySelection) {
        var source = sortBySelection ? sortItems(job, items) : items;
        var filtered = filter == null ? source : source.stream()
            .filter(item -> uploadStateOf(item) == filter)
            .toList();
        var page = pageParams.slice(filtered);
        return new ListResult<>(page.getPage(), page.getSize(), page.getTotal(),
            page.getItems().stream().map(JobQueryService::toItemDetail).toList());
    }

    /** Paginated rewrite items of a job, ordered by extension name. */
    public Mono<ListResult<RewriteItemDetail>> listRewriteItems(String jobName, String state,
        PageParams pageParams) {
        var filter = parseRewriteState(state);
        var stateName = filter == null ? null : filter.name();
        if (!pageParams.isPaged()) {
            return requireJob(jobName).flatMap(job -> extensionOps.listRewriteItems(jobName)
                .map(items -> {
                    var filtered = filter == null ? items : items.stream()
                        .filter(item -> rewriteStateOf(item) == filter)
                        .toList();
                    var page = pageParams.slice(filtered);
                    return new ListResult<>(page.getPage(), page.getSize(), page.getTotal(),
                        page.getItems().stream()
                            .map(JobQueryService::toRewriteItemDetail).toList());
                }));
        }
        return requireJob(jobName).flatMap(job -> extensionOps.pageRewriteItems(jobName,
                stateName, pageParams.page() - 1, pageParams.size()))
            .map(page -> new ListResult<>(pageParams.page(), pageParams.size(),
                page.getTotal(), page.getItems().stream()
                    .map(JobQueryService::toRewriteItemDetail).toList()));
    }

    private Mono<MigrationJob> requireJob(String name) {
        return client.fetch(MigrationJob.class, name)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(name)));
    }

    public Mono<ActiveJobResponse> activeJob() {
        return lockService.findLock().flatMap(optional -> {
            if (optional.isEmpty()) {
                return Mono.just(ActiveJobResponse.inactive());
            }
            var lock = optional.get();
            var info = LockInfo.from(lock);
            var activeJobName = lock.getSpec() == null ? null : lock.getSpec().getActiveJobName();
            if (Texts.isBlank(activeJobName)) {
                return Mono.just(new ActiveJobResponse(true, info, null));
            }
            return client.fetch(MigrationJob.class, activeJobName)
                .flatMap(job -> summaryOf(job)
                    .map(summary -> new ActiveJobResponse(true, info, summary)))
                .defaultIfEmpty(new ActiveJobResponse(true, info, null));
        });
    }

    // ------------------------------------------------------------------ summary/detail

    /**
     * Summary of one job. Jobs with persisted derived counters are served from
     * status only; legacy statuses and ABORTED jobs (annotated target residue)
     * fall back to the item lists.
     */
    private Mono<JobSummary> summaryOf(MigrationJob job) {
        if (hasPersistedDerived(job.getStatus())
            && JobStatusCalculator.phaseOf(job) != JobPhase.ABORTED) {
            return Mono.just(summaryFromStatus(job));
        }
        return extensionOps.listItems(jobName(job))
            .flatMap(items -> abortedAnnotatedResidue(job, items)
                .map(residue -> toSummary(job, items, residue)));
    }

    /** Summary from persisted counters only; never reads job items. */
    private static JobSummary summaryFromStatus(MigrationJob job) {
        var summary = new JobSummary();
        var status = job.getStatus() == null ? new MigrationJob.Status() : job.getStatus();
        var spec = job.getSpec();
        summary.setName(jobName(job));
        summary.setPhase(status.getPhase());
        summary.setSourcePolicyName(spec == null ? null : spec.getSourcePolicyName());
        summary.setTargetPolicyName(spec == null ? null : spec.getTargetPolicyName());
        summary.setRewriteReferences(JobStatusCalculator.rewriteDecision(job));
        summary.setPauseRequested(Boolean.TRUE.equals(status.getPauseRequested()));
        summary.setRewriteItemCount(intValue(status.getRewriteItemCount()));
        summary.setRewrittenCount(intValue(status.getRewrittenCount()));
        summary.setFailedRewriteItemCount(intValue(status.getFailedRewriteItemCount()));
        summary.setOldAttachmentDisposition(status.getOldAttachmentDisposition());
        summary.setNewAttachmentDisposition(status.getNewAttachmentDisposition());
        summary.setCreatedBy(spec == null ? null : spec.getCreatedBy());
        summary.setCreationTimestamp(job.getMetadata() == null
            ? null : Times.format(job.getMetadata().getCreationTimestamp()));
        summary.setStartedAt(Times.format(status.getStartedAt()));
        summary.setFinishedAt(Times.format(status.getFinishedAt()));
        summary.setLastProgressAt(Times.format(status.getLastProgressAt()));
        summary.setAttachmentCount(intValue(status.getAttachmentCount()));
        summary.setTransferredCount(intValue(status.getTransferredCount()));
        summary.setFailedCount(intValue(status.getFailedCount()));
        summary.setAbandonedCount(intValue(status.getAbandonedCount()));
        summary.setTotalBytes(longValue(status.getTotalBytes()));
        summary.setTransferredBytes(longValue(status.getTransferredBytes()));
        summary.setHasPendingCleanup(JobStatusCalculator.hasPendingCleanup(
            summary.getPhase(), summary.getOldAttachmentDisposition(),
            status.getOldAttachmentCleanupSummary(), status.getTargetCleanupSummary()));
        summary.setHasRetainedReferenced(JobStatusCalculator.hasRetainedReferenced(
            status.getOldAttachmentCleanupSummary(), status.getTargetCleanupSummary()));
        return summary;
    }

    private JobSummary toSummary(MigrationJob job, List<MigrationItem> items,
        boolean abortedAnnotatedResidue) {
        var summary = new JobSummary();
        fillSummary(summary, job, items, abortedAnnotatedResidue);
        return summary;
    }

    private MigrationJob.Status fillSummary(JobSummary summary, MigrationJob job,
        List<MigrationItem> items, boolean abortedAnnotatedResidue) {
        fillStatusSummary(summary, job);
        var derived = new MigrationJob.Status();
        JobStatusCalculator.applyCounts(derived, items);
        summary.setAttachmentCount(derived.getAttachmentCount());
        summary.setTransferredCount(derived.getTransferredCount());
        summary.setFailedCount(derived.getFailedCount());
        summary.setAbandonedCount(derived.getAbandonedCount());
        summary.setTotalBytes(derived.getTotalBytes() == null
            ? 0L : derived.getTotalBytes());
        summary.setTransferredBytes(derived.getTransferredBytes() == null
            ? 0L : derived.getTransferredBytes());
        summary.setHasPendingCleanup(JobStatusCalculator.hasPendingCleanup(
            summary.getPhase(), summary.getOldAttachmentDisposition(), items,
            abortedAnnotatedResidue));
        summary.setHasRetainedReferenced(JobStatusCalculator.hasRetainedReferenced(items));
        return derived;
    }

    /** Shared job/status fields, independent of the item and rewrite item lists. */
    private void fillStatusSummary(JobSummary summary, MigrationJob job) {
        var spec = job.getSpec();
        var rawStatus = job.getStatus();
        var status = rawStatus == null ? new MigrationJob.Status() : rawStatus;
        summary.setName(jobName(job));
        summary.setPhase(status.getPhase());
        summary.setSourcePolicyName(spec == null ? null : spec.getSourcePolicyName());
        summary.setTargetPolicyName(spec == null ? null : spec.getTargetPolicyName());
        summary.setRewriteReferences(JobStatusCalculator.rewriteDecision(job));
        summary.setPauseRequested(Boolean.TRUE.equals(status.getPauseRequested()));
        summary.setRewriteItemCount(intValue(status.getRewriteItemCount()));
        summary.setRewrittenCount(intValue(status.getRewrittenCount()));
        summary.setFailedRewriteItemCount(intValue(status.getFailedRewriteItemCount()));
        summary.setOldAttachmentDisposition(status.getOldAttachmentDisposition());
        summary.setNewAttachmentDisposition(status.getNewAttachmentDisposition());
        summary.setCreatedBy(spec == null ? null : spec.getCreatedBy());
        summary.setCreationTimestamp(job.getMetadata() == null
            ? null : Times.format(job.getMetadata().getCreationTimestamp()));
        summary.setStartedAt(Times.format(status.getStartedAt()));
        summary.setFinishedAt(Times.format(status.getFinishedAt()));
        summary.setLastProgressAt(Times.format(status.getLastProgressAt()));
    }

    private JobDetail buildDetail(MigrationJob job, List<MigrationItem> items,
        List<RewriteItem> rewriteItems, MigrationLock lock,
        List<SameLineageLiveAttachmentView> sameLineage,
        boolean abortedAnnotatedResidue, boolean includeLists) {
        var detail = new JobDetail();
        var derived = fillSummary(detail, job, items, abortedAnnotatedResidue);
        JobStatusCalculator.applyRewriteCounts(derived, rewriteItems);
        detail.setRewriteItemCount(derived.getRewriteItemCount());
        detail.setRewrittenCount(derived.getRewrittenCount());
        detail.setFailedRewriteItemCount(derived.getFailedRewriteItemCount());
        detail.setRollbackConflictCount(derived.getRollbackConflictCount());
        detail.setExcludedRewriteCount(derived.getExcludedRewriteCount());
        detail.setInFlightCount(derived.getInFlightCount());
        detail.setOldAttachmentCleanupSummary(derived.getOldAttachmentCleanupSummary());
        detail.setTargetCleanupSummary(derived.getTargetCleanupSummary());
        fillAuditFields(detail, job, lock);
        detail.setSameLineageLiveAttachments(sameLineage == null
            ? new ArrayList<>() : sameLineage);
        if (includeLists) {
            detail.setItems(orderItems(job, items));
            detail.setRewriteItems(rewriteItems.stream()
                .map(JobQueryService::toRewriteItemDetail)
                .toList());
        } else {
            detail.setItems(List.of());
            detail.setRewriteItems(List.of());
        }
        return detail;
    }

    private JobDetail buildLightweightDetail(MigrationJob job, MigrationLock lock) {
        var detail = new JobDetail();
        fillStatusSummary(detail, job);
        var status = job.getStatus() == null ? new MigrationJob.Status() : job.getStatus();
        var phase = status.getPhase();
        var oldSummary = status.getOldAttachmentCleanupSummary();
        var targetSummary = status.getTargetCleanupSummary();
        int attachmentCount = intValue(status.getAttachmentCount());
        int transferredCount = intValue(status.getTransferredCount());
        int failedCount = intValue(status.getFailedCount());
        int abandonedCount = intValue(status.getAbandonedCount());
        int inFlightCount = intValue(status.getInFlightCount());
        long totalBytes = longValue(status.getTotalBytes());
        long transferredBytes = longValue(status.getTransferredBytes());
        var tracker = phase == JobPhase.RUNNING || phase == JobPhase.PAUSED
            ? progressService.find(jobName(job)).orElse(null) : null;
        if (tracker != null) {
            var snapshot = tracker.snapshot(phase,
                Boolean.TRUE.equals(status.getPauseRequested()), Times.now());
            var counts = snapshot.getItems();
            var bytes = snapshot.getBytes();
            if (counts != null) {
                transferredCount = counts.getSucceeded();
                failedCount = counts.getFailed();
                abandonedCount = counts.getAbandoned();
                inFlightCount = counts.getInProgress();
            }
            if (bytes != null) {
                if (bytes.getTotalBytes() != null && bytes.getTotalBytes() > 0) {
                    totalBytes = bytes.getTotalBytes();
                }
                transferredBytes = bytes.getTransferredBytes();
            }
        }
        detail.setAttachmentCount(attachmentCount);
        detail.setTransferredCount(transferredCount);
        detail.setFailedCount(failedCount);
        detail.setAbandonedCount(abandonedCount);
        detail.setTotalBytes(totalBytes);
        detail.setTransferredBytes(transferredBytes);
        detail.setRollbackConflictCount(intValue(status.getRollbackConflictCount()));
        detail.setExcludedRewriteCount(intValue(status.getExcludedRewriteCount()));
        detail.setInFlightCount(inFlightCount);
        detail.setOldAttachmentCleanupSummary(oldSummary == null
            ? new LinkedHashMap<>() : new LinkedHashMap<>(oldSummary));
        detail.setTargetCleanupSummary(targetSummary == null
            ? new LinkedHashMap<>() : new LinkedHashMap<>(targetSummary));
        detail.setHasPendingCleanup(JobStatusCalculator.hasPendingCleanup(phase,
            status.getOldAttachmentDisposition(), oldSummary, targetSummary));
        detail.setHasRetainedReferenced(JobStatusCalculator.hasRetainedReferenced(
            oldSummary, targetSummary));
        detail.setItems(List.of());
        detail.setRewriteItems(List.of());
        detail.setSameLineageLiveAttachments(new ArrayList<>());
        fillAuditFields(detail, job, lock);
        return detail;
    }

    private void fillAuditFields(JobDetail detail, MigrationJob job, MigrationLock lock) {
        var spec = job.getSpec();
        var status = job.getStatus() == null ? new MigrationJob.Status() : job.getStatus();
        detail.setOptions(new JobOptions(detail.getRewriteReferences()));
        detail.setRewriteDecidedBy(status.getRewriteDecidedBy());
        detail.setRewriteDecidedAt(Times.format(status.getRewriteDecidedAt()));
        detail.setPolicyRecheck(status.getPolicyRecheck());
        detail.setTargetPolicySnapshot(spec == null ? null : spec.getTargetPolicySnapshot());
        detail.setPausedAt(Times.format(status.getPausedAt()));
        detail.setPausedBy(status.getPausedBy());
        detail.setConfirmedBy(status.getConfirmedBy());
        detail.setConfirmedAt(Times.format(status.getConfirmedAt()));
        detail.setRollbackStartedBy(status.getRollbackStartedBy());
        detail.setRollbackStartedAt(Times.format(status.getRollbackStartedAt()));
        detail.setRollbackDispositionBy(status.getRollbackDispositionBy());
        detail.setRollbackDispositionAt(Times.format(status.getRollbackDispositionAt()));
        detail.setRollbackWarnings(status.getRollbackWarnings() == null
            ? new ArrayList<>() : new ArrayList<>(status.getRollbackWarnings()));
        detail.setAbortedBy(status.getAbortedBy());
        detail.setAbortedAt(Times.format(status.getAbortedAt()));
        detail.setAbortReason(status.getAbortReason());
        detail.setAbortedFromPhase(status.getAbortedFromPhase());
        detail.setCancelledBy(status.getCancelledBy());
        detail.setCancelledAt(Times.format(status.getCancelledAt()));
        detail.setCancelledFromPhase(status.getCancelledFromPhase());
        detail.setError(status.getError());
        detail.setLastHealthCheck(status.getLastHealthCheck());
        if (lock != null && lock.getSpec() != null
            && jobName(job).equals(lock.getSpec().getActiveJobName())) {
            detail.setActiveLock(LockInfo.from(lock));
        }
    }

    private static int intValue(Integer value) {
        return value == null ? 0 : value;
    }

    private static long longValue(Long value) {
        return value == null ? 0L : value;
    }

    private List<ItemDetail> orderItems(MigrationJob job, List<MigrationItem> items) {
        return sortItems(job, items).stream().map(JobQueryService::toItemDetail).toList();
    }

    private List<MigrationItem> sortItems(MigrationJob job, List<MigrationItem> items) {
        var order = new LinkedHashMap<String, Integer>();
        if (job.getSpec() != null && job.getSpec().getAttachmentNames() != null) {
            int index = 0;
            for (var attachmentName : job.getSpec().getAttachmentNames()) {
                order.putIfAbsent(attachmentName, index++);
            }
        }
        var sorted = new ArrayList<>(items);
        sorted.sort(Comparator
            .comparing((MigrationItem item) -> {
                var attachmentName = item.getSpec() == null
                    ? null : item.getSpec().getAttachmentName();
                return order.getOrDefault(attachmentName, Integer.MAX_VALUE);
            })
            .thenComparing(item -> item.getMetadata() == null
                ? "" : item.getMetadata().getName()));
        return sorted;
    }

    /**
     * Names of items created since pagination was introduced encode selection
     * order ({@code <jobName>-i000001}); legacy items were named {@code item-*}
     * and sort differently under the database name order.
     */
    private static boolean isCanonicalItemName(String jobName, String itemName) {
        if (Texts.isBlank(jobName) || Texts.isBlank(itemName)) {
            return false;
        }
        var prefix = jobName + "-i";
        if (!itemName.startsWith(prefix)) {
            return false;
        }
        var suffix = itemName.substring(prefix.length());
        if (suffix.length() < 6) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static UploadState uploadStateOf(MigrationItem item) {
        return item.getStatus() == null || item.getStatus().getUploadState() == null
            ? UploadState.PENDING : item.getStatus().getUploadState();
    }

    private static RewriteItemState rewriteStateOf(RewriteItem item) {
        return item.getStatus() == null ? null : item.getStatus().getState();
    }

    private static UploadState parseUploadState(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            return UploadState.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw MigrationException.requestInvalid("state",
                "must be one of " + List.of(UploadState.values()));
        }
    }

    private static RewriteItemState parseRewriteState(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            return RewriteItemState.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw MigrationException.requestInvalid("state",
                "must be one of " + List.of(RewriteItemState.values()));
        }
    }

    static ItemDetail toItemDetail(MigrationItem item) {
        var detail = new ItemDetail();
        detail.setName(item.getMetadata() == null ? null : item.getMetadata().getName());
        var spec = item.getSpec();
        if (spec != null) {
            detail.setAttachmentName(spec.getAttachmentName());
            detail.setSourcePolicyName(spec.getSourcePolicyName());
            detail.setTargetPolicyName(spec.getTargetPolicyName());
            detail.setSourceSnapshot(spec.getSourceSnapshot());
        }
        var status = item.getStatus();
        if (status == null) {
            detail.setUploadState(UploadState.PENDING);
            detail.setTargetCleanupState(TargetCleanupState.NONE);
            detail.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
            return detail;
        }
        detail.setUploadState(status.getUploadState() == null
            ? UploadState.PENDING : status.getUploadState());
        detail.setBytesTransferred(status.getBytesTransferred());
        detail.setTotalBytes(status.getTotalBytes());
        detail.setNewAttachmentName(status.getNewAttachmentName());
        detail.setNewPermalink(status.getNewPermalink());
        detail.setNewThumbnails(status.getNewThumbnails() == null
            ? null : new LinkedHashMap<>(status.getNewThumbnails()));
        detail.setVerifyStatus(status.getVerifyStatus());
        detail.setVerifyError(status.getVerifyError());
        detail.setSourceCheck(status.getSourceCheck());
        detail.setTargetCleanupState(status.getTargetCleanupState() == null
            ? TargetCleanupState.NONE : status.getTargetCleanupState());
        detail.setTargetCleanupError(status.getTargetCleanupError());
        detail.setOldAttachmentCleanupState(status.getOldAttachmentCleanupState() == null
            ? OldAttachmentCleanupState.KEPT : status.getOldAttachmentCleanupState());
        detail.setOldAttachmentCleanupError(status.getOldAttachmentCleanupError());
        detail.setAbandonedBy(status.getAbandonedBy());
        detail.setAbandonedAt(Times.format(status.getAbandonedAt()));
        detail.setForceFinalizedBy(status.getForceFinalizedBy());
        detail.setForceFinalizedAt(Times.format(status.getForceFinalizedAt()));
        detail.setForceFinalizeReason(status.getForceFinalizeReason());
        detail.setForceFinalizeTarget(status.getForceFinalizeTarget());
        detail.setError(status.getError());
        return detail;
    }

    public static RewriteItemDetail toRewriteItemDetail(RewriteItem item) {
        var detail = new RewriteItemDetail();
        detail.setName(item.getMetadata() == null ? null : item.getMetadata().getName());
        var spec = item.getSpec();
        if (spec != null) {
            detail.setRecord(new RecordRef(
                spec.getGroup() == null ? "" : spec.getGroup(),
                spec.getVersion(), spec.getKind(), spec.getName()));
            detail.setDisplayLabel(spec.getDisplayLabel());
            detail.setPermalink(spec.getPermalink());
            detail.setAffectedAttachmentNames(spec.getAffectedAttachmentNames() == null
                ? List.of() : new ArrayList<>(spec.getAffectedAttachmentNames()));
        }
        var status = item.getStatus();
        if (status != null) {
            detail.setState(status.getState());
            detail.setReplacedCount(status.getReplacedCount());
            detail.setRecordVersion(status.getRecordVersion());
            detail.setError(status.getError());
            if (status.getFields() != null) {
                detail.setFields(status.getFields().stream()
                    .map(field -> new RewriteFieldView(
                        field.getPath(),
                        field.getReplacements(),
                        field.getAttachmentNames() == null
                            ? List.of() : new ArrayList<>(field.getAttachmentNames()),
                        field.getBeforeHash(),
                        field.getAfterHash()))
                    .toList());
            }
            if (status.getConflict() != null && status.getConflict().getFields() != null) {
                detail.setConflict(new RewriteConflictView(status.getConflict().getFields()
                    .stream()
                    .map(field -> new RewriteConflictFieldView(
                        field.getPath(), field.getReason(), field.getCurrentHash(),
                        field.getExpectedHash()))
                    .toList()));
            }
        }
        return detail;
    }

    /**
     * For ABORTED jobs: whether target-policy attachments annotated with
     * {@code migration-job = jobName} exist that are not recorded as the new
     * attachment of any TRANSFERRED item (implementation §6.6).
     */
    private Mono<Boolean> abortedAnnotatedResidue(MigrationJob job, List<MigrationItem> items) {
        if (JobStatusCalculator.phaseOf(job) != JobPhase.ABORTED) {
            return Mono.just(false);
        }
        var spec = job.getSpec();
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        if (Texts.isBlank(targetPolicy)) {
            return Mono.just(false);
        }
        var protectedNames = JobStatusCalculator.transferredNewAttachmentNames(items);
        return attachmentAccessor.listForJob(targetPolicy, jobName(job))
            .map(AttachmentAccessor::nameOf)
            .filter(Texts::isNotBlank)
            .filter(name -> !protectedNames.contains(name))
            .hasElements()
            .onErrorResume(error -> Mono.just(false));
    }

    private Mono<List<SameLineageLiveAttachmentView>> sameLineageLiveAttachments(
        List<MigrationItem> items) {
        var selectedNames = new LinkedHashSet<String>();
        for (var item : items) {
            if (item.getSpec() != null && Texts.isNotBlank(item.getSpec().getAttachmentName())) {
                selectedNames.add(item.getSpec().getAttachmentName());
            }
        }
        return urlService.listAllAttachments()
            .flatMap(allAttachments -> {
                var selected = new ArrayList<Attachment>();
                for (var attachment : allAttachments) {
                    var name = attachment.getMetadata() == null
                        ? null : attachment.getMetadata().getName();
                    if (name != null && selectedNames.contains(name)) {
                        selected.add(attachment);
                    }
                }
                if (selected.isEmpty()) {
                    return Mono.just(List.<SameLineageLiveAttachmentView>of());
                }
                return lineageService.buildCatalog(selected, allAttachments)
                    .map(catalog -> catalog.sameLineageLiveAttachments().stream()
                        .map(item -> new SameLineageLiveAttachmentView(
                            item.attachmentName(), item.lineage(), item.policyName(),
                            item.permalink(), AttachmentLineageService.SAME_LINEAGE_REASON))
                        .toList());
            })
            .onErrorResume(error -> Mono.just(List.of()));
    }

    private static Instant creationTimestamp(MigrationJob job) {
        return job.getMetadata() == null ? null : job.getMetadata().getCreationTimestamp();
    }

    private static String jobName(MigrationJob job) {
        return job.getMetadata() == null ? null : job.getMetadata().getName();
    }
}
