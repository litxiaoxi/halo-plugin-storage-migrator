package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/rewrite-items/{rewriteItemName}/rollback}.
 */
@Data
public class RewriteItemRollbackRequest {

    /** Optional {@code OVERWRITE} or {@code SKIP} conflict action. */
    private String conflictAction;
}
