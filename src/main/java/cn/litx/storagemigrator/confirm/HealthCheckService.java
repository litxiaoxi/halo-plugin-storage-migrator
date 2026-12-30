package cn.litx.storagemigrator.confirm;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import cn.litx.storagemigrator.http.SafeAttachmentHttpClient;
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.job.VerifyClassifier;
import cn.litx.storagemigrator.model.CleanupPreview;
import cn.litx.storagemigrator.model.HealthCheckCode;
import cn.litx.storagemigrator.model.HealthCheckIssue;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.HealthCheckStage;
import cn.litx.storagemigrator.model.HealthCheckWarning;
import cn.litx.storagemigrator.model.HealthCheckWarningKind;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentChange;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.ResidualReference;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rollback.RollbackWarningService;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.scan.ScannedRecord;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.AttachmentPermalinks;
import cn.litx.storagemigrator.support.ExternalUrlSupport;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.support.UploadFileNames;
import cn.litx.storagemigrator.web.MigrationException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Pre-confirmation health check (implementation §6.3, api.md §2.10):
 * validates every {@code TRANSFERRED} item's new attachment record and link,
 * runs the secondary old-URL reference scan, re-checks old attachments and
 * produces a read-only cleanup preview and scan-scope warning. The result is
 * persisted into {@code MigrationJob.status.lastHealthCheck}; job phase and
 * disposition selection are never changed and no attachment is deleted.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HealthCheckService {

    static final String ACTION = "health-check";
    public static final List<String> ALLOWED_PHASES = List.of(JobPhase.AWAITING_CONFIRM.name());

    /** Bounded parallelism for per-item link checks and source-check persistence. */
    static final int ITEM_CONCURRENCY = 8;

    public static final String MSG_RESIDUAL_REFERENCE =
        "记录仍引用旧附件 URL，选择删除旧附件时将因被引用保留";
    public static final String MSG_OLD_MISSING =
        "旧附件记录已缺失，回滚将无法保证恢复原始旧链接，删除结果可能异常";
    public static final String MSG_OLD_CHANGED =
        "旧附件关键字段已变化，回滚将无法保证恢复原始旧链接，删除结果可能异常";
    public static final String MSG_REFERENCE_SCAN_FAILED =
        "引用扫描读取记录失败，引用状态未知，无法确认无误";
    public static final String MSG_SCAN_SCOPE_REWRITE =
        "全部公开 API 可读非排除记录（含历史版本、草稿、未发布/回收站、评论、主题与插件设置、"
            + "第三方插件模型等）已原位改写，不创建迁移快照；未注册孤儿扩展、磁盘主题模板文件等"
            + "公开 API 无法读取的数据不在扫描与改写范围。";
    public static final String MSG_SCAN_SCOPE_NO_REWRITE =
        "未开启链接改写，扩展记录中的旧链接不会被改写；未注册孤儿扩展、磁盘主题模板文件、"
            + "外站嵌入、外部搜索索引等公开 API 无法读取的数据不在扫描范围，删除旧附件后旧链接将立即失效。";
    public static final String NOTE_SCAN_SCOPE_REWRITE =
        "扫描公开 API 可读取的全部扩展记录（全部状态、全部历史/草稿快照、评论、菜单、"
            + "主题与插件设置、第三方插件模型等），排除 Attachment、Secret 与本插件自有数据；"
            + "通过公开 API 读取不到的数据（未注册孤儿扩展、磁盘主题模板文件、外站嵌入、"
            + "外部搜索索引等）不在扫描范围。";
    public static final String NOTE_SCAN_SCOPE_NO_REWRITE =
        "未开启改写：确认删除旧附件时不执行零引用扫描，全部成功转存的旧附件将被删除，"
            + "旧链接将立即失效（包括历史版本、草稿、评论、主题设置等全部引用）。";

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentAccessor attachmentAccessor;
    private final AttachmentCleanupService cleanupService;
    private final ExternalUrlSupport externalUrlSupport;
    private final SafeAttachmentHttpClient httpClient;
    private final ReferenceScanService referenceScanService;
    private final RollbackWarningService warningService;
    private final HealthCheckProgressService progressService;

    /**
     * {@code POST /jobs/{name}/health-check}: only valid in
     * {@code AWAITING_CONFIRM}; evaluates, persists {@code lastHealthCheck}
     * (and item source checks) and returns the result even when failures exist.
     */
    public Mono<HealthCheckResult> healthCheck(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.AWAITING_CONFIRM) {
                    return Mono.error(MigrationException.jobInvalidState(
                        phase == null ? null : phase.name(), ACTION, ALLOWED_PHASES));
                }
                var run = progressService.begin(jobName);
                return extensionOps.listItems(jobName)
                    .flatMap(items -> evaluateAndPersist(jobName, job, items, run))
                    .doOnError(run::fail)
                    .doOnCancel(() -> run.fail(new java.util.concurrent.CancellationException(
                        "健康校验已取消")));
            });
    }

    /** Latest in-memory progress of the health check for the job. */
    public cn.litx.storagemigrator.web.dto.HealthCheckProgressView healthCheckProgress(
        String jobName) {
        return progressService.snapshot(jobName);
    }

    /**
     * Evaluates the health check and persists {@code lastHealthCheck} plus
     * refreshed {@code sourceCheck}s of {@code TRANSFERRED} items.
     */
    public Mono<HealthCheckResult> evaluateAndPersist(String jobName, MigrationJob job,
        List<MigrationItem> items) {
        return evaluateAndPersist(jobName, job, items, progressService.begin(jobName));
    }

    private Mono<HealthCheckResult> evaluateAndPersist(String jobName, MigrationJob job,
        List<MigrationItem> items, HealthCheckProgressService.Run run) {
        return Mono.defer(() -> evaluate(job, items, run))
            .flatMap(evaluation -> persistHealthCheck(jobName, evaluation.result())
                .then(Mono.defer(() -> persistSourceChecks(jobName, items,
                    evaluation.checksByItem(), run)))
                .thenReturn(evaluation.result()))
            .doOnSuccess(result -> run.complete())
            .doOnError(run::fail)
            .doOnCancel(() -> run.fail(new java.util.concurrent.CancellationException(
                "健康校验已取消")));
    }

    /** Pure evaluation: reads attachments and scans records, writes nothing. */
    public Mono<Evaluation> evaluate(MigrationJob job, List<MigrationItem> items) {
        return evaluate(job, items, HealthCheckProgressService.Run.detached());
    }

    private Mono<Evaluation> evaluate(MigrationJob job, List<MigrationItem> items,
        HealthCheckProgressService.Run run) {
        var now = Times.now();
        var transferred = transferredItems(items);
        var urlsByItem = oldUrlsByItem(transferred);
        run.startStage(HealthCheckStage.CHECKING_NEW_ATTACHMENTS, transferred.size());
        var attachmentsChecked = new AtomicInteger();
        return Flux.fromIterable(transferred)
            .flatMapSequential(item -> checkNewAttachment(job, item)
                .doOnNext(check -> run.progress(attachmentsChecked.incrementAndGet())),
                ITEM_CONCURRENCY)
            .collectList()
            .flatMap(itemChecks -> {
                var failures = new ArrayList<HealthCheckIssue>();
                var unverifiable = new ArrayList<HealthCheckIssue>();
                for (var check : itemChecks) {
                    if (check.failure() != null) {
                        failures.add(check.failure());
                    }
                    if (check.unverifiable() != null) {
                        unverifiable.add(check.unverifiable());
                    }
                }
                run.startStage(HealthCheckStage.SCANNING_REFERENCES, 0);
                return referenceScanService.scanByName(urlsByItem)
                    .flatMap(scan -> {
                        var allFailures = new ArrayList<>(failures);
                        for (var error : scan.errors()) {
                            allFailures.add(scanFailure(error));
                        }
                        run.startStage(HealthCheckStage.CHECKING_OLD_ATTACHMENTS,
                            transferred.size());
                        return warningService.evaluate(items, run::progress)
                            .flatMap(oldEvaluation -> {
                                run.startStage(HealthCheckStage.BUILDING_CLEANUP_PREVIEW,
                                    transferred.size());
                                return buildCleanupPreview(job, transferred, scan, run)
                                    .map(preview -> buildEvaluation(now, job, allFailures,
                                        unverifiable, scan, oldEvaluation, preview));
                            });
                    });
            });
    }

    private Evaluation buildEvaluation(Instant now, MigrationJob job,
        List<HealthCheckIssue> failures, List<HealthCheckIssue> unverifiable,
        ReferenceScanService.ScanResult scan,
        RollbackWarningService.RollbackEvaluation oldEvaluation, CleanupPreview preview) {
        var residualReferences = new ArrayList<ResidualReference>();
        var warnings = new ArrayList<HealthCheckWarning>();
        for (var hit : scan.hits()) {
            var reference = toResidualReference(hit);
            residualReferences.add(reference);
            warnings.add(residualWarning(reference));
        }
        var oldChanges = new ArrayList<OldAttachmentChange>();
        var rollbackResult = oldEvaluation.result();
        if (rollbackResult != null && rollbackResult.getWarnings() != null) {
            for (var oldWarning : rollbackResult.getWarnings()) {
                if (oldWarning == null || oldWarning.getStatus() == null) {
                    continue;
                }
                var changedFields = oldWarning.getChangedFields() == null
                    ? List.<String>of() : new ArrayList<>(oldWarning.getChangedFields());
                oldChanges.add(new OldAttachmentChange(oldWarning.getItemName(),
                    oldWarning.getAttachmentName(), oldWarning.getStatus(), changedFields));
                warnings.add(oldAttachmentWarning(oldWarning.getItemName(),
                    oldWarning.getAttachmentName(), oldWarning.getStatus(), changedFields));
            }
        }
        warnings.add(scanScopeWarning(JobStatusCalculator.rewriteReferences(job)));
        var result = new HealthCheckResult(now, failures.isEmpty(), failures, unverifiable,
            warnings, residualReferences, oldChanges, preview);
        return new Evaluation(result, oldEvaluation.checksByItem());
    }

    private static ResidualReference toResidualReference(ScannedRecord scanned) {
        var fields = new ArrayList<String>();
        if (scanned.fields() != null) {
            for (var field : scanned.fields()) {
                if (field != null && Texts.isNotBlank(field.path())
                    && !fields.contains(field.path())) {
                    fields.add(field.path());
                }
            }
        }
        return new ResidualReference(scanned.record(), scanned.displayLabel(), fields);
    }

    private static HealthCheckWarning residualWarning(ResidualReference reference) {
        var warning = new HealthCheckWarning();
        warning.setKind(HealthCheckWarningKind.RESIDUAL_REFERENCE);
        warning.setMessage(MSG_RESIDUAL_REFERENCE);
        warning.setRecord(reference.getRecord());
        warning.setFields(reference.getFields());
        return warning;
    }

    private static HealthCheckWarning oldAttachmentWarning(String itemName, String attachmentName,
        SourceCheckStatus status, List<String> changedFields) {
        var warning = new HealthCheckWarning();
        warning.setKind(HealthCheckWarningKind.OLD_ATTACHMENT_CHANGED);
        warning.setMessage(status == SourceCheckStatus.MISSING ? MSG_OLD_MISSING
            : MSG_OLD_CHANGED);
        warning.setItemName(itemName);
        warning.setAttachmentName(attachmentName);
        warning.setStatus(status);
        warning.setChangedFields(changedFields);
        return warning;
    }

    private static HealthCheckIssue scanFailure(RecordRef error) {
        var label = ReferenceScanService.recordLabel(error);
        return new HealthCheckIssue(label, "*", HealthCheckCode.REFERENCE_SCAN_FAILED,
            MSG_REFERENCE_SCAN_FAILED + "：" + label);
    }

    private static HealthCheckWarning scanScopeWarning(boolean rewriteReferences) {
        var warning = new HealthCheckWarning();
        warning.setKind(HealthCheckWarningKind.SCAN_SCOPE);
        warning.setMessage(rewriteReferences ? MSG_SCAN_SCOPE_REWRITE : MSG_SCAN_SCOPE_NO_REWRITE);
        return warning;
    }

    // ------------------------------------------------------------------ new link checks

    private Mono<ItemCheck> checkNewAttachment(MigrationJob job, MigrationItem item) {
        var itemName = itemName(item);
        var spec = item.getSpec();
        var status = item.getStatus();
        var oldAttachmentName = spec == null ? null : spec.getAttachmentName();
        var targetPolicy = Texts.firstNonBlank(
            spec == null ? null : spec.getTargetPolicyName(),
            job.getSpec() == null ? null : job.getSpec().getTargetPolicyName());
        var newAttachmentName = status == null ? null : status.getNewAttachmentName();
        if (Texts.isBlank(newAttachmentName)) {
            return Mono.just(ItemCheck.failure(itemName, oldAttachmentName,
                HealthCheckCode.NEW_ATTACHMENT_MISSING, "新附件记录不存在"));
        }
        return attachmentAccessor.find(newAttachmentName)
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.just(ItemCheck.failure(itemName, oldAttachmentName,
                        HealthCheckCode.NEW_ATTACHMENT_MISSING, "新附件记录不存在"));
                }
                var attachment = optional.get();
                var attachmentPolicy = attachment.getSpec() == null
                    ? null : attachment.getSpec().getPolicyName();
                if (Texts.isBlank(targetPolicy) || !targetPolicy.equals(attachmentPolicy)) {
                    return Mono.just(ItemCheck.failure(itemName, oldAttachmentName,
                        HealthCheckCode.NEW_ATTACHMENT_MISSING, "新附件不属于目标存储策略"));
                }
                var permalink = Texts.firstNonBlank(
                    AttachmentPermalinks.resolvePermalink(attachment),
                    AttachmentPermalinks.normalize(status.getNewPermalink()));
                if (Texts.isBlank(permalink)) {
                    return Mono.just(ItemCheck.unverifiable(itemName, oldAttachmentName,
                        "新附件缺少永久链接"));
                }
                var absolute = externalUrlSupport.resolveAbsolute(permalink);
                if (absolute.isEmpty()) {
                    return Mono.just(ItemCheck.unverifiable(itemName, oldAttachmentName,
                        "新附件链接无法解析为绝对地址"));
                }
                return httpClient.checkLink(absolute.get())
                    .defaultIfEmpty(new LinkCheck(Reachability.UNVERIFIABLE, 0, "no_result",
                        null, null))
                    .flatMap(link -> classifyLink(itemName, oldAttachmentName, item, link));
            });
    }

    private Mono<ItemCheck> classifyLink(String itemName, String oldAttachmentName,
        MigrationItem item, LinkCheck link) {
        if (link.reachability() == Reachability.REACHABLE) {
            return expectedSizeAndMediaType(item).map(expected -> {
                Long expectedSize = expected.size();
                if (expectedSize != null && expectedSize > 0 && link.contentLength() != null
                    && !expectedSize.equals(link.contentLength())) {
                    return ItemCheck.failure(itemName, oldAttachmentName,
                        HealthCheckCode.NEW_URL_CONTENT_MISMATCH, "新附件长度与源文件不一致");
                }
                if (!VerifyClassifier.mediaTypeCompatible(expected.mediaType(),
                    link.contentType())) {
                    return ItemCheck.failure(itemName, oldAttachmentName,
                        HealthCheckCode.NEW_URL_CONTENT_MISMATCH, "新附件内容类型与源文件不兼容");
                }
                return ItemCheck.ok();
            });
        }
        if (isExplicitlyUnreachable(link)) {
            var reason = Texts.defaultIfBlank(link.reason(), "http_" + link.statusCode());
            return Mono.just(ItemCheck.failure(itemName, oldAttachmentName,
                HealthCheckCode.NEW_URL_UNREACHABLE, "新附件链接不可访问（" + reason + "）"));
        }
        var reason = Texts.defaultIfBlank(link.reason(), "unverifiable");
        return Mono.just(ItemCheck.unverifiable(itemName, oldAttachmentName,
            "新附件链接无法验证（" + reason + "）"));
    }

    private static boolean isExplicitlyUnreachable(LinkCheck link) {
        return link.reachability() == Reachability.UNREACHABLE
            && (link.statusCode() == 404 || link.statusCode() == 410);
    }

    private Mono<ExpectedContent> expectedSizeAndMediaType(MigrationItem item) {
        var spec = item.getSpec();
        var snapshot = spec == null ? null : spec.getSourceSnapshot();
        Long size = snapshot != null && snapshot.getSize() != null && snapshot.getSize() > 0
            ? snapshot.getSize() : null;
        String mediaType = snapshot == null ? null : Texts.trimToNull(snapshot.getMediaType());
        String displayName = snapshot == null ? null : snapshot.getDisplayName();
        if (size != null && mediaType != null) {
            return Mono.just(new ExpectedContent(size, mediaType));
        }
        var oldName = spec == null ? null : spec.getAttachmentName();
        return attachmentAccessor.find(oldName)
            .map(optional -> {
                var oldSpec = optional.map(Attachment::getSpec).orElse(null);
                Long resolvedSize = size;
                if (resolvedSize == null && oldSpec != null && oldSpec.getSize() != null
                    && oldSpec.getSize() > 0) {
                    resolvedSize = oldSpec.getSize();
                }
                String resolvedMedia = mediaType;
                if (resolvedMedia == null && oldSpec != null) {
                    resolvedMedia = Texts.trimToNull(oldSpec.getMediaType());
                }
                if (resolvedMedia == null && Texts.isNotBlank(displayName)) {
                    resolvedMedia = UploadFileNames.inferMediaType(displayName).orElse(null);
                }
                return new ExpectedContent(resolvedSize, resolvedMedia);
            })
            .defaultIfEmpty(new ExpectedContent(size, mediaType));
    }

    // ------------------------------------------------------------------ cleanup preview

    private Mono<CleanupPreview> buildCleanupPreview(MigrationJob job,
        List<MigrationItem> transferred, ReferenceScanService.ScanResult scan,
        HealthCheckProgressService.Run run) {
        boolean rewrite = JobStatusCalculator.rewriteReferences(job);
        var toDelete = new ArrayList<String>();
        var retainReferenced = new ArrayList<String>();
        var retainShared = new ArrayList<String>();
        var policyMissing = new ArrayList<String>();
        var policyCache = new ConcurrentHashMap<String, Boolean>();
        var sharedCache = cleanupService.newSharedObjectCache();
        boolean scanErrors = scan.hasErrors();
        var classified = new AtomicInteger();
        return Flux.fromIterable(transferred)
            .flatMapSequential(item -> classifyCleanup(job, item, rewrite,
                scan.matchedOwners(), scanErrors, policyCache, sharedCache)
                .doOnNext(classification -> run.progress(classified.incrementAndGet())),
                ITEM_CONCURRENCY)
            .collectList()
            .map(classes -> {
                for (var classification : classes) {
                    if (classification.attachmentName() == null) {
                        continue;
                    }
                    switch (classification.kind()) {
                        case DELETE -> toDelete.add(classification.attachmentName());
                        case RETAIN_REFERENCED ->
                            retainReferenced.add(classification.attachmentName());
                        case RETAIN_SHARED -> retainShared.add(classification.attachmentName());
                        case POLICY_MISSING -> policyMissing.add(classification.attachmentName());
                    }
                }
                return new CleanupPreview(toDelete, retainReferenced, retainShared, policyMissing,
                    rewrite ? NOTE_SCAN_SCOPE_REWRITE : NOTE_SCAN_SCOPE_NO_REWRITE);
            });
    }

    private Mono<CleanupClassification> classifyCleanup(MigrationJob job, MigrationItem item,
        boolean rewrite, java.util.Set<String> matchedOwners, boolean scanErrors,
        Map<String, Boolean> policyCache,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var spec = item.getSpec();
        var attachmentName = spec == null ? null : spec.getAttachmentName();
        if (Texts.isBlank(attachmentName)) {
            return Mono.just(CleanupClassification.none());
        }
        if (rewrite && (scanErrors || matchedOwners.contains(itemName(item)))) {
            return Mono.just(new CleanupClassification(attachmentName,
                CleanupKind.RETAIN_REFERENCED));
        }
        var sourcePolicy = Texts.firstNonBlank(spec.getSourcePolicyName(),
            job.getSpec() == null ? null : job.getSpec().getSourcePolicyName());
        return attachmentAccessor.find(attachmentName)
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    // Record absence means cleanup is an idempotent no-op (DELETED).
                    return Mono.just(new CleanupClassification(attachmentName,
                        CleanupKind.DELETE));
                }
                return cleanupService.sharedStorageObject(sourcePolicy, optional.get(),
                        sharedCache)
                    .flatMap(shared -> {
                        if (shared) {
                            return Mono.just(new CleanupClassification(attachmentName,
                                CleanupKind.RETAIN_SHARED));
                        }
                        return policyAvailability(sourcePolicy, policyCache)
                            .map(available -> new CleanupClassification(attachmentName,
                                available ? CleanupKind.DELETE : CleanupKind.POLICY_MISSING));
                    })
                    // Shared object status could not be confirmed: retain instead of
                    // failing the whole health check (matches cleanup retention rules).
                    .onErrorResume(error -> {
                        log.warn("Shared storage object check failed during health check for "
                                + "attachment {}: {}", attachmentName,
                            ErrorClassification.safeReason(error));
                        return Mono.just(new CleanupClassification(attachmentName,
                            CleanupKind.RETAIN_SHARED));
                    });
            });
    }

    private Mono<Boolean> policyAvailability(String policyName, Map<String, Boolean> cache) {
        if (Texts.isBlank(policyName)) {
            return Mono.just(false);
        }
        var cached = cache.get(policyName);
        if (cached != null) {
            return Mono.just(cached);
        }
        return cleanupService.targetPolicyAvailable(policyName)
            .map(available -> {
                cache.putIfAbsent(policyName, available);
                return available;
            });
    }

    // ------------------------------------------------------------------ persistence

    private Mono<Void> persistHealthCheck(String jobName, HealthCheckResult result) {
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                if (status.getPhase() == JobPhase.AWAITING_CONFIRM) {
                    status.setLastHealthCheck(result);
                }
            }, ModelValidator::requireJob)
            .then();
    }

    private Mono<Void> persistSourceChecks(String jobName, List<MigrationItem> items,
        Map<String, SourceCheck> checksByItem, HealthCheckProgressService.Run run) {
        int total = transferredCount(items);
        run.startStage(HealthCheckStage.SAVING_RESULTS, total);
        if (checksByItem == null || checksByItem.isEmpty()) {
            run.progress(total);
            return Mono.empty();
        }
        var done = new AtomicInteger();
        return Flux.fromIterable(items)
            .filter(item -> JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED)
            .flatMap(item -> {
                var name = itemName(item);
                var check = checksByItem.get(name);
                if (Texts.isBlank(name) || check == null) {
                    run.progress(done.incrementAndGet());
                    return Mono.empty();
                }
                return extensionOps.update(MigrationItem.class, name, current -> {
                        var status = current.ensureStatus();
                        if (status.getUploadState() == UploadState.TRANSFERRED) {
                            status.setSourceCheck(check);
                        }
                    }, ModelValidator::requireItem)
                    .onErrorResume(error -> {
                        log.warn("Failed to persist source check for job {} item {}: {}",
                            jobName, name, ErrorClassification.safeReason(error));
                        return Mono.empty();
                    })
                    .doFinally(signal -> run.progress(done.incrementAndGet()))
                    .then();
            }, ITEM_CONCURRENCY)
            .then();
    }

    // ------------------------------------------------------------------ helpers

    private static List<MigrationItem> transferredItems(List<MigrationItem> items) {
        var transferred = new ArrayList<MigrationItem>();
        if (items != null) {
            for (var item : items) {
                if (JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED) {
                    transferred.add(item);
                }
            }
        }
        return transferred;
    }

    private static int transferredCount(List<MigrationItem> items) {
        if (items == null) {
            return 0;
        }
        int count = 0;
        for (var item : items) {
            if (JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, List<String>> oldUrlsByItem(List<MigrationItem> transferred) {
        var urlsByItem = new LinkedHashMap<String, List<String>>();
        for (var item : transferred) {
            var name = itemName(item);
            if (Texts.isBlank(name)) {
                continue;
            }
            var spec = item.getSpec();
            var snapshot = spec == null ? null : spec.getSourceSnapshot();
            if (snapshot == null) {
                continue;
            }
            var urls = new LinkedHashSet<String>();
            if (Texts.isNotBlank(snapshot.getPermalink())) {
                urls.add(snapshot.getPermalink());
            }
            if (snapshot.getThumbnails() != null) {
                for (var url : snapshot.getThumbnails().values()) {
                    if (Texts.isNotBlank(url)) {
                        urls.add(url);
                    }
                }
            }
            if (!urls.isEmpty()) {
                urlsByItem.put(name, new ArrayList<>(urls));
            }
        }
        return urlsByItem;
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private enum CleanupKind {
        DELETE,
        RETAIN_REFERENCED,
        RETAIN_SHARED,
        POLICY_MISSING
    }

    private record CleanupClassification(String attachmentName, CleanupKind kind) {

        private static CleanupClassification none() {
            return new CleanupClassification(null, CleanupKind.DELETE);
        }
    }

    private record ExpectedContent(Long size, String mediaType) {
    }

    private record ItemCheck(HealthCheckIssue failure, HealthCheckIssue unverifiable) {

        private static ItemCheck ok() {
            return new ItemCheck(null, null);
        }

        private static ItemCheck failure(String itemName, String attachmentName,
            HealthCheckCode code, String reason) {
            return new ItemCheck(new HealthCheckIssue(itemName, attachmentName, code, reason),
                null);
        }

        private static ItemCheck unverifiable(String itemName, String attachmentName,
            String reason) {
            return new ItemCheck(null, new HealthCheckIssue(itemName, attachmentName,
                HealthCheckCode.NEW_URL_UNVERIFIABLE, reason));
        }
    }

    /** Evaluation result: API model plus per-item source checks to persist. */
    public record Evaluation(HealthCheckResult result, Map<String, SourceCheck> checksByItem) {
    }
}
