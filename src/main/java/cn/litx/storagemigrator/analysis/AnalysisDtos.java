package cn.litx.storagemigrator.analysis;

import cn.litx.storagemigrator.web.dto.AttachmentImpact;
import cn.litx.storagemigrator.web.dto.PrecheckItem;
import cn.litx.storagemigrator.web.dto.PreviewRecord;
import cn.litx.storagemigrator.web.dto.PreviewSummary;
import cn.litx.storagemigrator.web.dto.SameLineageLiveAttachmentView;
import cn.litx.storagemigrator.web.dto.ScanErrorView;
import cn.litx.storagemigrator.web.dto.SourceWarning;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * Console API payloads for selection snapshots and background analyses.
 */
public final class AnalysisDtos {

    private AnalysisDtos() {
    }

    @Data
    public static class SelectionCreateRequest {
        private String sourcePolicyName;
        private String targetPolicyName;
    }

    @Data
    public static class SelectionNamesRequest {
        private List<String> names;
    }

    @Data
    public static class SelectionView {
        private String id;
        private String sourcePolicyName;
        private String targetPolicyName;
        private int total;
        private int partCount;
        private boolean finalized;
        private String createdAt;
    }

    @Data
    public static class AnalysisCreateRequest {
        private String type;
        private String selectionId;
    }

    @Data
    public static class AnalysisView {
        private String id;
        private String type;
        private String status;
        private String sourcePolicyName;
        private String targetPolicyName;
        private String selectionId;
        private String compatibleSelectionId;
        private int total;
        private int processed;
        private int attempts;
        private String error;
        private String createdAt;
        private String updatedAt;
        private PageInfo precheck;
        private PageInfo records;
        private PageInfo impacts;
        private PageInfo errors;
    }

    @Data
    public static class PageInfo {
        private int pageCount;
        private int total;
    }

    @Data
    public static class PrecheckPage {
        private int page;
        private int size;
        private int pageCount;
        private int total;
        private boolean complete;
        private List<PrecheckItem> items = new ArrayList<>();
        private List<SourceWarning> warnings = new ArrayList<>();
        private cn.litx.storagemigrator.policy.PolicySummary targetPolicy;
        private String summaryCompatible;
        private String summaryIncompatible;
    }

    @Data
    public static class PreviewRecordPage {
        private int page;
        private int size;
        private int pageCount;
        private int total;
        private boolean complete;
        private List<PreviewRecord> records = new ArrayList<>();
    }

    @Data
    public static class ImpactPage {
        private int page;
        private int size;
        private int pageCount;
        private int total;
        private List<AttachmentImpact> items = new ArrayList<>();
    }

    @Data
    public static class ErrorPage {
        private int page;
        private int size;
        private int pageCount;
        private int total;
        private List<ScanErrorView> items = new ArrayList<>();
    }

    @Data
    public static class PreviewFinal {
        private PreviewSummary summary;
        private List<SameLineageLiveAttachmentView> sameLineage =
            new ArrayList<>();
        private int errorCount;
    }

    /** Whole-selection context computed once before batched previews. */
    @Data
    public static class PreviewContext {
        private List<SameLineageLiveAttachmentView> sameLineage =
            new ArrayList<>();
        private Map<String, String> displayNames = new java.util.LinkedHashMap<>();
    }

    /**
     * Per-result-page payload of a preview scan. Only scan errors are
     * persisted here; merged records live in their own files.
     */
    @Data
    public static class PreviewBatchPage {
        private List<ScanErrorView> scanErrors = new ArrayList<>();
    }

    @Data
    public static class PrecheckFinal {
        private int compatible;
        private int incompatible;
        private int warningCount;
    }

    @Data
    public static class PrecheckBatchPage {
        private List<PrecheckItem> items = new ArrayList<>();
        private List<SourceWarning> warnings = new ArrayList<>();
        private cn.litx.storagemigrator.policy.PolicySummary targetPolicy;
    }
}
