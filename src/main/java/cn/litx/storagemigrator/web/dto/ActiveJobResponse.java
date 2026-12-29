package cn.litx.storagemigrator.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response body of {@code GET /active-job}. When {@code active=false} the
 * {@code lock} and {@code job} fields are omitted.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ActiveJobResponse {

    private boolean active;

    private LockInfo lock;

    private JobSummary job;

    public static ActiveJobResponse inactive() {
        return new ActiveJobResponse(false, null, null);
    }
}
