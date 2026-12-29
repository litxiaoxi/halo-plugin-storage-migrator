package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.ProgressSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.springframework.core.io.buffer.DataBuffer;
import reactor.core.publisher.Flux;

/**
 * In-memory progress collector of one job's transfer stage. Tracks per-item
 * state, cumulative bytes and a ~2 second sliding-window speed, and produces
 * {@link ProgressSnapshot} views for {@code GET /jobs/{name}/progress}. It
 * never writes extensions; persistent checkpoints are written separately by
 * the transfer pipeline.
 */
public final class TransferProgressTracker {

    /** Width of one speed bucket (500ms, 4 buckets = ~2 second window). */
    static final long SLOT_NANOS = 500_000_000L;

    static final int SLOT_COUNT = 4;

    private static final double WINDOW_SECONDS = SLOT_NANOS * SLOT_COUNT / 1_000_000_000.0;

    private final String jobName;

    private final LongSupplier nanoClock;

    private final ConcurrentHashMap<String, ItemTracker> items = new ConcurrentHashMap<>();

    public TransferProgressTracker(String jobName) {
        this(jobName, System::nanoTime);
    }

    TransferProgressTracker(String jobName, LongSupplier nanoClock) {
        this.jobName = jobName;
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
    }

    public String jobName() {
        return jobName;
    }

    /**
     * Seeds items not yet tracked (e.g. at job start or after restart) from
     * their persisted state. Items already tracked are left untouched.
     */
    public void seed(List<MigrationItem> persistedItems) {
        if (persistedItems == null) {
            return;
        }
        for (var item : persistedItems) {
            if (item == null || item.getMetadata() == null
                || item.getMetadata().getName() == null) {
                continue;
            }
            var name = item.getMetadata().getName();
            var state = JobStatusCalculator.stateOf(item);
            var total = JobStatusCalculator.knownTotalBytes(item);
            long bytes = persistedBytes(item);
            items.computeIfAbsent(name, key -> new ItemTracker(state, total, bytes));
        }
    }

    private static long persistedBytes(MigrationItem item) {
        var status = item.getStatus();
        if (status != null && status.getBytesTransferred() != null
            && status.getBytesTransferred() > 0) {
            return status.getBytesTransferred();
        }
        return 0L;
    }

    /** Marks an item as started (in-flight) and updates its total when known. */
    public void itemStarted(String itemName, Long totalBytes) {
        if (itemName == null) {
            return;
        }
        var tracker = items.computeIfAbsent(itemName, key -> new ItemTracker());
        synchronized (tracker) {
            tracker.state = UploadState.UPLOADING;
            if (totalBytes != null && totalBytes > 0) {
                tracker.totalBytes = totalBytes;
            }
        }
    }

    /** Updates the tracked pipeline state of an in-flight item. */
    public void itemState(String itemName, UploadState state) {
        if (itemName == null || state == null) {
            return;
        }
        var tracker = items.computeIfAbsent(itemName, key -> new ItemTracker());
        tracker.state = state;
    }

    /** Resets an item back to PENDING (e.g. when a failed item is retried). */
    public void resetItem(String itemName, Long totalBytes) {
        if (itemName == null) {
            return;
        }
        var tracker = items.computeIfAbsent(itemName, key -> new ItemTracker());
        synchronized (tracker) {
            tracker.state = UploadState.PENDING;
            tracker.bytes.set(0L);
            if (totalBytes != null && totalBytes > 0) {
                tracker.totalBytes = totalBytes;
            }
            tracker.clearWindow();
        }
    }

    /** Adds source-read bytes to an item's live counters. */
    public void addBytes(String itemName, long delta) {
        if (itemName == null || delta <= 0) {
            return;
        }
        var tracker = items.computeIfAbsent(itemName, key -> new ItemTracker());
        tracker.addBytes(delta, nanoClock.getAsLong());
    }

    /** Wraps a source byte stream so every delivered chunk is counted. */
    public Flux<DataBuffer> countBytes(String itemName, Flux<DataBuffer> source) {
        if (source == null) {
            return Flux.empty();
        }
        return source.doOnNext(buffer -> addBytes(itemName, buffer.readableByteCount()));
    }

    /** Marks an item concluded with its persisted byte checkpoint. */
    public void finishItem(String itemName, UploadState state, Long bytesTransferred,
        Long totalBytes) {
        if (itemName == null || state == null) {
            return;
        }
        var tracker = items.computeIfAbsent(itemName, key -> new ItemTracker());
        synchronized (tracker) {
            tracker.state = state;
            if (bytesTransferred != null && bytesTransferred >= 0) {
                tracker.bytes.set(bytesTransferred);
            }
            if (totalBytes != null && totalBytes > 0) {
                tracker.totalBytes = totalBytes;
            }
            tracker.clearWindow();
        }
    }

    /** Clears all speed buckets so paused time is not counted after resume. */
    public void resetSpeedWindow() {
        for (var tracker : items.values()) {
            tracker.clearWindow();
        }
    }

    public Long currentBytes(String itemName) {
        var tracker = items.get(itemName);
        return tracker == null ? null : tracker.bytes.get();
    }

    public boolean hasInFlight() {
        return inFlightCount() > 0;
    }

    public int inFlightCount() {
        int count = 0;
        for (var tracker : items.values()) {
            if (JobStatusCalculator.isInFlight(tracker.state)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Builds a snapshot. Speed is reported as zero while the job is PAUSED;
     * aggregate speed is the sum of in-flight item speeds (never averaged).
     */
    public ProgressSnapshot snapshot(JobPhase phase, boolean pauseRequested,
        Instant computedAt) {
        long now = nanoClock.getAsLong();
        boolean paused = phase == JobPhase.PAUSED;
        int total = 0;
        int succeeded = 0;
        int failed = 0;
        int abandoned = 0;
        int inProgress = 0;
        long totalBytes = 0L;
        boolean totalKnown = false;
        long transferredBytes = 0L;
        long aggregateSpeed = 0L;
        var active = new ArrayList<ProgressSnapshot.ActiveItem>();
        var names = new ArrayList<>(items.keySet());
        names.sort(Comparator.naturalOrder());
        for (var name : names) {
            var tracker = items.get(name);
            if (tracker == null) {
                continue;
            }
            total++;
            UploadState state;
            long bytes;
            Long itemTotal;
            synchronized (tracker) {
                state = tracker.state;
                bytes = tracker.bytes.get();
                itemTotal = tracker.totalBytes;
            }
            switch (state) {
                case TRANSFERRED -> succeeded++;
                case FAILED -> failed++;
                case ABANDONED -> abandoned++;
                default -> {
                    if (JobStatusCalculator.isInFlight(state)) {
                        inProgress++;
                    }
                }
            }
            if (itemTotal != null && itemTotal > 0) {
                totalBytes += itemTotal;
                totalKnown = true;
            }
            transferredBytes += bytes;
            if (JobStatusCalculator.isInFlight(state)) {
                long speed = paused ? 0L : tracker.speed(now);
                aggregateSpeed += speed;
                var activeItem = new ProgressSnapshot.ActiveItem();
                activeItem.setItemName(name);
                activeItem.setState(state);
                activeItem.setBytesTransferred(bytes);
                activeItem.setTotalBytes(itemTotal != null && itemTotal > 0 ? itemTotal : null);
                activeItem.setSpeedBytesPerSecond(speed);
                if (itemTotal != null && itemTotal > 0) {
                    activeItem.setPercent(percent(bytes, itemTotal));
                }
                active.add(activeItem);
            }
        }
        int completed = succeeded + failed + abandoned;
        var snapshot = new ProgressSnapshot();
        snapshot.setAvailable(true);
        snapshot.setPhase(phase);
        snapshot.setPaused(paused);
        snapshot.setPauseRequested(pauseRequested);
        snapshot.setComputedAt(Times.format(computedAt == null ? Times.now() : computedAt));
        var counts = new ProgressSnapshot.ItemCounts();
        counts.setTotal(total);
        counts.setCompleted(completed);
        counts.setSucceeded(succeeded);
        counts.setFailed(failed);
        counts.setAbandoned(abandoned);
        counts.setInProgress(inProgress);
        snapshot.setItems(counts);
        var bytes = new ProgressSnapshot.Bytes();
        bytes.setTotalBytes(totalKnown ? totalBytes : null);
        bytes.setTransferredBytes(transferredBytes);
        if (totalKnown && totalBytes > 0) {
            bytes.setPercent(percent(transferredBytes, totalBytes));
            bytes.setPercentBasis("BYTES");
        } else {
            bytes.setPercent(total == 0 ? 0.0
                : round1(completed * 100.0 / total));
            bytes.setPercentBasis("ITEMS");
        }
        snapshot.setBytes(bytes);
        snapshot.setSpeedBytesPerSecond(paused ? 0L : aggregateSpeed);
        if (totalKnown && totalBytes > 0 && !paused && aggregateSpeed > 0) {
            long remaining = Math.max(0L, totalBytes - transferredBytes);
            snapshot.setEtaSeconds((long) Math.ceil(remaining / (double) aggregateSpeed));
        }
        snapshot.setActiveItems(active);
        return snapshot;
    }

    private static double percent(long value, long total) {
        if (total <= 0) {
            return 0.0;
        }
        double raw = value * 100.0 / total;
        if (raw < 0) {
            raw = 0;
        }
        if (raw > 100) {
            raw = 100;
        }
        return round1(raw);
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static final class ItemTracker {

        private volatile UploadState state = UploadState.PENDING;

        private final AtomicLong bytes = new AtomicLong();

        private volatile Long totalBytes;

        private final long[] slotStarts = new long[SLOT_COUNT];

        private final long[] slotBytes = new long[SLOT_COUNT];

        private ItemTracker() {
            Arrays.fill(slotStarts, Long.MIN_VALUE);
        }

        private ItemTracker(UploadState state, Long totalBytes, long bytes) {
            this();
            this.state = state == null ? UploadState.PENDING : state;
            this.totalBytes = totalBytes;
            this.bytes.set(Math.max(0L, bytes));
            if (JobStatusCalculator.isInFlight(this.state)) {
                this.state = UploadState.PENDING;
            }
        }

        private void addBytes(long delta, long nowNanos) {
            bytes.addAndGet(delta);
            long slot = Math.floorDiv(nowNanos, SLOT_NANOS);
            synchronized (this) {
                int index = (int) Math.floorMod(slot, SLOT_COUNT);
                if (slotStarts[index] != slot) {
                    slotStarts[index] = slot;
                    slotBytes[index] = 0L;
                }
                slotBytes[index] += delta;
            }
        }

        private synchronized long speed(long nowNanos) {
            long slot = Math.floorDiv(nowNanos, SLOT_NANOS);
            long sum = 0L;
            for (int i = 0; i < SLOT_COUNT; i++) {
                long start = slotStarts[i];
                if (start != Long.MIN_VALUE && start <= slot && slot - start < SLOT_COUNT) {
                    sum += slotBytes[i];
                }
            }
            return (long) Math.floor(sum / WINDOW_SECONDS);
        }

        private synchronized void clearWindow() {
            Arrays.fill(slotStarts, Long.MIN_VALUE);
            Arrays.fill(slotBytes, 0L);
        }
    }
}
