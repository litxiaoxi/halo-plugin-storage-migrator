package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.Data;

/**
 * Request body of {@code POST /jobs}.
 */
@Data
public class JobCreateRequest {

    private String sourcePolicyName;

    private String targetPolicyName;

    private List<String> attachmentNames;

    private JobOptions options;

    /** Captured only to reject creation-time disposition selection. */
    private Object oldAttachmentDisposition;

    private Object newAttachmentDisposition;
}
