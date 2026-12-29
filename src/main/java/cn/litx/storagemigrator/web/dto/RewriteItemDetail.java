package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.RewriteItemState;
import java.util.List;
import lombok.Data;

/**
 * Detail view of a rewrite item.
 */
@Data
public class RewriteItemDetail {

    private String name;

    private RecordRef record;

    private String displayLabel;

    private String permalink;

    private List<String> affectedAttachmentNames;

    private RewriteItemState state;

    private Integer replacedCount;

    private List<RewriteFieldView> fields;

    private Long recordVersion;

    private RewriteConflictView conflict;

    private ErrorInfo error;
}
