package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Lineage / migration overview of an attachment.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AttachmentMigrationStateView {

    private String lineage;

    private List<String> liveSameLineageAttachmentNames;

    private String latestJobName;
}
