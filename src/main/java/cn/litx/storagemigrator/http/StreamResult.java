package cn.litx.storagemigrator.http;

import org.springframework.core.io.buffer.DataBuffer;
import reactor.core.publisher.Flux;

/**
 * Streaming GET result. The body is a streaming byte flux and must be
 * consumed (or cancelled) by the caller; it enforces the configured maximum
 * byte count and idle timeout.
 */
public record StreamResult(int statusCode, String contentType, Long contentLength,
    Flux<DataBuffer> body) {

    public boolean successful() {
        return statusCode >= 200 && statusCode < 300;
    }
}
