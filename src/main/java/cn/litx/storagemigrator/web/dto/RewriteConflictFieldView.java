package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.RewriteConflictReason;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Conflicting field of a rewrite item during rollback.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RewriteConflictFieldView {

    private String path;

    private RewriteConflictReason reason;

    private String currentHash;

    private String expectedHash;
}
