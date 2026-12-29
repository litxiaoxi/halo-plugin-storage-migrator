package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Persisted marker of the target policy recheck executed before transfer.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PolicyRecheck {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private PolicyRecheckState state;

    private Instant checkedAt;

    private Long policyVersion;

    private Long configMapVersion;

    private List<Failure> failures;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Failure {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String attachmentName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String reason;
    }
}
