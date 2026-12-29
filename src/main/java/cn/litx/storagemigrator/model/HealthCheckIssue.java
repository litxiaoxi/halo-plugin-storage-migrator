package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One health check failure or unverifiable issue.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class HealthCheckIssue {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String itemName;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String attachmentName;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private HealthCheckCode code;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private String reason;
}
