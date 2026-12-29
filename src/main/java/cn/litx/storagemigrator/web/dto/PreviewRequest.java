package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.Data;

/**
 * Request body of {@code POST /preview}.
 */
@Data
public class PreviewRequest {

    private String sourcePolicyName;

    private String targetPolicyName;

    private List<String> attachmentNames;

    private PreviewOptions options;
}
