package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Snapshot of the target policy configuration taken when the job was created.
 * Only whitelisted fields are stored; raw ConfigMap JSON is never persisted.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TargetPolicySnapshot {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String configMapName;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Long configMapVersion;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Long policyVersion;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private PolicyConstraints parsedConstraints;
}
