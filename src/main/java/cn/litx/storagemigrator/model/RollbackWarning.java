package cn.litx.storagemigrator.model;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Warning produced when an old attachment is missing or changed before rollback.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RollbackWarning {

    private String itemName;

    private String attachmentName;

    private SourceCheckStatus status;

    private List<String> changedFields;
}
