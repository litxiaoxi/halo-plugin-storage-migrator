package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Old attachment check result collected by health check or rollback.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class OldAttachmentChange {

    private String itemName;

    private String attachmentName;

    private SourceCheckStatus status;

    private List<String> changedFields;
}
