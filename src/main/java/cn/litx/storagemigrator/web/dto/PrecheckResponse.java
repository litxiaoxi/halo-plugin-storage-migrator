package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.policy.PolicySummary;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response body of {@code POST /precheck}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckResponse {

    private String sourcePolicyName;

    private String targetPolicyName;

    private String checkedAt;

    private PolicySummary targetPolicy;

    private List<PrecheckItem> items;

    private List<SourceWarning> sourceWarnings;

    private PrecheckSummary summary;
}
