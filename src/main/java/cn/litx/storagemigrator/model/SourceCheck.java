package cn.litx.storagemigrator.model;

import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Result of checking the old attachment against its snapshot.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SourceCheck {

    private Instant checkedAt;

    private SourceCheckStatus status;

    private List<String> changedFields;
}
