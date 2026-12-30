package cn.litx.storagemigrator.analysis;

import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.web.PrecheckService;
import cn.litx.storagemigrator.web.PreviewService;
import cn.litx.storagemigrator.web.dto.AttachmentImpact;
import cn.litx.storagemigrator.web.dto.ModelRecordCount;
import cn.litx.storagemigrator.web.dto.PrecheckRequest;
import cn.litx.storagemigrator.web.dto.PreviewRecord;
import cn.litx.storagemigrator.web.dto.PreviewResponse;
import cn.litx.storagemigrator.web.dto.PreviewSummary;
import cn.litx.storagemigrator.web.dto.ScanErrorView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Single background execution loop for batched analyses. Each tick processes
 * one bounded attachment batch for one task, commits the cursor, then yields.
 * There is no request-scoped work whose lifetime grows with the selection.
 */
@Slf4j
@Component
public class AnalysisWorker {

    static final int BATCH_SIZE = 20;
    static final Duration PRECHECK_BATCH_TIMEOUT = Duration.ofSeconds(45);
    /**
     * Overall preview budget including selection resolution; the record scan
     * itself is bounded separately by {@link PreviewService#SCAN_TIMEOUT}.
     */
    static final Duration PREVIEW_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration TICK = Duration.ofMillis(250);
    private static final Duration PRUNE_INTERVAL = Duration.ofMinutes(10);
    private static final int RECORD_PAGE_SIZE = 50;
    private static final int IMPACT_PAGE_SIZE = 50;
    private static final int ERROR_PAGE_SIZE = 50;

    private final AnalysisStore store;
    private final PrecheckService precheckService;
    private final PreviewService previewService;
    private final BackgroundTaskRegistry backgroundTasks;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong lastPruneAt =
        new java.util.concurrent.atomic.AtomicLong(0);
    private volatile Disposable loop;

    public AnalysisWorker(AnalysisStore store, PrecheckService precheckService,
        PreviewService previewService, BackgroundTaskRegistry backgroundTasks) {
        this.store = store;
        this.precheckService = precheckService;
        this.previewService = previewService;
        this.backgroundTasks = backgroundTasks;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        var handle = Disposables.swap();
        var subscription = Flux.interval(TICK, TICK)
            .onBackpressureDrop()
            .concatMap(tick -> step()
                .onErrorResume(error -> {
                    log.warn("Analysis worker tick failed: {}",
                        error.getClass().getSimpleName());
                    return Mono.empty();
                }))
            .subscribe(null, error -> log.error("Analysis worker loop failed: {}",
                error.getClass().getSimpleName()));
        handle.update(subscription);
        loop = handle;
        backgroundTasks.track(handle);
    }

    public void stop() {
        running.set(false);
        var current = loop;
        loop = null;
        if (current != null) {
            backgroundTasks.untrack(current);
            current.dispose();
        }
    }

    Mono<Void> step() {
        return Mono.fromCallable(() -> {
                pruneIfDue();
                return pickActive();
            })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(task -> task == null ? Mono.<Void>empty() : process(task));
    }

    private void pruneIfDue() {
        long now = System.currentTimeMillis();
        long last = lastPruneAt.get();
        if (now - last < PRUNE_INTERVAL.toMillis()) {
            return;
        }
        if (!lastPruneAt.compareAndSet(last, now)) {
            return;
        }
        try {
            store.pruneExpired(AnalysisStore.RETENTION);
        } catch (RuntimeException error) {
            log.warn("Analysis cleanup failed: {}", error.getClass().getSimpleName());
        }
    }

    private AnalysisModels.TaskMeta pickActive() {
        for (var meta : store.activeTasks()) {
            if (meta.getStatus() == AnalysisModels.TaskStatus.CANCELLED) {
                continue;
            }
            if (meta.getStatus() == AnalysisModels.TaskStatus.PENDING) {
                return store.updateTask(meta.getId(), current -> {
                    if (current.getStatus() == AnalysisModels.TaskStatus.PENDING) {
                        current.setStatus(AnalysisModels.TaskStatus.RUNNING);
                    }
                    return current;
                });
            }
            if (meta.getStatus() == AnalysisModels.TaskStatus.RUNNING
                || meta.getStatus() == AnalysisModels.TaskStatus.FINALIZING) {
                return meta;
            }
        }
        return null;
    }

    private Mono<Void> process(AnalysisModels.TaskMeta task) {
        if (task.getStatus() == AnalysisModels.TaskStatus.FINALIZING) {
            return Mono.fromRunnable(() -> finalizeTask(task.getId()))
                .subscribeOn(Schedulers.boundedElastic())
                .then()
                .onErrorResume(error -> markFailed(task.getId(), error));
        }
        if (task.getType() == AnalysisModels.TaskType.PREVIEW) {
            return runPreview(task.getId())
                .onErrorResume(error -> markFailed(task.getId(), error));
        }
        BatchPlan plan;
        try {
            plan = nextBatch(task);
        } catch (RuntimeException error) {
            return markFailed(task.getId(), error);
        }
        if (plan.done()) {
            return Mono.fromRunnable(() -> {
                    store.updateTask(task.getId(), meta -> {
                        if (meta.getStatus() == AnalysisModels.TaskStatus.RUNNING) {
                            meta.setStatus(AnalysisModels.TaskStatus.FINALIZING);
                        }
                        return meta;
                    });
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
        }
        if (plan.names().isEmpty()) {
            return Mono.fromRunnable(() -> commitCursorOnly(task.getId(), plan))
                .subscribeOn(Schedulers.boundedElastic()).then();
        }
        return runPrecheck(task, plan)
            .onErrorResume(error -> markFailed(task.getId(), error));
    }

    private BatchPlan nextBatch(AnalysisModels.TaskMeta task) {
        var selection = store.selection(task.getSelectionId());
        int part = task.getCursorPart();
        int offset = task.getCursorOffset();
        while (part < selection.getPartCount()) {
            int partSize = store.selectionPartSize(task.getSelectionId(), part + 1);
            if (offset >= partSize) {
                part++;
                offset = 0;
                continue;
            }
            var names = store.selectionBatch(task.getSelectionId(), part + 1, offset,
                BATCH_SIZE);
            if (!names.isEmpty()) {
                return new BatchPlan(false, names, part, offset + names.size(), partSize);
            }
            part++;
            offset = 0;
        }
        return new BatchPlan(true, List.of(), part, offset, 0);
    }

    private void commitCursorOnly(String taskId, BatchPlan plan) {
        store.mutateTask(taskId, meta -> {
            if (isCancelled(meta)) {
                return null;
            }
            advanceCursor(meta, plan);
            return null;
        });
    }

    private Mono<Void> runPrecheck(AnalysisModels.TaskMeta task, BatchPlan plan) {
        var request = new PrecheckRequest();
        request.setSourcePolicyName(task.getSourcePolicyName());
        request.setTargetPolicyName(task.getTargetPolicyName());
        request.setAttachmentNames(plan.names());
        return precheckService.precheck(request)
            .timeout(PRECHECK_BATCH_TIMEOUT)
            .publishOn(Schedulers.boundedElastic())
            .doOnNext(response -> commitPrecheck(task.getId(), plan, response))
            .then();
    }

    private void commitPrecheck(String taskId, BatchPlan plan,
        cn.litx.storagemigrator.web.dto.PrecheckResponse response) {
        store.mutateTask(taskId, meta -> {
            if (isCancelled(meta)) {
                return null;
            }
            var page = new AnalysisDtos.PrecheckBatchPage();
            page.setItems(response.getItems() == null ? List.of() : response.getItems());
            page.setWarnings(response.getSourceWarnings() == null
                ? List.of() : response.getSourceWarnings());
            page.setTargetPolicy(response.getTargetPolicy());
            store.writeResultPage(taskId, meta.getResultPageCount(), page);
            meta.setResultPageCount(meta.getResultPageCount() + 1);
            var compatible = response.getItems() == null ? List.<String>of()
                : response.getItems().stream()
                    .filter(item -> item.getResult()
                        == cn.litx.storagemigrator.model.PrecheckResult.COMPATIBLE)
                    .map(cn.litx.storagemigrator.web.dto.PrecheckItem::getAttachmentName)
                    .toList();
            if (meta.getCompatibleSelectionId() != null && !compatible.isEmpty()) {
                store.appendNames(meta.getCompatibleSelectionId(), compatible);
            }
            advanceCursor(meta, plan);
            return null;
        });
    }

    /**
     * Runs one preview scan over the complete selection. A single site scan
     * covers every selected attachment, so a selection of any size performs
     * the same number of record reads as a one-shot preview. Attachment names
     * are streamed from the selection snapshot instead of being materialized.
     */
    private Mono<Void> runPreview(String taskId) {
        return Mono.fromCallable(() -> preparePreview(taskId))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(start -> {
                if (start == null) {
                    return Mono.empty();
                }
                Flux<String> names = Flux.defer(
                    () -> store.selectionNameStream(start.selectionId()));
                return previewService.previewSelection(start.sourcePolicyName(),
                        start.targetPolicyName(), names, true)
                    .timeout(PREVIEW_TIMEOUT)
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(response -> commitPreview(taskId, response))
                    .then();
            });
    }

    /**
     * Clears results from a previous failed/cancelled attempt and returns what
     * the whole-selection preview needs to start. Returns {@code null} when the
     * task was cancelled before it started.
     */
    private PreviewStart preparePreview(String taskId) {
        return store.mutateTask(taskId, meta -> {
            if (isCancelled(meta)) {
                return null;
            }
            meta.setProcessed(0);
            meta.setCursorPart(0);
            meta.setCursorOffset(0);
            meta.setResultPageCount(0);
            meta.setRecordCount(0);
            meta.setRecordPageCount(0);
            meta.setErrorCount(0);
            meta.setErrorPageCount(0);
            meta.setImpactPageCount(0);
            store.resetResults(taskId);
            return new PreviewStart(meta.getSourcePolicyName(), meta.getTargetPolicyName(),
                meta.getSelectionId());
        });
    }

    private void commitPreview(String taskId, PreviewResponse response) {
        store.mutateTask(taskId, meta -> {
            if (isCancelled(meta)) {
                return null;
            }
            var records = response.getRecords() == null ? List.<PreviewRecord>of()
                : response.getRecords();
            for (var record : records) {
                mergeRecord(taskId, record, "scan");
            }
            // Only scan errors need to survive into finalization; records are
            // already merged into their own files.
            var batchPage = new AnalysisDtos.PreviewBatchPage();
            batchPage.setScanErrors(response.getScanErrors() == null
                ? List.of() : new ArrayList<>(response.getScanErrors()));
            store.writeResultPage(taskId, 0, batchPage);
            meta.setResultPageCount(1);
            var context = new AnalysisDtos.PreviewContext();
            context.setSameLineage(response.getSameLineageLiveAttachments() == null
                ? new ArrayList<>() : new ArrayList<>(response.getSameLineageLiveAttachments()));
            context.setDisplayNames(displayNames(response));
            store.writeFinal(taskId, "preview-context", context);
            meta.setProcessed(meta.getTotal());
            if (meta.getStatus() == AnalysisModels.TaskStatus.RUNNING) {
                meta.setStatus(AnalysisModels.TaskStatus.FINALIZING);
            }
            return null;
        });
    }

    private static Map<String, String> displayNames(PreviewResponse response) {
        var names = new LinkedHashMap<String, String>();
        if (response.getAttachments() == null) {
            return names;
        }
        for (var impact : response.getAttachments()) {
            if (impact == null || impact.getAttachmentName() == null) {
                continue;
            }
            if (impact.getDisplayName() != null && !impact.getDisplayName().isBlank()) {
                names.put(impact.getAttachmentName(), impact.getDisplayName());
            }
        }
        return names;
    }

    private void mergeRecord(String taskId, PreviewRecord incoming, String batchKey) {
        var stored = new AnalysisModels.StoredRecord();
        stored.setGroup(incoming.getGroup());
        stored.setVersion(incoming.getVersion());
        stored.setKind(incoming.getKind());
        stored.setName(incoming.getName());
        stored.setDisplayLabel(incoming.getDisplayLabel());
        stored.setPermalink(incoming.getPermalink());
        var key = AnalysisStore.recordKey(stored);
        var existing = store.record(taskId, key);
        if (existing != null) {
            stored = existing;
        }
        var fields = new LinkedHashMap<String, AnalysisModels.StoredField>();
        for (var field : stored.getFields()) {
            fields.put(field.getPath(), field);
        }
        if (incoming.getFields() != null) {
            for (var field : incoming.getFields()) {
                var target = fields.computeIfAbsent(field.getPath(), path -> {
                    var created = new AnalysisModels.StoredField();
                    created.setPath(path);
                    return created;
                });
                if (field.getAttachmentNames() != null) {
                    var names = new LinkedHashSet<>(target.getAttachmentNames());
                    names.addAll(field.getAttachmentNames());
                    target.setAttachmentNames(new ArrayList<>(names));
                }
                // A retried commit replaces this scan's contribution rather
                // than adding it a second time.
                target.getReplacementsByBatch().put(batchKey,
                    field.getEstimatedReplacements());
            }
        }
        stored.setFields(new ArrayList<>(fields.values()));
        store.writeRecord(taskId, key, stored);
    }

    private void finalizeTask(String taskId) {
        try {
            store.mutateTask(taskId, meta -> {
                if (isCancelled(meta)) {
                    return null;
                }
                if (meta.getType() == AnalysisModels.TaskType.PRECHECK) {
                    finalizePrecheck(taskId, meta);
                } else {
                    finalizePreview(taskId, meta);
                }
                meta.setStatus(AnalysisModels.TaskStatus.COMPLETED);
                meta.setError(null);
                return null;
            });
        } catch (RuntimeException error) {
            failNow(taskId, error);
        }
    }

    private void finalizePrecheck(String taskId, AnalysisModels.TaskMeta meta) {
        int compatible = 0;
        int incompatible = 0;
        int warnings = 0;
        for (int page = 0; page < meta.getResultPageCount(); page++) {
            var result = store.readResultPage(taskId, page,
                AnalysisDtos.PrecheckBatchPage.class);
            for (var item : result.getItems()) {
                if (item.getResult()
                    == cn.litx.storagemigrator.model.PrecheckResult.COMPATIBLE) {
                    compatible++;
                } else {
                    incompatible++;
                }
            }
            warnings += result.getWarnings() == null ? 0 : result.getWarnings().size();
        }
        var summary = new AnalysisDtos.PrecheckFinal();
        summary.setCompatible(compatible);
        summary.setIncompatible(incompatible);
        summary.setWarningCount(warnings);
        store.writeFinal(taskId, "precheck", summary);
        if (meta.getCompatibleSelectionId() != null) {
            store.finalizeSelection(meta.getCompatibleSelectionId(), true);
        }
    }

    private void finalizePreview(String taskId, AnalysisModels.TaskMeta meta) {
        var entries = new ArrayList<RecordEntry>();
        Map<String, ModelRecordCount> models = new TreeMap<>();
        Map<String, Map<String, ModelRecordCount>> attachmentModels = new HashMap<>();
        int replacements = 0;
        int recordCount = 0;
        for (var key : store.recordKeys(taskId)) {
            var record = store.record(taskId, key);
            if (record == null) {
                continue;
            }
            entries.add(new RecordEntry(key, value(record.getGroup()),
                value(record.getVersion()), value(record.getKind()), value(record.getName())));
            recordCount++;
            var modelKey = value(record.getGroup()) + " " + value(record.getVersion())
                + " " + value(record.getKind());
            var model = models.computeIfAbsent(modelKey, ignored -> new ModelRecordCount(
                record.getGroup(), record.getVersion(), record.getKind(), 0));
            model.setRecordCount(model.getRecordCount() + 1);
            var referenced = new LinkedHashSet<String>();
            for (var field : record.getFields()) {
                for (var contribution : field.getReplacementsByBatch().values()) {
                    replacements += contribution;
                }
                referenced.addAll(field.getAttachmentNames());
            }
            for (var attachment : referenced) {
                var byModel = attachmentModels.computeIfAbsent(attachment,
                    ignored -> new TreeMap<>());
                byModel.computeIfAbsent(modelKey, ignored -> new ModelRecordCount(
                    record.getGroup(), record.getVersion(), record.getKind(), 0))
                    .setRecordCount(byModel.get(modelKey).getRecordCount() + 1);
            }
        }
        // Record pages follow the same model/name ordering as the one-shot
        // preview response instead of the hash-derived record file names.
        entries.sort(Comparator
            .comparing(RecordEntry::group)
            .thenComparing(RecordEntry::version)
            .thenComparing(RecordEntry::kind)
            .thenComparing(RecordEntry::name));
        int pageCount = (entries.size() + RECORD_PAGE_SIZE - 1) / RECORD_PAGE_SIZE;
        for (int page = 0; page < pageCount; page++) {
            int from = page * RECORD_PAGE_SIZE;
            int to = Math.min(from + RECORD_PAGE_SIZE, entries.size());
            var pageKeys = new ArrayList<String>(to - from);
            for (int i = from; i < to; i++) {
                pageKeys.add(entries.get(i).key());
            }
            store.writeRecordPage(taskId, page, pageKeys);
        }
        meta.setRecordCount(recordCount);
        meta.setRecordPageCount(pageCount);

        var uniqueErrors = new LinkedHashMap<String, ScanErrorView>();
        for (int page = 0; page < meta.getResultPageCount(); page++) {
            var result = store.readResultPage(taskId, page,
                AnalysisDtos.PreviewBatchPage.class);
            var pageErrors = result.getScanErrors();
            if (pageErrors == null) {
                continue;
            }
            for (var error : pageErrors) {
                if (error != null) {
                    uniqueErrors.putIfAbsent(errorKey(error), error);
                }
            }
        }
        int errors = uniqueErrors.size();
        int errorPageIndex = 0;
        var errorBuffer = new ArrayList<ScanErrorView>();
        for (var error : uniqueErrors.values()) {
            errorBuffer.add(error);
            if (errorBuffer.size() == ERROR_PAGE_SIZE) {
                writeErrorPage(taskId, errorPageIndex++, errorBuffer);
                errorBuffer.clear();
            }
        }
        if (!errorBuffer.isEmpty()) {
            writeErrorPage(taskId, errorPageIndex++, errorBuffer);
            errorBuffer.clear();
        }
        meta.setErrorCount(errors);
        meta.setErrorPageCount(errorPageIndex);
        var context = store.readFinal(taskId, "preview-context",
            AnalysisDtos.PreviewContext.class);
        var summary = new PreviewSummary(recordCount,
            new ArrayList<>(models.values()), replacements);
        var finalView = new AnalysisDtos.PreviewFinal();
        finalView.setSummary(summary);
        finalView.setSameLineage(context.getSameLineage() == null
            ? new ArrayList<>() : new ArrayList<>(context.getSameLineage()));
        finalView.setErrorCount(errors);
        store.writeFinal(taskId, "preview", finalView);
        writeImpactPages(taskId, meta, attachmentModels, context.getDisplayNames());
    }

    private static String errorKey(ScanErrorView error) {
        return value(error.getGroup()) + " " + value(error.getVersion())
            + " " + value(error.getKind()) + " " + value(error.getName());
    }

    private void writeErrorPage(String taskId, int pageIndex, List<ScanErrorView> items) {
        var view = new AnalysisDtos.ErrorPage();
        view.setPage(pageIndex + 1);
        view.setSize(ERROR_PAGE_SIZE);
        view.getItems().addAll(items);
        store.writeNamedPage(taskId, "errors", pageIndex, view);
    }

    private void writeImpactPages(String taskId, AnalysisModels.TaskMeta meta,
        Map<String, Map<String, ModelRecordCount>> attachmentModels,
        Map<String, String> displayNames) {
        var selection = store.selection(meta.getSelectionId());
        int total = selection.getTotal();
        int pageCount = (total + IMPACT_PAGE_SIZE - 1) / IMPACT_PAGE_SIZE;
        var pageIndex = new int[] {0};
        var current = new ArrayList<AttachmentImpact>();
        store.forEachSelectionName(meta.getSelectionId(), name -> {
            var byModel = attachmentModels.get(name);
            int count = byModel == null ? 0 : byModel.values().stream()
                .mapToInt(ModelRecordCount::getRecordCount).sum();
            var displayName = displayNames == null ? null : displayNames.get(name);
            if (displayName == null || displayName.isBlank()) {
                displayName = name;
            }
            current.add(new AttachmentImpact(name, displayName, count,
                byModel == null ? List.of() : new ArrayList<>(byModel.values()),
                count == 0));
            if (current.size() == IMPACT_PAGE_SIZE) {
                writeImpactPage(taskId, pageIndex[0], pageCount, total, current);
                current.clear();
                pageIndex[0]++;
            }
        });
        if (!current.isEmpty()) {
            writeImpactPage(taskId, pageIndex[0], pageCount, total, current);
        }
        meta.setImpactPageCount(pageCount);
    }

    private void writeImpactPage(String taskId, int pageIndex, int pageCount, int total,
        List<AttachmentImpact> items) {
        var view = new AnalysisDtos.ImpactPage();
        view.setPage(pageIndex + 1);
        view.setPageCount(pageCount);
        view.setSize(IMPACT_PAGE_SIZE);
        view.setTotal(total);
        view.getItems().addAll(items);
        store.writeNamedPage(taskId, "impacts", pageIndex, view);
    }

    private static boolean isCancelled(AnalysisModels.TaskMeta meta) {
        return meta.getStatus() == AnalysisModels.TaskStatus.CANCELLED;
    }

    private static void advanceCursor(AnalysisModels.TaskMeta meta, BatchPlan plan) {
        meta.setProcessed(meta.getProcessed() + plan.names().size());
        if (plan.newOffset() >= plan.partSize()) {
            meta.setCursorPart(plan.part() + 1);
            meta.setCursorOffset(0);
        } else {
            meta.setCursorPart(plan.part());
            meta.setCursorOffset(plan.newOffset());
        }
    }

    private Mono<Void> markFailed(String taskId, Throwable error) {
        return Mono.fromRunnable(() -> failNow(taskId, error))
            .subscribeOn(Schedulers.boundedElastic()).then();
    }

    private void failNow(String taskId, Throwable error) {
        log.warn("Analysis task {} failed", taskId, error);
        try {
            store.updateTask(taskId, meta -> {
                if (meta.getStatus() != AnalysisModels.TaskStatus.CANCELLED) {
                    meta.setStatus(AnalysisModels.TaskStatus.FAILED);
                    meta.setAttempts(meta.getAttempts() + 1);
                    meta.setError(message(error));
                }
                return meta;
            });
        } catch (RuntimeException ignored) {
            // The task may have been deleted; nothing else to record.
        }
    }

    private static String message(Throwable error) {
        var direct = error == null ? null : error.getMessage();
        return direct == null || direct.isBlank()
            ? "分析批次执行失败" : direct;
    }

    private static String value(String value) {
        return value == null ? "" : value;
    }

    private record RecordEntry(String key, String group, String version, String kind,
                               String name) {
    }

    private record BatchPlan(boolean done, List<String> names, int part,
                             int newOffset, int partSize) {
    }

    private record PreviewStart(String sourcePolicyName, String targetPolicyName,
                                String selectionId) {
    }
}
