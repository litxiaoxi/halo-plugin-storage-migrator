package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Read-only reference statistics of an attachment.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ReferenceStats {

    private int referencedRecordCount;

    private List<ModelRecordCount> byModel;
}
