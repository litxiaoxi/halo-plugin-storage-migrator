package cn.litx.storagemigrator.extension;

import cn.litx.storagemigrator.MigrationConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * URL history ledger keyed by attachment lineage. metadata.name is the lineage
 * identifier; generation nodes are append-only and never removed.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = MigrationConstants.API_GROUP,
    version = MigrationConstants.API_VERSION,
    kind = "AttachmentMigrationState",
    plural = "attachmentmigrationstates",
    singular = "attachmentmigrationstate")
public class AttachmentMigrationState extends AbstractExtension {

    public static final String KIND = "AttachmentMigrationState";

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec;

    public Spec ensureSpec() {
        if (spec == null) {
            spec = new Spec();
        }
        return spec;
    }

    @Data
    @Schema(name = "AttachmentMigrationStateSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String lineage;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private List<Generation> generations;
    }

    @Data
    @Schema(name = "AttachmentMigrationGeneration")
    public static class Generation {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String jobName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String sourceAttachmentName;

        private String sourcePermalink;

        private Map<String, String> sourceThumbnails;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String attachmentName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String policyName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String sourcePolicyName;

        /** Optional handler location annotations only; never business annotations. */
        private Map<String, String> annotations;

        private String permalink;

        private Map<String, String> thumbnails;

        private Boolean revoked;

        private Instant revokedAt;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private Instant createdAt;
    }
}
