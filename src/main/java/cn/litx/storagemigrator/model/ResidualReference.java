package cn.litx.storagemigrator.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Record that still references old attachment URLs during the health check.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@NoArgsConstructor
@AllArgsConstructor
public class ResidualReference {

    private RecordRef record;

    private String displayLabel;

    private List<String> fields;
}
