package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response of {@code GET /attachment-groups}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AttachmentGroupListResponse {

    private List<AttachmentGroupSummary> items;
}
