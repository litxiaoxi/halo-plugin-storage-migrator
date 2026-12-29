package cn.litx.storagemigrator.job;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Task-wide aggregate download rate limiter. Each chunk reserves its slice of
 * the shared bandwidth; concurrent item streams therefore share one limit.
 */
public final class JobRateLimiter {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final long bytesPerSecond;
    private final AtomicLong nextAvailableNanos;

    public JobRateLimiter(long bytesPerSecond) {
        this.bytesPerSecond = Math.max(0L, bytesPerSecond);
        this.nextAvailableNanos = new AtomicLong(System.nanoTime());
    }

    public boolean limited() {
        return bytesPerSecond > 0;
    }

    /** Wraps the source byte stream with throttling and buffer release safety. */
    public Flux<DataBuffer> throttle(Flux<DataBuffer> source) {
        if (source == null) {
            return Flux.empty();
        }
        if (!limited()) {
            return source.doOnDiscard(DataBuffer.class, DataBufferUtils::release);
        }
        return source.concatMap(buffer -> {
                long delayNanos = reserve(buffer.readableByteCount());
                if (delayNanos <= 0) {
                    return Mono.just(buffer);
                }
                return Mono.delay(Duration.ofNanos(delayNanos)).thenReturn(buffer);
            })
            .doOnDiscard(DataBuffer.class, DataBufferUtils::release);
    }

    /** Reserves the send slot for the given bytes and returns the delay. */
    long reserve(int bytes) {
        if (bytes <= 0 || !limited()) {
            return 0L;
        }
        long durationNanos = (long) Math.ceil(bytes * NANOS_PER_SECOND / bytesPerSecond);
        long now = System.nanoTime();
        long start = nextAvailableNanos.updateAndGet(
            previous -> Math.max(previous, now) + durationNanos) - durationNanos;
        return Math.max(0L, start - now);
    }
}
