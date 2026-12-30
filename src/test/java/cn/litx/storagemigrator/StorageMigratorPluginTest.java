package cn.litx.storagemigrator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import cn.litx.storagemigrator.analysis.AnalysisWorker;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.job.RecoveryScheduler;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.PluginContext;

@SuppressWarnings("unchecked")
class StorageMigratorPluginTest {

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void startClearsStaleInterruptLeftByCancelledStartTask() {
        var context = mock(PluginContext.class);
        var schemeManager = mock(SchemeManager.class);
        var recoveryScheduler = mock(RecoveryScheduler.class);
        var backgroundTasks = mock(BackgroundTaskRegistry.class);
        var plugin = new StorageMigratorPlugin(context, schemeManager, recoveryScheduler,
            backgroundTasks, mock(AnalysisWorker.class));

        Thread.currentThread().interrupt();
        assertDoesNotThrow(plugin::start);

        assertFalse(Thread.currentThread().isInterrupted());
        verify(schemeManager).register(MigrationLock.class);
        verify(backgroundTasks).open();
        verify(recoveryScheduler).start();
    }

    @Test
    void stopCancelsBackgroundTasksBeforeUnregisteringSchemes() {
        var context = mock(PluginContext.class);
        var schemeManager = mock(SchemeManager.class);
        var recoveryScheduler = mock(RecoveryScheduler.class);
        var backgroundTasks = mock(BackgroundTaskRegistry.class);
        var plugin = new StorageMigratorPlugin(context, schemeManager, recoveryScheduler,
            backgroundTasks, mock(AnalysisWorker.class));

        plugin.stop();

        var order = org.mockito.Mockito.inOrder(backgroundTasks, recoveryScheduler, schemeManager);
        order.verify(backgroundTasks).close();
        order.verify(recoveryScheduler).stop();
        order.verify(schemeManager, times(5))
            .unregister(any(run.halo.app.extension.Scheme.class));
    }

    @Test
    void startRetriesSchemeRegistrationWhenInterruptedByIndexLifecycle() {
        var context = mock(PluginContext.class);
        var schemeManager = mock(SchemeManager.class);
        var recoveryScheduler = mock(RecoveryScheduler.class);
        var backgroundTasks = mock(BackgroundTaskRegistry.class);
        var plugin = new StorageMigratorPlugin(context, schemeManager, recoveryScheduler,
            backgroundTasks, mock(AnalysisWorker.class));

        var attempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException(
                    "Interrupted index lifecycle for /registry/storage-migrator.litx.cn/migrationlocks",
                    new InterruptedException());
            }
            return null;
        }).when(schemeManager).register(any(Class.class));

        assertDoesNotThrow(plugin::start);

        verify(schemeManager, times(2)).register(MigrationLock.class);
        verify(schemeManager).register(eq(MigrationJob.class), any());
        verify(recoveryScheduler).start();
    }

    @Test
    void startRethrowsNonInterruptSchemeRegistrationFailure() {
        var context = mock(PluginContext.class);
        var schemeManager = mock(SchemeManager.class);
        var recoveryScheduler = mock(RecoveryScheduler.class);
        var backgroundTasks = mock(BackgroundTaskRegistry.class);
        var plugin = new StorageMigratorPlugin(context, schemeManager, recoveryScheduler,
            backgroundTasks, mock(AnalysisWorker.class));

        var failure = new IllegalStateException("boom");
        doThrow(failure).when(schemeManager).register(any(Class.class));

        var thrown = assertThrows(IllegalStateException.class, plugin::start);
        assertSame(failure, thrown);
        verify(schemeManager, times(1)).register(any(Class.class));
        verify(recoveryScheduler, never()).start();
    }
}
