package cn.litx.storagemigrator.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Attachment group option for filtering attachments.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AttachmentGroupSummary {

    private String name;
    private String displayName;
}
