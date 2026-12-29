package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/rewrite-decision}.
 */
@Data
public class RewriteDecisionRequest {

    /** Whether to rewrite old link references; required, no default. */
    private Boolean rewriteReferences;
}
