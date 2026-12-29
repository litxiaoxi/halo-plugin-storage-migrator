package cn.litx.storagemigrator.extension;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.model.RollbackWarning;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * A storage migration job. The spec is fixed at creation time; lifecycle,
 * counters and audit fields live in status.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = MigrationConstants.API_GROUP,
    version = MigrationConstants.API_VERSION,
    kind = "MigrationJob",
    plural = "migrationjobs",
    singular = "migrationjob")
public class MigrationJob extends AbstractExtension {

    public static final String KIND = "MigrationJob";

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
    @Schema(name = "MigrationJobSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String sourcePolicyName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String targetPolicyName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private List<String> attachmentNames;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private Options options;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private TargetPolicySnapshot targetPolicySnapshot;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String createdBy;

        @Data
        @Schema(name = "MigrationJobOptions")
        public static class Options {

            /**
             * Legacy creation-time rewrite option. New jobs leave this null and
             * decide after transfer completes (see {@code Status.rewriteReferences}).
             */
            private Boolean rewriteReferences;
        }
    }

    @Data
    @Schema(name = "MigrationJobStatus")
    public static class Status {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private JobPhase phase;

        private Integer attachmentCount;

        private Integer transferredCount;

        private Integer failedCount;

        private Integer abandonedCount;

        private Long totalBytes;

        private Long transferredBytes;

        private Integer rewriteItemCount;

        private Integer rewrittenCount;

        private Integer failedRewriteItemCount;

        /** Items currently uploading/uploaded/verifying (derived from items). */
        private Integer inFlightCount;

        /** Rewrite items currently in {@code ROLLBACK_CONFLICT} (derived). */
        private Integer rollbackConflictCount;

        /** Rewrite items excluded by an operator (derived). */
        private Integer excludedRewriteCount;

        /** Counts of items by {@code oldAttachmentCleanupState} (derived). */
        private Map<String, Integer> oldAttachmentCleanupSummary;

        /** Counts of transferred items by {@code targetCleanupState} (derived). */
        private Map<String, Integer> targetCleanupSummary;

        /**
         * Version of the derived counters/cleanup summary rules used when this
         * status was last computed from items ({@code null} on legacy statuses).
         */
        private Integer derivedSchemaVersion;

        /** Post-transfer decision: whether to rewrite old link references. */
        private Boolean rewriteReferences;

        private String rewriteDecidedBy;

        private Instant rewriteDecidedAt;

        private PolicyRecheck policyRecheck;

        private OldAttachmentDisposition oldAttachmentDisposition;

        private NewAttachmentDisposition newAttachmentDisposition;

        private List<RewriteMappingEntry> rewriteMapping;

        private HealthCheckResult lastHealthCheck;

        private List<RollbackWarning> rollbackWarnings;

        private Boolean pauseRequested;

        private Instant pausedAt;

        private String pausedBy;

        private String confirmedBy;

        private Instant confirmedAt;

        private String rollbackStartedBy;

        private Instant rollbackStartedAt;

        private String rollbackDispositionBy;

        private Instant rollbackDispositionAt;

        private String abortedBy;

        private Instant abortedAt;

        private String abortReason;

        private JobPhase abortedFromPhase;

        private String cancelledBy;

        private Instant cancelledAt;

        private JobPhase cancelledFromPhase;

        private Instant startedAt;

        private Instant finishedAt;

        private Instant lastProgressAt;

        private ErrorInfo error;
    }
}
