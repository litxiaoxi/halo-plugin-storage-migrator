package cn.litx.storagemigrator.extension;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.LockPurpose;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * Global singleton lock. The fixed metadata.name {@code migration-lock}
 * provides atomic mutual exclusion through extension name uniqueness.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = MigrationConstants.API_GROUP,
    version = MigrationConstants.API_VERSION,
    kind = "MigrationLock",
    plural = "migrationlocks",
    singular = "migrationlock")
public class MigrationLock extends AbstractExtension {

    public static final String KIND = "MigrationLock";

    private Spec spec;

    public Spec ensureSpec() {
        if (spec == null) {
            spec = new Spec();
        }
        return spec;
    }

    @Data
    @Schema(name = "MigrationLockSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String activeJobName;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private LockPurpose purpose;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private Instant createdAt;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        private String createdBy;

        /** Refreshed periodically by the cleanup loop of CLEANUP_RETRY locks. */
        private Instant lastHeartbeatAt;
    }
}
