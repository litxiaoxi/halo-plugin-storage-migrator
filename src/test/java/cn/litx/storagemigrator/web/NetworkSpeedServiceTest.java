package cn.litx.storagemigrator.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NetworkSpeedServiceTest {

    private static final long MS = 1_000_000L;

    private final AtomicLong clock = new AtomicLong(10_000 * MS);
    private final AtomicReference<Map<String, NetworkSpeedService.InterfaceCounters>> counters =
        new AtomicReference<>(Map.of("eth0", counters(1000L, 5000L)));

    private final NetworkSpeedService service =
        new NetworkSpeedService(counters::get, clock::get);

    @Test
    void firstSampleEstablishesBaselineAndLaterSamplesReportRates() {
        var first = service.sample();
        assertThat(first.isAvailable()).isTrue();
        assertThat(first.getUploadBytesPerSecond()).isZero();
        assertThat(first.getDownloadBytesPerSecond()).isZero();
        assertThat(first.getSampledAt()).isNotBlank();

        clock.addAndGet(1000 * MS);
        counters.set(Map.of("eth0", counters(3000L, 15000L)));
        var second = service.sample();
        assertThat(second.isAvailable()).isTrue();
        assertThat(second.getUploadBytesPerSecond()).isEqualTo(2000L);
        assertThat(second.getDownloadBytesPerSecond()).isEqualTo(10000L);
    }

    @Test
    void aggregatesMultipleInterfacesAndIgnoresCounterResets() {
        service.sample();
        clock.addAndGet(2000 * MS);
        counters.set(Map.of(
            "eth0", counters(5000L, 9000L),
            "wlan0", counters(500L, 2500L)));
        var snapshot = service.sample();
        // eth0: up delta 4000 / 2s, down delta 4000 / 2s
        // wlan0 is new and only establishes its own baseline
        assertThat(snapshot.getUploadBytesPerSecond()).isEqualTo(2000L);
        assertThat(snapshot.getDownloadBytesPerSecond()).isEqualTo(2000L);

        clock.addAndGet(1000 * MS);
        counters.set(Map.of(
            "eth0", counters(100L, 100L),
            "wlan0", counters(1500L, 3500L)));
        var reset = service.sample();
        // eth0 counters went backwards -> treated as zero delta; wlan0 adds 1000 B/s each way
        assertThat(reset.getUploadBytesPerSecond()).isEqualTo(1000L);
        assertThat(reset.getDownloadBytesPerSecond()).isEqualTo(1000L);
    }

    @Test
    void returnsCachedSnapshotWhenSampledTooFrequently() {
        service.sample();
        clock.addAndGet(1000 * MS);
        counters.set(Map.of("eth0", counters(2000L, 6000L)));
        var rated = service.sample();
        assertThat(rated.getUploadBytesPerSecond()).isEqualTo(1000L);

        clock.addAndGet(100 * MS);
        counters.set(Map.of("eth0", counters(5000L, 9000L)));
        var cached = service.sample();
        assertThat(cached.getUploadBytesPerSecond()).isEqualTo(1000L);
        assertThat(cached.getDownloadBytesPerSecond()).isEqualTo(1000L);
    }

    @Test
    void reportsUnavailableWhenCounterSourceFails() {
        service.sample();
        clock.addAndGet(1000 * MS);
        var failing = new NetworkSpeedService(() -> {
            throw new IllegalStateException("boom");
        }, clock::get);
        var snapshot = failing.sample();
        assertThat(snapshot.isAvailable()).isFalse();
        assertThat(snapshot.getUploadBytesPerSecond()).isZero();
        assertThat(snapshot.getDownloadBytesPerSecond()).isZero();
    }

    @Test
    void interfaceKeyMergesNdisFilterLayersSharingOneMac() {
        var physical = NetworkSpeedService.interfaceKey("7C:F7:EB:DC:C8:2E", 22, "wireless_32768");
        var filterLayer = NetworkSpeedService.interfaceKey("7c:f7:eb:dc:c8:2e", 37, "wireless_0");
        assertThat(physical).isEqualTo(filterLayer).isEqualTo("mac:7c:f7:eb:dc:c8:2e");
    }

    @Test
    void interfaceKeyFallsBackToIndexAndNameWithoutUsableMac() {
        assertThat(NetworkSpeedService.interfaceKey("00:00:00:00:00:00", 5, "tun0"))
            .isEqualTo("if:5:tun0");
        assertThat(NetworkSpeedService.interfaceKey("", 5, "tun0")).isEqualTo("if:5:tun0");
        assertThat(NetworkSpeedService.interfaceKey(null, 6, "tun1")).isEqualTo("if:6:tun1");
    }

    private static NetworkSpeedService.InterfaceCounters counters(long sent, long recv) {
        return new NetworkSpeedService.InterfaceCounters(sent, recv);
    }
}
