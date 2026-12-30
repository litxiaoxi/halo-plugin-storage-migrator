package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.Data;

/**
 * Request body for on-demand reference statistics of specific attachments.
 */
@Data
public class AttachmentReferenceStatsRequest {

    private List<String> attachmentNames;

    /** Skips the result cache and rescans records for fresh statistics. */
    private boolean refresh;
}
