package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.AttachmentMigrationStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Attachment summary returned by {@code GET /attachments}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AttachmentSummary {

    private String name;

    private String displayName;

    private String policyName;

    private String groupName;

    private String ownerName;

    private String mediaType;

    private Long size;

    private List<String> tags;

    private String permalink;

    private Map<String, String> thumbnails;

    private String creationTimestamp;

    private ReferenceStats referenceStats;

    private AttachmentMigrationStateView migrationState;

    private AttachmentMigrationStatus migrationStatus;
}
