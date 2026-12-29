package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.ForceFinalizeTarget;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import java.util.Map;
import lombok.Data;

/**
 * Detail view of one migration item (one old attachment).
 */
@Data
public class ItemDetail {

    private String name;

    private String attachmentName;

    private String sourcePolicyName;

    private String targetPolicyName;

    private UploadState uploadState;

    private Long bytesTransferred;

    private Long totalBytes;

    private String newAttachmentName;

    private String newPermalink;

    private Map<String, String> newThumbnails;

    private VerifyStatus verifyStatus;

    private String verifyError;

    private SourceSnapshot sourceSnapshot;

    private SourceCheck sourceCheck;

    private TargetCleanupState targetCleanupState;

    private String targetCleanupError;

    private OldAttachmentCleanupState oldAttachmentCleanupState;

    private String oldAttachmentCleanupError;

    private String abandonedBy;

    private String abandonedAt;

    private String forceFinalizedBy;

    private String forceFinalizedAt;

    private String forceFinalizeReason;

    private ForceFinalizeTarget forceFinalizeTarget;

    private ErrorInfo error;
}
