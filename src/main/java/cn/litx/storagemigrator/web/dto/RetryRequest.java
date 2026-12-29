package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/retry}. Both fields are optional
 * and mutually exclusive; omitting both retries all retryable failed items of
 * the current phase.
 */
@Data
public class RetryRequest {

    private String itemName;

    private String rewriteItemName;
}
