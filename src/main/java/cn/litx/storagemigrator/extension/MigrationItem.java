package cn.litx.storagemigrator.extension;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.ForceFinalizeTarget;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * One item per selected old attachment, tracking upload, verification and
 * cleanup state independently.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = MigrationConstants.API_GROUP,
    version = MigrationConstants.API_VERSION,
    kind = "MigrationItem",
    plural = "migrationitems",
    singular = "migrationitem")
public class MigrationItem extends AbstractExtension {

    public static final String KIND = "MigrationItem";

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
    @Schema(name = "MigrationItemSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String jobName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String attachmentName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String sourcePolicyName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private SourceSnapshot sourceSnapshot;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String targetPolicyName;
    }

    @Data
    @Schema(name = "MigrationItemStatus")
    public static class Status {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private UploadState uploadState;

        private Long bytesTransferred;

        private Long totalBytes;

        private String newAttachmentName;

        private String newPermalink;

        private Map<String, String> newThumbnails;

        private VerifyStatus verifyStatus;

        private String verifyError;

        private SourceCheck sourceCheck;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private TargetCleanupState targetCleanupState;

        private String targetCleanupError;

        private ErrorInfo error;

        private String abandonedBy;

        private Instant abandonedAt;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private OldAttachmentCleanupState oldAttachmentCleanupState;

        private String oldAttachmentCleanupError;

        private String forceFinalizedBy;

        private Instant forceFinalizedAt;

        private String forceFinalizeReason;

        private ForceFinalizeTarget forceFinalizeTarget;
    }
}
