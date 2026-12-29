package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Read-only estimate of the cleanup scope shown before confirmation.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class CleanupPreview {

    private List<String> estimatedDelete;

    private List<String> estimatedRetainReferenced;

    private List<String> estimatedRetainSharedObject;

    private List<String> estimatedPolicyMissing;

    private String scanScopeNote;
}
