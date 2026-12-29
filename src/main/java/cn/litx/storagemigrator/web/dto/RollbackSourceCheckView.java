package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.SourceCheckStatus;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Per-item old-attachment check entry of {@code GET /jobs/{name}/rollback-warnings}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RollbackSourceCheckView {

    private String itemName;

    private String attachmentName;

    private String checkedAt;

    private SourceCheckStatus status;

    private List<String> changedFields;
}
