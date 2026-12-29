package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Rollback conflict details of a rewrite item.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RewriteConflictView {

    private List<RewriteConflictFieldView> fields;
}
