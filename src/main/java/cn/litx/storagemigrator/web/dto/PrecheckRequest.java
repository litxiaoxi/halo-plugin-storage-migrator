package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.Data;

/**
 * Request body of {@code POST /precheck}.
 */
@Data
public class PrecheckRequest {

    private String sourcePolicyName;

    private String targetPolicyName;

    private List<String> attachmentNames;
}
