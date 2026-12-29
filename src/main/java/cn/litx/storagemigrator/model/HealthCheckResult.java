package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Result of the health check executed before confirmation. Mirrors
 * {@code HealthCheckResult} in the API contract.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class HealthCheckResult {

    private Instant checkedAt;

    private boolean passed;

    private List<HealthCheckIssue> failures;

    private List<HealthCheckIssue> unverifiable;

    private List<HealthCheckWarning> warnings;

    private List<ResidualReference> residualReferences;

    private List<OldAttachmentChange> oldAttachmentChanges;

    private CleanupPreview cleanupPreview;
}
