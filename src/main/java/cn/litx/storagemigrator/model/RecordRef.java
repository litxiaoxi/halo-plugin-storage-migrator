package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Locator of an extension record.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RecordRef {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String group;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String version;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String kind;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;
}
