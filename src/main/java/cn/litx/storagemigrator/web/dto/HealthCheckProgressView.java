package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/**
 * Live progress of the confirmation health check returned by
 * {@code GET /jobs/{name}/health-check/progress}. In-memory only; the final
 * result is persisted into {@code MigrationJob.status.lastHealthCheck}.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class HealthCheckProgressView {

    private boolean available;

    private boolean running;

    private String jobName;

    /** Machine-readable {@code HealthCheckStage} name. */
    private String stage;

    /** Human-readable Chinese label of the current stage. */
    private String stageLabel;

    private int processed;

    private int total;

    /** Stage progress percentage, omitted while the stage has no known total. */
    private Double percent;

    private String startedAt;

    private String updatedAt;

    private String completedAt;

    private String error;
}
