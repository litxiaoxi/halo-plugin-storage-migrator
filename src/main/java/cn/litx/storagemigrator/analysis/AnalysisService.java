package cn.litx.storagemigrator.analysis;

import cn.litx.storagemigrator.support.Ids;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.PreviewField;
import cn.litx.storagemigrator.web.dto.PreviewRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Console-facing operations for selection snapshots and analysis tasks.
 * Nothing here runs an analysis: creating a task only records it for the
 * background worker and returns immediately.
 */
@Service
@RequiredArgsConstructor
public class AnalysisService {

    public static final int MAX_NAMES_PER_APPEND = 500;

    private final AnalysisStore store;

    public AnalysisDtos.SelectionView createSelection(
        AnalysisDtos.SelectionCreateRequest request, String operator) {
        if (request == null) {
            throw MigrationException.requestInvalid("body", "required");
        }
        var source = Texts.trimToNull(request.getSourcePolicyName());
        var target = Texts.trimToNull(request.getTargetPolicyName());
        if (source == null) {
            throw MigrationException.requestInvalid("sourcePolicyName", "must_not_be_blank");
        }
        if (target == null) {
            throw MigrationException.requestInvalid("targetPolicyName", "must_not_be_blank");
        }
        if (source.equals(target)) {
            throw MigrationException.requestInvalid("targetPolicyName", "must_differ_from_source");
        }
        var meta = new AnalysisModels.SelectionMeta();
        meta.setId(Ids.named("selection"));
        meta.setSourcePolicyName(source);
        meta.setTargetPolicyName(target);
        meta.setCreatedBy(operator);
        meta.setCreatedAt(Instant.now().toString());
        return toView(store.createSelection(meta));
    }

    public AnalysisDtos.SelectionView appendNames(String id,
        AnalysisDtos.SelectionNamesRequest request) {
        if (request == null || request.getNames() == null) {
            throw MigrationException.requestInvalid("names", "required");
        }
        if (request.getNames().size() > MAX_NAMES_PER_APPEND) {
            throw MigrationException.requestInvalid("names",
                "must_contain_at_most_" + MAX_NAMES_PER_APPEND + "_items");
        }
        for (var name : request.getNames()) {
            if (Texts.isBlank(name)) {
                throw MigrationException.requestInvalid("names", "contains_blank");
            }
        }
        try {
            return toView(store.appendNames(id, request.getNames()));
        } catch (AnalysisStore.SelectionFinalizedException error) {
            throw MigrationException.requestInvalid("selection", "already_finalized");
        } catch (AnalysisStore.NotFoundException error) {
            throw MigrationException.selectionNotFound(id);
        } catch (AnalysisStore.InvalidIdException error) {
            throw MigrationException.requestInvalid("name", "invalid_format");
        }
    }

    public AnalysisDtos.SelectionView finalizeSelection(String id, boolean allowEmpty) {
        try {
            return toView(store.finalizeSelection(id, allowEmpty));
        } catch (AnalysisStore.SelectionEmptyException error) {
            throw MigrationException.requestInvalid("selection", "must_not_be_empty");
        } catch (AnalysisStore.NotFoundException error) {
            throw MigrationException.selectionNotFound(id);
        } catch (AnalysisStore.InvalidIdException error) {
            throw MigrationException.requestInvalid("name", "invalid_format");
        }
    }

    public AnalysisDtos.SelectionView selection(String id) {
        return toView(requireSelection(id));
    }

    public List<String> selectionNames(String id) {
        var meta = requireSelection(id);
        if (!meta.isFinalized()) {
            throw MigrationException.requestInvalid("selectionId", "must_be_finalized");
        }
        return store.allSelectionNames(id);
    }

    public AnalysisDtos.AnalysisView createTask(
        AnalysisDtos.AnalysisCreateRequest request, String operator) {
        if (request == null) {
            throw MigrationException.requestInvalid("body", "required");
        }
        AnalysisModels.TaskType type;
        try {
            type = AnalysisModels.TaskType.valueOf(
                Texts.trimToNull(request.getType()) == null
                    ? "" : request.getType().trim().toUpperCase());
        } catch (IllegalArgumentException error) {
            throw MigrationException.requestInvalid("type", "must_be_precheck_or_preview");
        }
        var selectionId = Texts.trimToNull(request.getSelectionId());
        if (selectionId == null) {
            throw MigrationException.requestInvalid("selectionId", "must_not_be_blank");
        }
        var selection = requireSelection(selectionId);
        if (!selection.isFinalized()) {
            throw MigrationException.requestInvalid("selectionId", "must_be_finalized");
        }
        if (type == AnalysisModels.TaskType.PREVIEW && selection.getTotal() == 0) {
            throw MigrationException.requestInvalid("selectionId", "must_not_be_empty");
        }
        var meta = new AnalysisModels.TaskMeta();
        meta.setId(Ids.named("analysis"));
        meta.setType(type);
        meta.setStatus(AnalysisModels.TaskStatus.PENDING);
        meta.setSourcePolicyName(selection.getSourcePolicyName());
        meta.setTargetPolicyName(selection.getTargetPolicyName());
        meta.setSelectionId(selectionId);
        meta.setCreatedBy(operator);
        meta.setCreatedAt(Instant.now().toString());
        meta.setTotal(selection.getTotal());
        if (type == AnalysisModels.TaskType.PRECHECK) {
            var compatible = new AnalysisModels.SelectionMeta();
            compatible.setId(Ids.named("selection"));
            compatible.setSourcePolicyName(selection.getSourcePolicyName());
            compatible.setTargetPolicyName(selection.getTargetPolicyName());
            compatible.setCreatedBy(operator);
            compatible.setCreatedAt(Instant.now().toString());
            store.createSelection(compatible);
            meta.setCompatibleSelectionId(compatible.getId());
        }
        return toView(store.createTask(meta));
    }

    public AnalysisDtos.AnalysisView task(String id) {
        return toView(requireTask(id));
    }

    public AnalysisDtos.AnalysisView cancel(String id) {
        return analysisCall(id, () -> toView(store.updateTask(id, meta -> {
            if (meta.getStatus() == AnalysisModels.TaskStatus.COMPLETED) {
                throw MigrationException.requestInvalid("analysis", "already_completed");
            }
            meta.setStatus(AnalysisModels.TaskStatus.CANCELLED);
            return meta;
        })));
    }

    public AnalysisDtos.AnalysisView retry(String id) {
        return analysisCall(id, () -> toView(store.updateTask(id, meta -> {
            if (meta.getStatus() != AnalysisModels.TaskStatus.FAILED) {
                throw MigrationException.requestInvalid("analysis", "not_failed");
            }
            meta.setStatus(AnalysisModels.TaskStatus.PENDING);
            meta.setError(null);
            return meta;
        })));
    }

    public AnalysisDtos.PrecheckPage precheckPage(String id, int page, int size) {
        var meta = requireType(id, AnalysisModels.TaskType.PRECHECK);
        var count = meta.getResultPageCount();
        var normalized = normalizePage(page, count);
        var result = new AnalysisDtos.PrecheckPage();
        result.setPage(normalized + 1);
        result.setPageCount(count);
        result.setSize(size);
        result.setTotal(meta.getTotal());
        result.setComplete(meta.getStatus() == AnalysisModels.TaskStatus.COMPLETED);
        if (count > 0 && normalized < count) {
            var data = store.readResultPage(id, normalized,
                AnalysisDtos.PrecheckBatchPage.class);
            result.setItems(data.getItems() == null ? List.of() : data.getItems());
            result.setWarnings(data.getWarnings() == null ? List.of() : data.getWarnings());
            result.setTargetPolicy(data.getTargetPolicy());
        }
        if (meta.getStatus() == AnalysisModels.TaskStatus.COMPLETED) {
            var summary = store.readFinal(id, "precheck", AnalysisDtos.PrecheckFinal.class);
            result.setSummaryCompatible(String.valueOf(summary.getCompatible()));
            result.setSummaryIncompatible(String.valueOf(summary.getIncompatible()));
        }
        return result;
    }

    public AnalysisDtos.PreviewRecordPage previewPage(String id, int page, int size) {
        var meta = requireType(id, AnalysisModels.TaskType.PREVIEW);
        var count = meta.getRecordPageCount();
        var normalized = normalizePage(page, count);
        var result = new AnalysisDtos.PreviewRecordPage();
        result.setPage(normalized + 1);
        result.setPageCount(count);
        result.setSize(size);
        result.setTotal(meta.getRecordCount());
        result.setComplete(meta.getStatus() == AnalysisModels.TaskStatus.COMPLETED);
        if (count > 0 && normalized < count) {
            for (var key : store.readRecordPage(id, normalized)) {
                var record = store.record(id, key);
                if (record != null) {
                    result.getRecords().add(toPreviewRecord(record));
                }
            }
        }
        return result;
    }

    public AnalysisDtos.ImpactPage impactPage(String id, int page, int size) {
        var meta = requireType(id, AnalysisModels.TaskType.PREVIEW);
        var count = meta.getImpactPageCount();
        var normalized = normalizePage(page, count);
        if (count > 0 && normalized < count) {
            return store.readNamedPage(id, "impacts", normalized,
                AnalysisDtos.ImpactPage.class);
        }
        var empty = new AnalysisDtos.ImpactPage();
        empty.setPage(normalized);
        empty.setPageCount(count);
        empty.setSize(size);
        return empty;
    }

    public AnalysisDtos.ErrorPage errorsPage(String id, int page, int size) {
        var meta = requireType(id, AnalysisModels.TaskType.PREVIEW);
        var count = meta.getErrorPageCount();
        var normalized = normalizePage(page, Math.max(count, 1));
        var result = count > 0 && normalized < count
            ? store.readNamedPage(id, "errors", normalized, AnalysisDtos.ErrorPage.class)
            : new AnalysisDtos.ErrorPage();
        result.setPage(normalized + 1);
        result.setPageCount(count);
        result.setSize(size);
        result.setTotal(meta.getErrorCount());
        if (result.getItems() == null) {
            result.setItems(new ArrayList<>());
        }
        return result;
    }

    public AnalysisDtos.PreviewFinal previewFinal(String id) {
        var meta = requireType(id, AnalysisModels.TaskType.PREVIEW);
        if (meta.getStatus() != AnalysisModels.TaskStatus.COMPLETED) {
            throw MigrationException.requestInvalid("analysis", "is_not_complete");
        }
        return store.readFinal(id, "preview", AnalysisDtos.PreviewFinal.class);
    }

    private AnalysisModels.SelectionMeta requireSelection(String id) {
        return selectionCall(id, () -> store.selection(id));
    }

    private AnalysisModels.TaskMeta requireTask(String id) {
        return analysisCall(id, () -> store.task(id));
    }

    private AnalysisModels.TaskMeta requireType(String id, AnalysisModels.TaskType type) {
        var meta = requireTask(id);
        if (meta.getType() != type) {
            throw MigrationException.requestInvalid("analysis", "has_different_type");
        }
        return meta;
    }

    private <T> T selectionCall(String id, java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (AnalysisStore.NotFoundException error) {
            throw MigrationException.selectionNotFound(id);
        } catch (AnalysisStore.InvalidIdException error) {
            throw MigrationException.requestInvalid("name", "invalid_format");
        }
    }

    private <T> T analysisCall(String id, java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (AnalysisStore.NotFoundException error) {
            throw MigrationException.analysisNotFound(id);
        } catch (AnalysisStore.InvalidIdException error) {
            throw MigrationException.requestInvalid("name", "invalid_format");
        }
    }

    private static int normalizePage(int page, int count) {
        if (page < 1) {
            throw MigrationException.requestInvalid("page", "must_be_positive");
        }
        return Math.min(page - 1, Math.max(0, count - 1));
    }

    private static PreviewRecord toPreviewRecord(AnalysisModels.StoredRecord stored) {
        var record = new PreviewRecord(stored.getGroup(), stored.getVersion(),
            stored.getKind(), stored.getName(), stored.getDisplayLabel(),
            stored.getPermalink(), new ArrayList<>());
        for (var field : stored.getFields()) {
            var attachments = new ArrayList<>(field.getAttachmentNames());
            int replacements = field.getReplacementsByBatch().values().stream()
                .mapToInt(Integer::intValue).sum();
            record.getFields().add(new PreviewField(field.getPath(), attachments, replacements));
        }
        return record;
    }

    static AnalysisDtos.AnalysisView toView(AnalysisModels.TaskMeta meta) {
        var view = new AnalysisDtos.AnalysisView();
        view.setId(meta.getId());
        view.setType(meta.getType() == null ? null : meta.getType().name());
        view.setStatus(meta.getStatus() == null ? null : meta.getStatus().name());
        view.setSourcePolicyName(meta.getSourcePolicyName());
        view.setTargetPolicyName(meta.getTargetPolicyName());
        view.setSelectionId(meta.getSelectionId());
        view.setCompatibleSelectionId(meta.getCompatibleSelectionId());
        view.setTotal(meta.getTotal());
        view.setProcessed(meta.getProcessed());
        view.setAttempts(meta.getAttempts());
        view.setError(meta.getError());
        view.setCreatedAt(meta.getCreatedAt());
        view.setUpdatedAt(meta.getUpdatedAt());
        var precheck = new AnalysisDtos.PageInfo();
        precheck.setPageCount(meta.getResultPageCount());
        precheck.setTotal(meta.getTotal());
        view.setPrecheck(precheck);
        var records = new AnalysisDtos.PageInfo();
        records.setPageCount(meta.getRecordPageCount());
        records.setTotal(meta.getProcessed());
        view.setRecords(records);
        var impacts = new AnalysisDtos.PageInfo();
        impacts.setPageCount(meta.getImpactPageCount());
        impacts.setTotal(meta.getTotal());
        view.setImpacts(impacts);
        var errors = new AnalysisDtos.PageInfo();
        errors.setPageCount(meta.getErrorPageCount());
        errors.setTotal(meta.getErrorCount());
        view.setErrors(errors);
        return view;
    }

    static AnalysisDtos.SelectionView toView(AnalysisModels.SelectionMeta meta) {
        var view = new AnalysisDtos.SelectionView();
        view.setId(meta.getId());
        view.setSourcePolicyName(meta.getSourcePolicyName());
        view.setTargetPolicyName(meta.getTargetPolicyName());
        view.setTotal(meta.getTotal());
        view.setPartCount(meta.getPartCount());
        view.setFinalized(meta.isFinalized());
        view.setCreatedAt(meta.getCreatedAt());
        return view;
    }
}
