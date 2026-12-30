package cn.litx.storagemigrator.analysis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * Small, JSON-serializable state records for selection snapshots and
 * background analyses. Large name and result sets live in sibling files so a
 * state update never has to rewrite everything processed so far.
 */
public final class AnalysisModels {

    private AnalysisModels() {
    }

    public enum TaskType {
        PRECHECK, PREVIEW
    }

    public enum TaskStatus {
        PENDING, RUNNING, FINALIZING, COMPLETED, FAILED, CANCELLED
    }

    @Data
    public static class SelectionMeta {
        private String id;
        private String sourcePolicyName;
        private String targetPolicyName;
        private String createdBy;
        private String createdAt;
        private int total;
        private int partCount;
        private boolean finalized;
        /**
         * True while a committed part may not be reflected in the seen index
         * (for example after a crash between part commit and index append).
         * The next append rebuilds the index from the committed parts.
         */
        private boolean indexDirty;
    }

    @Data
    public static class TaskMeta {
        private String id;
        private TaskType type;
        private TaskStatus status;
        private String sourcePolicyName;
        private String targetPolicyName;
        private String selectionId;
        private String compatibleSelectionId;
        private String createdBy;
        private String createdAt;
        private String updatedAt;
        private int total;
        private int processed;
        private int cursorPart;
        private int cursorOffset;
        private int attempts;
        private String error;
        private int resultPageCount;
        private int recordCount;
        private int recordPageCount;
        private int errorCount;
        private int errorPageCount;
        private int impactPageCount;
    }

    /**
     * One field's replacements, keyed by the batch that scanned it. The
     * scanner reports a field total rather than a per-attachment breakdown;
     * keying by batch preserves that total while remaining idempotent when a
     * commit is replayed after a crash.
     */
    @Data
    public static class StoredField {
        private String path;
        private Map<String, Integer> replacementsByBatch = new LinkedHashMap<>();
        private List<String> attachmentNames = new ArrayList<>();
    }

    /**
     * A preview record merged across attachment batches. Contributions are
     * keyed by attachment and overwrite on replay, making batch commits
     * idempotent after a crash.
     */
    @Data
    public static class StoredRecord {
        private String group;
        private String version;
        private String kind;
        private String name;
        private String displayLabel;
        private String permalink;
        private List<StoredField> fields = new ArrayList<>();
    }

    @Data
    public static class ResultFile<T> {
        private List<T> items = new ArrayList<>();
    }
}
