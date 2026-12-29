package cn.litx.storagemigrator.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Incompatible attachment entry in {@code migration.precheck.incompatible}
 * error details.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckFailureItem {

    private String attachmentName;

    private String reasonCode;

    private String reason;
}
