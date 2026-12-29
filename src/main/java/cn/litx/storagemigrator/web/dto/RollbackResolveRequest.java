package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/rollback-resolve}.
 */
@Data
public class RollbackResolveRequest {

    private String rewriteItemName;

    /** {@code OVERWRITE} or {@code SKIP}; kept raw for contract 422 mapping. */
    private String action;
}
