package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.model.PrecheckResult;
import cn.litx.storagemigrator.policy.PrecheckReason;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Compatibility precheck result of one attachment.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckItem {

    private String attachmentName;

    private String displayName;

    private PrecheckResult result;

    private List<PrecheckReason> reasons;
}
