package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Affected field intent/result of a rewrite item (digests only, no content).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RewriteFieldView {

    private String path;

    private Integer replacements;

    private List<String> attachmentNames;

    private String beforeHash;

    private String afterHash;
}
