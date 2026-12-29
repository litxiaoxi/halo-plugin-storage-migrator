package cn.litx.storagemigrator.web.dto;

import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.support.Times;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Sanitized view of the global singleton lock.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LockInfo {

    private String activeJobName;

    private LockPurpose purpose;

    private String createdAt;

    private String createdBy;

    private String lastHeartbeatAt;

    public static LockInfo from(MigrationLock lock) {
        if (lock == null) {
            return null;
        }
        var spec = lock.getSpec();
        if (spec == null) {
            return new LockInfo();
        }
        return new LockInfo(
            spec.getActiveJobName(),
            spec.getPurpose(),
            Times.format(spec.getCreatedAt()),
            spec.getCreatedBy(),
            Times.format(spec.getLastHeartbeatAt()));
    }
}
