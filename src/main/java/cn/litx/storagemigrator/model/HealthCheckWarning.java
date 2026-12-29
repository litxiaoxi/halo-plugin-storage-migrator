package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Non-blocking health check warning. Fields not relevant to the warning kind
 * are left {@code null} and omitted during serialization.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class HealthCheckWarning {

    private HealthCheckWarningKind kind;

    private String message;

    // RESIDUAL_REFERENCE
    private RecordRef record;

    private List<String> fields;

    // OLD_ATTACHMENT_CHANGED
    private String itemName;

    private String attachmentName;

    private SourceCheckStatus status;

    private List<String> changedFields;
}
