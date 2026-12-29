package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/rollback-disposition}.
 */
@Data
public class RollbackDispositionRequest {

    /** {@code KEEP_NEW} or {@code DELETE_NEW}; kept raw for contract 422 mapping. */
    private String newAttachmentDisposition;
}
