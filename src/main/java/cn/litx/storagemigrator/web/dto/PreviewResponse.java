package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response body of {@code POST /preview}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PreviewResponse {

    private String computedAt;

    private boolean rewriteReferences;

    private PreviewSummary summary;

    private List<PreviewRecord> records;

    private List<AttachmentImpact> attachments;

    private List<SameLineageLiveAttachmentView> sameLineageLiveAttachments;

    private List<ScanErrorView> scanErrors;
}
