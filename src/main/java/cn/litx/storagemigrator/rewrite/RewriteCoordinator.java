package cn.litx.storagemigrator.rewrite;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Single-JVM coordination for in-flight record rewrites. Rollback and
 * force-abort set the stop flag and wait a bounded time for in-flight record
 * updates to settle; uncommitted updates are discarded. The per-job gate makes
 * "check stop flag and register an in-flight rewrite" atomic with respect to
 * "set stop flag and inspect in-flight rewrites".
 */
@Service
public class RewriteCoordinator {

    public static final Duration DEFAULT_AWAIT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(50);

    /** Process-wide so duplicate bean instances share stop flags and in-flight state. */
    private static final ConcurrentHashMap<String, Gate> gates = new ConcurrentHashMap<>();

    private static final class Gate {

        private final Object monitor = new Object();
        private boolean stopFlag;
        private final Set<String> inFlight = new LinkedHashSet<>();
    }

    private Gate gate(String jobName) {
        return gates.computeIfAbsent(jobName, ignored -> new Gate());
    }

    /** Atomically checks the stop flag and registers an in-flight rewrite. */
    public boolean tryStart(String jobName, String rewriteItemName) {
        if (jobName == null || rewriteItemName == null) {
            return false;
        }
        var gate = gate(jobName);
        synchronized (gate.monitor) {
            if (gate.stopFlag) {
                return false;
            }
            gate.inFlight.add(rewriteItemName);
            return true;
        }
    }

    public void finish(String jobName, String rewriteItemName) {
        if (jobName == null || rewriteItemName == null) {
            return;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return;
        }
        synchronized (gate.monitor) {
            gate.inFlight.remove(rewriteItemName);
        }
    }

    /** Stops scheduling new rewrites and returns true once the flag was set. */
    public void requestStop(String jobName) {
        if (jobName == null) {
            return;
        }
        var gate = gate(jobName);
        synchronized (gate.monitor) {
            gate.stopFlag = true;
        }
    }

    public boolean isStopRequested(String jobName) {
        var gate = gates.get(jobName);
        if (gate == null) {
            return false;
        }
        synchronized (gate.monitor) {
            return gate.stopFlag;
        }
    }

    public int inFlightCount(String jobName) {
        var gate = gates.get(jobName);
        if (gate == null) {
            return 0;
        }
        synchronized (gate.monitor) {
            return gate.inFlight.size();
        }
    }

    /** Clears the stop flag and drops the gate when no rewrite is in flight. */
    public void reset(String jobName) {
        if (jobName == null) {
            return;
        }
        var gate = gates.get(jobName);
        if (gate == null) {
            return;
        }
        synchronized (gate.monitor) {
            gate.stopFlag = false;
            if (gate.inFlight.isEmpty()) {
                gates.remove(jobName, gate);
            }
        }
    }

    /** Waits until no rewrite of the job is in flight or the timeout elapses. */
    public Mono<Boolean> awaitIdle(String jobName, Duration timeout) {
        var duration = timeout == null ? DEFAULT_AWAIT_TIMEOUT : timeout;
        long deadline = System.nanoTime() + duration.toNanos();
        return awaitIdle(jobName, deadline);
    }

    private Mono<Boolean> awaitIdle(String jobName, long deadlineNanos) {
        return Mono.defer(() -> {
            if (inFlightCount(jobName) == 0) {
                return Mono.just(true);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return Mono.just(false);
            }
            return Mono.delay(POLL_INTERVAL)
                .then(Mono.defer(() -> awaitIdle(jobName, deadlineNanos)));
        });
    }
}
