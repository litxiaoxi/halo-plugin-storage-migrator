package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Reference impact of one selected old attachment.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AttachmentImpact {

    private String attachmentName;

    private String displayName;

    private int referencedRecordCount;

    private List<ModelRecordCount> byModel;

    private boolean noReference;
}
