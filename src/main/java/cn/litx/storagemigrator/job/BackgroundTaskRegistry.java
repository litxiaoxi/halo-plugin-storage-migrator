package cn.litx.storagemigrator.job;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;

/**
 * Tracks plugin-owned background subscriptions so they are cancelled when the
 * plugin stops or is reloaded. Job runners create long-lived reactive loops
 * outside the HTTP request lifecycle; Halo requires such subscriptions to be
 * released in {@code BasePlugin#stop()} and to be safely recreated on start.
 */
@Slf4j
@Component
public class BackgroundTaskRegistry {

    private final Set<Disposable> tasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Allows registering background tasks; called on plugin start. */
    public void open() {
        closed.set(false);
    }

    /** Whether the plugin has stopped and new background tasks are rejected. */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Registers a subscription for cancellation on {@link #close()}. A task
     * that completes before registration, or arrives after close, is disposed
     * immediately and tracked only when it is still active.
     */
    public void track(Disposable task) {
        if (task == null || task.isDisposed()) {
            return;
        }
        if (closed.get()) {
            task.dispose();
            return;
        }
        tasks.add(task);
        // Re-check after adding: the task may have completed (untracked itself)
        // or the registry may have closed between the checks above and the add.
        if (task.isDisposed() || closed.get()) {
            if (tasks.remove(task)) {
                task.dispose();
            }
        }
    }

    /** Removes a completed subscription from the active set. */
    public void untrack(Disposable task) {
        if (task != null) {
            tasks.remove(task);
        }
    }

    /**
     * Rejects new tasks and cancels every tracked subscription. Idempotent and
     * safe to call during plugin shutdown.
     */
    public void close() {
        closed.set(true);
        var snapshot = new ArrayList<>(tasks);
        tasks.clear();
        for (var task : snapshot) {
            try {
                task.dispose();
            } catch (RuntimeException error) {
                log.warn("Failed to dispose background task: {}",
                    error.getClass().getSimpleName());
            }
        }
    }

    /** Number of currently tracked subscriptions; intended for tests. */
    int activeCount() {
        return tasks.size();
    }
}
