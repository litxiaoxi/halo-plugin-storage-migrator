package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.RollbackWarning;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response of {@code GET /jobs/{name}/rollback-warnings} (api.md §2.12).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RollbackWarningsResult {

    private String checkedAt;

    private List<RollbackWarning> warnings;

    private List<RollbackSourceCheckView> sourceChecks;
}
