package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/force-abort}: administrator
 * emergency action requiring {@code confirm=true} and a non-empty reason.
 */
@Data
public class ForceAbortRequest {

    private Boolean confirm;

    private String reason;
}
