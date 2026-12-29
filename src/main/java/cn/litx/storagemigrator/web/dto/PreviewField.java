package cn.litx.storagemigrator.web.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hit field path and estimated replacements of a record.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PreviewField {

    private String path;

    private List<String> attachmentNames;

    private int estimatedReplacements;
}
