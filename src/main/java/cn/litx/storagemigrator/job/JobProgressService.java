package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ProgressSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Read-only progress query. Serves {@code GET /jobs/{name}/progress}: returns
 * the in-memory snapshot when the job is in the transfer stage and a tracker
 * exists, otherwise a snapshot built from persisted item checkpoints with
 * {@code available=false}. Never writes extensions or triggers recovery.
 */
@Service
@RequiredArgsConstructor
public class JobProgressService {

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final TransferProgressService progressService;

    public Mono<ProgressSnapshot> progress(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var status = job.getStatus();
                var phase = status == null ? null : status.getPhase();
                boolean pauseRequested = status != null
                    && Boolean.TRUE.equals(status.getPauseRequested());
                var now = Times.now();
                boolean trackable = phase == JobPhase.RUNNING || phase == JobPhase.PAUSED;
                var tracker = trackable ? progressService.find(jobName).orElse(null) : null;
                if (tracker != null) {
                    return Mono.just(tracker.snapshot(phase, pauseRequested, now));
                }
                return extensionOps.listItems(jobName)
                    .map(items -> persistedSnapshot(phase, pauseRequested, items, now));
            });
    }

    private static ProgressSnapshot persistedSnapshot(JobPhase phase, boolean pauseRequested,
        List<MigrationItem> items, Instant now) {
        var list = items == null ? List.<MigrationItem>of() : items;
        int total = list.size();
        int succeeded = 0;
        int failed = 0;
        int abandoned = 0;
        long totalBytes = 0L;
        boolean totalKnown = false;
        long transferredBytes = 0L;
        for (var item : list) {
            var state = JobStatusCalculator.stateOf(item);
            switch (state) {
                case TRANSFERRED -> succeeded++;
                case FAILED -> failed++;
                case ABANDONED -> abandoned++;
                default -> {
                    // Pending or leftover in-flight states are not counted as
                    // in-progress because no live collector exists.
                }
            }
            var known = JobStatusCalculator.knownTotalBytes(item);
            if (known != null) {
                totalBytes += known;
                totalKnown = true;
            }
            var status = item.getStatus();
            if (status != null && status.getBytesTransferred() != null
                && status.getBytesTransferred() > 0) {
                transferredBytes += status.getBytesTransferred();
            }
        }
        int completed = succeeded + failed + abandoned;
        var snapshot = new ProgressSnapshot();
        snapshot.setAvailable(false);
        snapshot.setPhase(phase);
        snapshot.setPaused(phase == JobPhase.PAUSED);
        snapshot.setPauseRequested(pauseRequested);
        snapshot.setComputedAt(Times.format(now));
        var counts = new ProgressSnapshot.ItemCounts();
        counts.setTotal(total);
        counts.setCompleted(completed);
        counts.setSucceeded(succeeded);
        counts.setFailed(failed);
        counts.setAbandoned(abandoned);
        counts.setInProgress(0);
        snapshot.setItems(counts);
        var bytes = new ProgressSnapshot.Bytes();
        bytes.setTotalBytes(totalKnown ? totalBytes : null);
        bytes.setTransferredBytes(transferredBytes);
        if (totalKnown && totalBytes > 0) {
            bytes.setPercent(Math.min(100.0,
                Math.round(transferredBytes * 1000.0 / totalBytes) / 10.0));
            bytes.setPercentBasis("BYTES");
        } else {
            bytes.setPercent(total == 0 ? 0.0
                : Math.round(completed * 1000.0 / total) / 10.0);
            bytes.setPercentBasis("ITEMS");
        }
        snapshot.setBytes(bytes);
        snapshot.setSpeedBytesPerSecond(0L);
        snapshot.setActiveItems(new ArrayList<>());
        return snapshot;
    }
}
