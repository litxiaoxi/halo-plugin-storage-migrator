package cn.litx.storagemigrator.web.dto;

import lombok.Data;

/**
 * Request body of {@code POST /jobs/{name}/confirm}. The old-attachment
 * disposition has no default; conditional acknowledgement flags are required
 * only when the corresponding health check / rewrite option demands them.
 */
@Data
public class ConfirmRequest {

    private String oldAttachmentDisposition;

    private Boolean acknowledgeOldLinksWillBreak;

    private Boolean acknowledgeUnverifiableHealth;
}
