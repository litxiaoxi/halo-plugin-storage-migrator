package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.NetworkSpeedSnapshot;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import oshi.SystemInfo;

/**
 * Samples aggregate host network throughput (uplink = bytes sent, downlink =
 * bytes received) from OS interface counters via OSHI. The result is cached
 * between calls and computed as a delta over the elapsed sampling window.
 */
@Slf4j
@Service
public class NetworkSpeedService {

    static final long MIN_SAMPLE_INTERVAL_NANOS = 250_000_000L;

    private static final String ALL_ZERO_MAC = "00:00:00:00:00:00";

    private static final Object OSHI_LOCK = new Object();

    private static volatile SystemInfo systemInfo;

    private final Supplier<Map<String, InterfaceCounters>> counterSupplier;
    private final LongSupplier nanoClock;
    private final Object lock = new Object();
    private Map<String, InterfaceCounters> previousCounters;
    private long previousSampleNanos;
    private NetworkSpeedSnapshot lastSnapshot;

    @Autowired
    public NetworkSpeedService() {
        this(NetworkSpeedService::readInterfaceCounters, System::nanoTime);
    }

    NetworkSpeedService(Supplier<Map<String, InterfaceCounters>> counterSupplier,
        LongSupplier nanoClock) {
        this.counterSupplier = counterSupplier;
        this.nanoClock = nanoClock;
    }

    /**
     * Returns the current throughput snapshot. The first call only establishes
     * the baseline; subsequent calls compute rates over the elapsed interval.
     */
    public NetworkSpeedSnapshot sample() {
        synchronized (lock) {
            var nowInstant = Instant.now();
            long now = nanoClock.getAsLong();
            Map<String, InterfaceCounters> current;
            try {
                current = counterSupplier.get();
            } catch (RuntimeException error) {
                log.warn("Network speed sampling failed: {}", error.getClass().getSimpleName());
                previousCounters = null;
                lastSnapshot = new NetworkSpeedSnapshot(
                    false, 0L, 0L, Times.format(nowInstant));
                return lastSnapshot;
            }
            if (current == null) {
                current = Map.of();
            }
            if (previousCounters == null) {
                previousCounters = current;
                previousSampleNanos = now;
                lastSnapshot = new NetworkSpeedSnapshot(true, 0L, 0L, Times.format(nowInstant));
                return lastSnapshot;
            }
            long elapsed = now - previousSampleNanos;
            if (elapsed < MIN_SAMPLE_INTERVAL_NANOS && lastSnapshot != null
                && lastSnapshot.isAvailable()) {
                return lastSnapshot;
            }
            if (elapsed <= 0) {
                previousCounters = current;
                previousSampleNanos = now;
                lastSnapshot = new NetworkSpeedSnapshot(true, 0L, 0L, Times.format(nowInstant));
                return lastSnapshot;
            }
            var delta = computeDelta(previousCounters, current, elapsed);
            previousCounters = current;
            previousSampleNanos = now;
            lastSnapshot = new NetworkSpeedSnapshot(true, delta.uploadBytesPerSecond(),
                delta.downloadBytesPerSecond(), Times.format(nowInstant));
            return lastSnapshot;
        }
    }

    static RateDelta computeDelta(Map<String, InterfaceCounters> previous,
        Map<String, InterfaceCounters> current, long elapsedNanos) {
        long uploaded = 0L;
        long downloaded = 0L;
        for (var entry : current.entrySet()) {
            var before = previous.get(entry.getKey());
            if (before == null) {
                continue;
            }
            uploaded += Math.max(0L, entry.getValue().bytesSent() - before.bytesSent());
            downloaded += Math.max(0L, entry.getValue().bytesRecv() - before.bytesRecv());
        }
        double seconds = elapsedNanos / 1_000_000_000.0;
        if (seconds <= 0) {
            return new RateDelta(0L, 0L);
        }
        return new RateDelta(Math.round(uploaded / seconds), Math.round(downloaded / seconds));
    }

    private static Map<String, InterfaceCounters> readInterfaceCounters() {
        var hardware = systemInfo().getHardware();
        Map<String, InterfaceCounters> counters = new LinkedHashMap<>();
        for (var networkIF : hardware.getNetworkIFs()) {
            try {
                var networkInterface = networkIF.queryNetworkInterface();
                if (networkInterface == null || networkInterface.isLoopback()
                    || !networkInterface.isUp()) {
                    continue;
                }
                if (!networkIF.updateAttributes()) {
                    continue;
                }
                // Windows reports every NDIS filter layer bound to a physical
                // adapter (WFP, QoS scheduler, filter drivers) as its own
                // interface carrying the same byte counters. Keying by MAC
                // counts each adapter once instead of once per layer.
                var key = interfaceKey(networkIF.getMacaddr(), networkIF.getIndex(),
                    networkIF.getName());
                counters.putIfAbsent(key,
                    new InterfaceCounters(networkIF.getBytesSent(), networkIF.getBytesRecv()));
            } catch (Exception error) {
                // Skip interfaces that cannot be queried on this platform.
            }
        }
        return counters;
    }

    static String interfaceKey(String macAddr, int index, String name) {
        var mac = macAddr == null ? "" : macAddr.strip().toLowerCase(Locale.ROOT);
        if (!mac.isEmpty() && !ALL_ZERO_MAC.equals(mac)) {
            return "mac:" + mac;
        }
        return "if:" + index + ":" + name;
    }

    private static SystemInfo systemInfo() {
        var current = systemInfo;
        if (current != null) {
            return current;
        }
        synchronized (OSHI_LOCK) {
            if (systemInfo == null) {
                systemInfo = new SystemInfo();
            }
            return systemInfo;
        }
    }

    record InterfaceCounters(long bytesSent, long bytesRecv) {
    }

    record RateDelta(long uploadBytesPerSecond, long downloadBytesPerSecond) {
    }
}
