package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/cancel}. The disposition is kept
 * as a raw string so missing or invalid values map to the contract's 422
 * {@code migration.job.dispositionRequired} instead of a decode error.
 */
@Data
public class CancelRequest {

    private String newAttachmentDisposition;
}
