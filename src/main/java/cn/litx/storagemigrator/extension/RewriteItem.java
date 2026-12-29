package cn.litx.storagemigrator.extension;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.RewriteConflictReason;
import cn.litx.storagemigrator.model.RewriteItemState;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * One rewrite item per affected extension record. The spec locates the target
 * record; status holds field digests instead of field contents.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = MigrationConstants.API_GROUP,
    version = MigrationConstants.API_VERSION,
    kind = "RewriteItem",
    plural = "rewriteitems",
    singular = "rewriteitem")
public class RewriteItem extends AbstractExtension {

    public static final String KIND = "RewriteItem";

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec;

    private Status status;

    public Spec ensureSpec() {
        if (spec == null) {
            spec = new Spec();
        }
        return spec;
    }

    public Status ensureStatus() {
        if (status == null) {
            status = new Status();
        }
        return status;
    }

    @Data
    @Schema(name = "RewriteItemSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String jobName;

        /** Model API group; empty string for core resources such as ConfigMap. */
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String group;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String version;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String kind;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String name;

        /** Display-only label (title/name) of the target record. */
        private String displayLabel;

        /** Display-only page address of the target record. */
        private String permalink;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private List<String> affectedAttachmentNames;
    }

    @Data
    @Schema(name = "RewriteItemStatus")
    public static class Status {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private RewriteItemState state;

        /**
         * Affected fields. Written as the write-ahead intent before updating
         * the target record; only digests are stored, never field contents.
         */
        private List<RewriteField> fields;

        private RewriteConflict conflict;

        private Integer replacedCount;

        private Long recordVersion;

        private ErrorInfo error;
    }

    @Data
    @Schema(name = "RewriteField")
    public static class RewriteField {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String path;

        private Integer replacements;

        private List<String> attachmentNames;

        private String beforeHash;

        private String afterHash;
    }

    @Data
    @Schema(name = "RewriteConflict")
    public static class RewriteConflict {

        private List<RewriteConflictField> fields;
    }

    @Data
    @Schema(name = "RewriteConflictField")
    public static class RewriteConflictField {

        private String path;

        private RewriteConflictReason reason;

        private String currentHash;

        private String expectedHash;
    }
}
