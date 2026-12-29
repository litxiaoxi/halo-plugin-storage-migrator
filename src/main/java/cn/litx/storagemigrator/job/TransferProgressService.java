package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.model.UploadState;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * Registry of per-job in-memory progress trackers. One tracker exists while a
 * job is in the transfer stage (RUNNING/PAUSED); it is closed when the job
 * leaves the transfer stage, reaches a terminal phase or cancellation is
 * accepted. Missing trackers are tolerated: instrumentation becomes a no-op.
 */
@Service
public class TransferProgressService {

    /** Process-wide so duplicate bean instances observe the same trackers. */
    private static final ConcurrentHashMap<String, TransferProgressTracker> trackers =
        new ConcurrentHashMap<>();

    /** Opens (or reuses) the job's tracker and seeds missing items. */
    public TransferProgressTracker open(String jobName, List<MigrationItem> items) {
        if (jobName == null) {
            return null;
        }
        var tracker = trackers.computeIfAbsent(jobName, TransferProgressTracker::new);
        tracker.seed(items);
        return tracker;
    }

    public Optional<TransferProgressTracker> find(String jobName) {
        if (jobName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(trackers.get(jobName));
    }

    public boolean isTracked(String jobName) {
        return jobName != null && trackers.containsKey(jobName);
    }

    public void close(String jobName) {
        if (jobName != null) {
            trackers.remove(jobName);
        }
    }

    public void itemStarted(String jobName, String itemName, Long totalBytes) {
        var tracker = trackers.get(jobName);
        if (tracker != null) {
            tracker.itemStarted(itemName, totalBytes);
        }
    }

    public void itemState(String jobName, String itemName, UploadState state) {
        var tracker = trackers.get(jobName);
        if (tracker != null) {
            tracker.itemState(itemName, state);
        }
    }

    public void resetItem(String jobName, String itemName, Long totalBytes) {
        var tracker = trackers.get(jobName);
        if (tracker != null) {
            tracker.resetItem(itemName, totalBytes);
        }
    }

    public Flux<DataBuffer> countBytes(String jobName, String itemName,
        Flux<DataBuffer> source) {
        var tracker = trackers.get(jobName);
        if (tracker == null) {
            return source;
        }
        return tracker.countBytes(itemName, source);
    }

    public void finishItem(String jobName, String itemName, UploadState state,
        Long bytesTransferred, Long totalBytes) {
        var tracker = trackers.get(jobName);
        if (tracker != null) {
            tracker.finishItem(itemName, state, bytesTransferred, totalBytes);
        }
    }

    public void resetSpeedWindow(String jobName) {
        var tracker = trackers.get(jobName);
        if (tracker != null) {
            tracker.resetSpeedWindow();
        }
    }

    public int inFlightCount(String jobName) {
        var tracker = trackers.get(jobName);
        return tracker == null ? 0 : tracker.inFlightCount();
    }

    public Long currentBytes(String jobName, String itemName) {
        var tracker = trackers.get(jobName);
        return tracker == null ? null : tracker.currentBytes(itemName);
    }
}
