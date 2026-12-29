package cn.litx.storagemigrator.testsupport;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import reactor.core.Disposable;

/**
 * Clears the plugin's process-wide coordination state before every test.
 *
 * <p>Runners and coordinators keep their state in static JVM-wide fields so
 * multiple plugin bean instances in the same process share it. Tests create
 * fresh service instances per method, so stale state from a previous test
 * method must not leak into the next one.</p>
 */
public class ProcessStateResetExtension implements BeforeEachCallback {

    private static final String[] STATIC_COLLECTION_FIELDS = {
        "cn.litx.storagemigrator.job.JobPauseCoordinator#gates",
        "cn.litx.storagemigrator.job.JobPauseCoordinator#requesters",
        "cn.litx.storagemigrator.job.TransferRunner#activeRuns",
        "cn.litx.storagemigrator.job.CancellationRunner#activeRuns",
        "cn.litx.storagemigrator.job.CleanupRetryRunner#activeRuns",
        "cn.litx.storagemigrator.job.CleanupRetryRegistry#activeJobs",
        "cn.litx.storagemigrator.job.TransferProgressService#trackers",
        "cn.litx.storagemigrator.rewrite.RewriteCoordinator#gates",
        "cn.litx.storagemigrator.rewrite.RewriteRunner#activeRuns",
        "cn.litx.storagemigrator.rollback.RollbackRunner#activeRuns",
        "cn.litx.storagemigrator.confirm.CleaningRunner#activeRuns",
    };

    @Override
    public void beforeEach(ExtensionContext context) {
        for (var entry : STATIC_COLLECTION_FIELDS) {
            clearCollection(entry);
        }
        clearAtomicBoolean(
            "cn.litx.storagemigrator.job.RecoveryScheduler#running");
        disposePatrolLoop();
    }

    private static void clearCollection(String entry) {
        var parts = entry.split("#", 2);
        try {
            var field = declaredField(parts[0], parts[1]);
            var value = field.get(null);
            if (value instanceof Map<?, ?> map) {
                map.clear();
            } else if (value instanceof Collection<?> collection) {
                collection.clear();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // A missing or renamed field must not break unrelated tests.
        }
    }

    private static void clearAtomicBoolean(String entry) {
        var parts = entry.split("#", 2);
        try {
            var field = declaredField(parts[0], parts[1]);
            if (field.get(null) instanceof AtomicBoolean flag) {
                flag.set(false);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // A missing or renamed field must not break unrelated tests.
        }
    }

    private static void disposePatrolLoop() {
        try {
            var field = declaredField("cn.litx.storagemigrator.job.RecoveryScheduler",
                "patrolLoop");
            if (field.get(null) instanceof Disposable disposable) {
                disposable.dispose();
            }
            field.set(null, null);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // A missing or renamed field must not break unrelated tests.
        }
    }

    private static Field declaredField(String className, String fieldName)
        throws ReflectiveOperationException {
        var field = Class.forName(className).getDeclaredField(fieldName);
        field.setAccessible(true);
        return field;
    }
}
