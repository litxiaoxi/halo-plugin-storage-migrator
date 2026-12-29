package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import lombok.Data;

/**
 * Summary view of a migration job, shared by {@code GET /jobs},
 * {@code GET /active-job} and as the base of {@code JobDetail}.
 */
@Data
public class JobSummary {

    private String name;

    private JobPhase phase;

    private String sourcePolicyName;

    private String targetPolicyName;

    /** {@code null} while the post-transfer rewrite decision is pending. */
    private Boolean rewriteReferences;

    private boolean pauseRequested;

    private int attachmentCount;

    private int transferredCount;

    private int failedCount;

    private int abandonedCount;

    private int rewriteItemCount;

    private int rewrittenCount;

    private int failedRewriteItemCount;

    private Long totalBytes;

    private Long transferredBytes;

    private OldAttachmentDisposition oldAttachmentDisposition;

    private NewAttachmentDisposition newAttachmentDisposition;

    private boolean hasPendingCleanup;

    private boolean hasRetainedReferenced;

    private String createdBy;

    private String creationTimestamp;

    private String startedAt;

    private String finishedAt;

    private String lastProgressAt;
}
