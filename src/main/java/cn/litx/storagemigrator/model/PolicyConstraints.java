package cn.litx.storagemigrator.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Sanitized constraints parsed from a target storage policy configuration.
 * Never contains raw configuration JSON or credentials.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PolicyConstraints {

    @Schema(description = "Maximum file size in bytes")
    private Long maxFileSize;

    @Schema(description = "Allowed Halo file category names")
    private List<String> allowedFileTypes;

    @Schema(description = "Allowed file extensions, e.g. .jpg")
    private List<String> extensions;

    public boolean hasRestrictions() {
        return maxFileSize != null
            || (allowedFileTypes != null && !allowedFileTypes.isEmpty())
            || (extensions != null && !extensions.isEmpty());
    }

    public PolicyConstraints copy() {
        return new PolicyConstraints(
            maxFileSize,
            allowedFileTypes == null ? null : List.copyOf(allowedFileTypes),
            extensions == null ? null : List.copyOf(extensions));
    }
}
