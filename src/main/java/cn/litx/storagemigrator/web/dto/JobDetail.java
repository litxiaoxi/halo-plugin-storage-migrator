package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.RollbackWarning;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * Full job detail view. Extends {@link JobSummary} with review, audit and item
 * information.
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class JobDetail extends JobSummary {

    private JobOptions options;

    private PolicyRecheck policyRecheck;

    private TargetPolicySnapshot targetPolicySnapshot;

    private String pausedAt;

    private String pausedBy;

    private String rewriteDecidedBy;

    private String rewriteDecidedAt;

    private String confirmedBy;

    private String confirmedAt;

    private String rollbackStartedBy;

    private String rollbackStartedAt;

    private String rollbackDispositionBy;

    private String rollbackDispositionAt;

    private List<RollbackWarning> rollbackWarnings;

    private String abortedBy;

    private String abortedAt;

    private String abortReason;

    private JobPhase abortedFromPhase;

    private String cancelledBy;

    private String cancelledAt;

    private JobPhase cancelledFromPhase;

    private ErrorInfo error;

    private HealthCheckResult lastHealthCheck;

    /** Count of rewrite items currently in {@code ROLLBACK_CONFLICT}. */
    private int rollbackConflictCount;

    /** Count of items currently uploading/uploaded/verifying. */
    private int inFlightCount;

    /** Count of rewrite items excluded by an operator. */
    private int excludedRewriteCount;

    /** Counts of items by {@code oldAttachmentCleanupState}. */
    private Map<String, Integer> oldAttachmentCleanupSummary;

    /**
     * Counts of items by {@code targetCleanupState}: every transferred item
     * plus failed/abandoned items that still carry a retryable or retained
     * residual cleanup state.
     */
    private Map<String, Integer> targetCleanupSummary;

    private List<ItemDetail> items;

    private List<RewriteItemDetail> rewriteItems;

    private List<SameLineageLiveAttachmentView> sameLineageLiveAttachments;

    private LockInfo activeLock;
}
