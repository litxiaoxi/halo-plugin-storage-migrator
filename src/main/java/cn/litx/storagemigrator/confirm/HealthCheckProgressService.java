package cn.litx.storagemigrator.confirm;

import cn.litx.storagemigrator.model.HealthCheckStage;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.HealthCheckProgressView;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * In-memory progress registry for confirmation health checks. Only the latest
 * run per job is retained; a completed run stays queryable until the next run
 * starts so clients can distinguish running from finished checks.
 */
@Service
public class HealthCheckProgressService {

    private static final int ERROR_LIMIT = 500;

    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    /** Starts a new run for the job and makes it the current progress source. */
    public Run begin(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Run.detached();
        }
        var run = new Run(jobName, true);
        runs.put(jobName, run);
        return run;
    }

    /** Returns the latest run progress; unavailable when the job never ran one. */
    public HealthCheckProgressView snapshot(String jobName) {
        if (Texts.isBlank(jobName)) {
            return new HealthCheckProgressView();
        }
        var run = runs.get(jobName);
        return run == null ? new HealthCheckProgressView() : run.snapshot();
    }

    /** Progress handle updated by the health check pipeline. */
    public static final class Run {

        private final String jobName;
        private final boolean registered;
        private final Instant startedAt;
        private HealthCheckStage stage = HealthCheckStage.PREPARING;
        private int processed;
        private int total;
        private boolean running = true;
        private Instant updatedAt;
        private Instant completedAt;
        private String error;

        private Run(String jobName, boolean registered) {
            this.jobName = jobName;
            this.registered = registered;
            this.startedAt = Times.now();
            this.updatedAt = this.startedAt;
        }

        static Run detached() {
            return new Run(null, false);
        }

        /** Switches to a new stage with a known item total (0 means indeterminate). */
        public synchronized void startStage(HealthCheckStage next, int stageTotal) {
            if (!running || next == null) {
                return;
            }
            stage = next;
            processed = 0;
            total = Math.max(0, stageTotal);
            updatedAt = Times.now();
        }

        /** Advances the current stage counter by one item. */
        public synchronized void advance() {
            if (!running) {
                return;
            }
            progress(processed + 1);
        }

        /** Sets the current stage's processed item count. */
        public synchronized void progress(int value) {
            if (!running) {
                return;
            }
            int next = Math.max(0, value);
            processed = total > 0 ? Math.min(next, total) : next;
            updatedAt = Times.now();
        }

        public synchronized void complete() {
            if (!running) {
                return;
            }
            running = false;
            stage = HealthCheckStage.COMPLETED;
            if (total > 0) {
                processed = total;
            }
            completedAt = Times.now();
            updatedAt = completedAt;
        }

        public synchronized void fail(Throwable failure) {
            if (!running) {
                return;
            }
            running = false;
            stage = HealthCheckStage.FAILED;
            error = message(failure);
            completedAt = Times.now();
            updatedAt = completedAt;
        }

        public synchronized HealthCheckProgressView snapshot() {
            var view = new HealthCheckProgressView();
            view.setAvailable(registered);
            view.setRunning(registered && running);
            view.setJobName(jobName);
            view.setStage(stage.name());
            view.setStageLabel(stage.getLabel());
            view.setProcessed(processed);
            view.setTotal(total);
            if (total > 0) {
                view.setPercent(Math.min(100.0,
                    Math.round(processed * 1000.0 / total) / 10.0));
            }
            view.setStartedAt(Times.format(startedAt));
            view.setUpdatedAt(Times.format(updatedAt));
            view.setCompletedAt(Times.format(completedAt));
            view.setError(error);
            return view;
        }

        private static String message(Throwable failure) {
            if (failure == null) {
                return "健康校验失败";
            }
            var raw = failure.getMessage();
            var text = Texts.defaultIfBlank(raw, failure.getClass().getSimpleName());
            return text.length() > ERROR_LIMIT ? text.substring(0, ERROR_LIMIT) : text;
        }
    }
}
