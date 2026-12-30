package cn.litx.storagemigrator;

import cn.litx.storagemigrator.analysis.AnalysisWorker;
import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.RecoveryScheduler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * Storage migration plugin entry point. Registers the plugin-owned extension
 * models on start and unregisters them on stop. Also starts the single-instance
 * startup recovery and background patrol loop.
 */
@Slf4j
@Component
public class StorageMigratorPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final RecoveryScheduler recoveryScheduler;
    private final BackgroundTaskRegistry backgroundTasks;
    private final AnalysisWorker analysisWorker;

    public StorageMigratorPlugin(PluginContext pluginContext, SchemeManager schemeManager,
        RecoveryScheduler recoveryScheduler, BackgroundTaskRegistry backgroundTasks,
        AnalysisWorker analysisWorker) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.recoveryScheduler = recoveryScheduler;
        this.backgroundTasks = backgroundTasks;
        this.analysisWorker = analysisWorker;
    }

    @Override
    public void start() {
        registerSchemesResiliently();
        backgroundTasks.open();
        recoveryScheduler.start();
        analysisWorker.start();
        log.info("Storage migrator plugin {} v{} started", context.getName(), context.getVersion());
    }

    @Override
    public void stop() {
        // Cancel every plugin-owned background subscription before the class
        // loader goes away; in-flight runners must not outlive stop().
        analysisWorker.stop();
        backgroundTasks.close();
        recoveryScheduler.stop();
        unregisterSafely(AttachmentMigrationState.class);
        unregisterSafely(RewriteItem.class);
        unregisterSafely(MigrationItem.class);
        unregisterSafely(MigrationJob.class);
        unregisterSafely(MigrationLock.class);
        log.info("Storage migrator plugin {} v{} stopped", context.getName(), context.getVersion());
    }

    /**
     * Halo's {@code PluginReconciler} starts plugins on a single-threaded scheduler and
     * disposes (interrupts) an in-flight start task when another reconcile for the plugin
     * arrives. The leftover interrupt status makes Halo's interruptible index snapshot
     * lock fail immediately during scheme registration ({@code Interrupted index
     * lifecycle}), which leaves the plugin FAILED until toggled manually. Clear the stale
     * interrupt flag and retry registration once so a spurious cancel does not break the
     * startup.
     */
    private void registerSchemesResiliently() {
        if (Thread.interrupted()) {
            log.warn("Cleared stale interrupt left by a cancelled plugin start task");
        }
        try {
            registerSchemes();
        } catch (RuntimeException error) {
            if (!hasInterruptedCause(error)) {
                throw error;
            }
            // lockInterruptibly may leave the flag set when failing on contention; make sure
            // the retry runs on a non-interrupted thread.
            Thread.interrupted();
            log.warn("Scheme registration was interrupted by a cancelled plugin start task, "
                + "retrying once");
            registerSchemes();
        }
    }

    private static boolean hasInterruptedCause(Throwable error) {
        for (var current = error; current != null; current = current.getCause()) {
            if (current instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    private void registerSchemes() {
        schemeManager.register(MigrationLock.class);
        schemeManager.register(MigrationJob.class, specs -> {
            specs.add(IndexSpecs.<MigrationJob, String>single("spec.sourcePolicyName", String.class)
                .indexFunc(job -> job.getSpec() == null ? null : job.getSpec().getSourcePolicyName())
                .nullable(true).build());
            specs.add(IndexSpecs.<MigrationJob, String>single("spec.targetPolicyName", String.class)
                .indexFunc(job -> job.getSpec() == null ? null : job.getSpec().getTargetPolicyName())
                .nullable(true).build());
        });
        schemeManager.register(MigrationItem.class, specs -> {
            specs.add(IndexSpecs.<MigrationItem, String>single("spec.jobName", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getJobName())
                .nullable(true).build());
            specs.add(IndexSpecs.<MigrationItem, String>single("spec.attachmentName", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getAttachmentName())
                .nullable(true).build());
            specs.add(IndexSpecs.<MigrationItem, String>single("spec.sourcePolicyName", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getSourcePolicyName())
                .nullable(true).build());
            specs.add(IndexSpecs.<MigrationItem, String>single("spec.targetPolicyName", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getTargetPolicyName())
                .nullable(true).build());
            specs.add(IndexSpecs.<MigrationItem, String>single("status.uploadState", String.class)
                .indexFunc(item -> item.getStatus() == null
                    || item.getStatus().getUploadState() == null
                    ? null : item.getStatus().getUploadState().name())
                .nullable(true).build());
        });
        schemeManager.register(RewriteItem.class, specs -> {
            specs.add(IndexSpecs.<RewriteItem, String>single("spec.jobName", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getJobName())
                .nullable(true).build());
            specs.add(IndexSpecs.<RewriteItem, String>single("spec.kind", String.class)
                .indexFunc(item -> item.getSpec() == null ? null : item.getSpec().getKind())
                .nullable(true).build());
            specs.add(IndexSpecs.<RewriteItem, String>single("status.state", String.class)
                .indexFunc(item -> item.getStatus() == null
                    || item.getStatus().getState() == null
                    ? null : item.getStatus().getState().name())
                .nullable(true).build());
        });
        schemeManager.register(AttachmentMigrationState.class, specs ->
            specs.add(IndexSpecs.<AttachmentMigrationState, String>single("spec.lineage", String.class)
                .indexFunc(state -> state.getSpec() == null ? null : state.getSpec().getLineage())
                .nullable(true).build()));
    }

    private void unregisterSafely(Class<? extends Extension> type) {
        try {
            schemeManager.unregister(Scheme.buildFromType(type));
        } catch (RuntimeException error) {
            log.warn("Failed to unregister scheme {} during plugin stop", type.getSimpleName(), error);
        }
    }
}
