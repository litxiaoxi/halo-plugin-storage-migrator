package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/cleanup-retry}. All fields are
 * optional in shape; {@code includeRetainedReferenced=true} additionally
 * requires {@code confirm=true} and a non-empty {@code reason}.
 */
@Data
public class CleanupRetryRequest {

    private Boolean includeRetainedReferenced;

    private Boolean confirm;

    private String reason;
}
