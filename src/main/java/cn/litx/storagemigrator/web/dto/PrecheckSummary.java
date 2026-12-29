package cn.litx.storagemigrator.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Compatibility summary counts.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckSummary {

    private int compatible;

    private int incompatible;
}
