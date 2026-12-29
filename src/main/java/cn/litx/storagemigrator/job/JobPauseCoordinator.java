package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Single-JVM coordination between pause/stop requests, the transfer scheduler
 * and in-flight uploads. The per-job gate makes "check pause/stop flag and
 * mark an item in-flight" atomic with respect to "set pause/stop flag and
 * inspect in-flight uploads", so a pause or cancellation request never races
 * with the scheduler starting one more item.
 *
 * <p>Every upload started through {@link #tryStartItem} is registered with a
 * cancellation signal. {@link #markStopRequested} atomically blocks new
 * schedules and signals all in-flight uploads to abort; the signal never
 * affects verification or cleanup stages.
 */
@Service
public class JobPauseCoordinator {

    /**
     * Process-wide state. Halo can host more than one bean instance (for
     * example after a failed/retried plugin start leaves a previous context
     * alive), so coordination state must be shared per JVM rather than per
     * bean instance.
     */
    private static final ConcurrentHashMap<String, Gate> gates = new ConcurrentHashMap<>();

    private static final ConcurrentHashMap<String, String> requesters = new ConcurrentHashMap<>();

    private static final class Gate {

        private final Object monitor = new Object();

        private boolean pauseFlag;

        private boolean stopFlag;

        private final Map<String, InFlightUpload> inFlight = new LinkedHashMap<>();
    }

    private static final class InFlightUpload {

        private final String itemName;

        private final Sinks.Empty<Void> cancelSink = Sinks.empty();

        private InFlightUpload(String itemName) {
            this.itemName = itemName;
        }
    }

    /** Raised into the source stream when a job cancellation aborts an upload. */
    public static final class UploadAbortedException extends RuntimeException {

        public UploadAbortedException() {
            super("upload aborted by job cancellation");
        }
    }

    private Gate gate(String jobName) {
        return gates.computeIfAbsent(jobName, key -> new Gate());
    }

    public void markPauseRequested(String jobName, String operator) {
        if (jobName == null) {
            return;
        }
        var gate = gate(jobName);
        synchronized (gate.monitor) {
            gate.pauseFlag = true;
        }
        if (Texts.isNotBlank(operator)) {
            requesters.put(jobName, operator);
        }
    }

    public void clearPauseRequested(String jobName) {
        if (jobName == null) {
            return;
        }
        var gate = gates.get(jobName);
        if (gate != null) {
            synchronized (gate.monitor) {
                gate.pauseFlag = false;
            }
        }
        requesters.remove(jobName);
    }

    public boolean isPauseRequested(String jobName) {
        if (jobName == null) {
            return false;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return false;
        }
        synchronized (gate.monitor) {
            return gate.pauseFlag;
        }
    }

    /** Operator who requested the current pause, if known in this process. */
    public String requestedBy(String jobName) {
        return jobName == null ? null : requesters.get(jobName);
    }

    /**
     * Stops the scheduler and signals every in-flight upload of the job to
     * abort. Pause state is cleared because cancellation supersedes pause.
     */
    public void markStopRequested(String jobName) {
        if (jobName == null) {
            return;
        }
        var gate = gate(jobName);
        List<InFlightUpload> handles;
        synchronized (gate.monitor) {
            gate.stopFlag = true;
            gate.pauseFlag = false;
            handles = new ArrayList<>(gate.inFlight.values());
        }
        requesters.remove(jobName);
        handles.forEach(handle -> handle.cancelSink.tryEmitEmpty());
    }

    public boolean isStopRequested(String jobName) {
        if (jobName == null) {
            return false;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return false;
        }
        synchronized (gate.monitor) {
            return gate.stopFlag;
        }
    }

    /**
     * Atomically checks the pause/stop flags and, when allowed, registers the
     * item as an in-flight upload and marks it started in the progress tracker.
     *
     * @return true when the scheduler may start the item
     */
    public boolean tryStartItem(String jobName, String itemName, Long totalBytes,
        TransferProgressService progressService) {
        var gate = gate(jobName);
        synchronized (gate.monitor) {
            if (gate.pauseFlag || gate.stopFlag) {
                return false;
            }
            if (gate.inFlight.containsKey(itemName)) {
                // The item is already being processed by a live upload in this
                // JVM; never run two concurrent pipelines for one item.
                return false;
            }
            gate.inFlight.put(itemName, new InFlightUpload(itemName));
            progressService.itemStarted(jobName, itemName, totalBytes);
            return true;
        }
    }

    /** Removes the item from the in-flight upload registry. */
    public void finishItem(String jobName, String itemName) {
        if (jobName == null || itemName == null) {
            return;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return;
        }
        synchronized (gate.monitor) {
            gate.inFlight.remove(itemName);
        }
    }

    /** Whether the given item has a registered in-process upload. */
    public boolean isInFlight(String jobName, String itemName) {
        if (jobName == null || itemName == null) {
            return false;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return false;
        }
        synchronized (gate.monitor) {
            return gate.inFlight.containsKey(itemName);
        }
    }

    /** Names of items currently registered as in-process uploads. */
    public Set<String> inFlightItemNames(String jobName) {
        if (jobName == null) {
            return Set.of();
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return Set.of();
        }
        synchronized (gate.monitor) {
            return new LinkedHashSet<>(gate.inFlight.keySet());
        }
    }

    /**
     * Cancellation signal for an in-flight upload. It emits an error when the
     * job is stopped, both for already-registered uploads and late subscribers
     * after the stop request. Without a registered upload it never emits.
     */
    public Mono<Void> cancelSignal(String jobName, String itemName) {
        if (jobName == null) {
            return Mono.never();
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return Mono.never();
        }
        Sinks.Empty<Void> sink;
        synchronized (gate.monitor) {
            if (gate.stopFlag) {
                return Mono.error(new UploadAbortedException());
            }
            var handle = gate.inFlight.get(itemName);
            if (handle == null) {
                return Mono.never();
            }
            sink = handle.cancelSink;
        }
        return sink.asMono().then(Mono.error(new UploadAbortedException()));
    }

    /** Runs an action under the job's gate monitor. */
    public <T> T withGate(String jobName, Supplier<T> action) {
        var gate = gate(jobName);
        synchronized (gate.monitor) {
            return action.get();
        }
    }

    /** Forgets all in-memory pause/stop/in-flight state of a finished job. */
    public void remove(String jobName) {
        if (jobName == null) {
            return;
        }
        gates.remove(jobName);
        requesters.remove(jobName);
    }
}
