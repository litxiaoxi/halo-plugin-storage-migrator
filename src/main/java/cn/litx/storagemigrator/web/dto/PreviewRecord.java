package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Affected (or risk-listed) extension record.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PreviewRecord {

    private String group;

    private String version;

    private String kind;

    private String name;

    private String displayLabel;

    private String permalink;

    private List<PreviewField> fields;
}
