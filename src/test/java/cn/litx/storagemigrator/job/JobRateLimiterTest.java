package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class JobRateLimiterTest {

    @Test
    void reservesBandwidthForSubsequentChunks() {
        var limiter = new JobRateLimiter(1000L);
        assertThat(limiter.limited()).isTrue();
        assertThat(limiter.reserve(1000)).isZero();
        var secondDelay = limiter.reserve(1000);
        assertThat(secondDelay).isGreaterThan(500_000_000L);
    }

    @Test
    void unlimitedReturnsZeroDelay() {
        var limiter = new JobRateLimiter(0L);
        assertThat(limiter.limited()).isFalse();
        assertThat(limiter.reserve(4096)).isZero();
    }

    @Test
    void throttleKeepsAllChunksInOrder() {
        var limiter = new JobRateLimiter(1_000_000L);
        var factory = new DefaultDataBufferFactory();
        Flux<DataBuffer> source = Flux.just(
            factory.wrap("ab".getBytes(StandardCharsets.UTF_8)),
            factory.wrap("cd".getBytes(StandardCharsets.UTF_8)));
        StepVerifier.create(limiter.throttle(source).map(buffer -> {
                var bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            }).collectList())
            .assertNext(chunks -> assertThat(chunks).containsExactly("ab", "cd"))
            .verifyComplete();
    }
}
