package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Same-lineage live attachment that was not selected.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SameLineageLiveAttachmentView {

    private String attachmentName;

    private String lineage;

    private String policyName;

    private String permalink;

    private String reason;
}
