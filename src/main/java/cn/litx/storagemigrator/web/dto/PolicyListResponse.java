package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.policy.PolicySummary;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response of {@code GET /policies}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PolicyListResponse {

    private List<PolicySummary> items;
}
