package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of
 * {@code POST /jobs/{name}/cleanup-items/{itemName}/force-finalize}.
 */
@Data
public class ForceFinalizeRequest {

    private Boolean confirm;

    private String reason;

    private String target;
}
