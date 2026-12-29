package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class RepeatableFilePartTest {

    @Test
    void contentCanBeSubscribedRepeatedly(@TempDir Path dir) throws Exception {
        var file = dir.resolve("spooled.txt");
        Files.writeString(file, "hello-spooled", StandardCharsets.UTF_8);
        var part = new RepeatableFilePart("a.txt", file, MediaType.TEXT_PLAIN, Mono.never());

        assertThat(part.filename()).isEqualTo("a.txt");
        assertThat(part.name()).isEqualTo("a.txt");
        assertThat(part.headers().getContentType()).isEqualTo(MediaType.TEXT_PLAIN);

        // First subscription simulates handler validation reading the stream.
        var first = part.content().map(buffer -> {
            var text = buffer.toString(StandardCharsets.UTF_8);
            DataBufferUtils.release(buffer);
            return text;
        }).collectList().block();
        // Second subscription simulates the handler writing the content.
        var second = part.content().map(buffer -> {
            var text = buffer.toString(StandardCharsets.UTF_8);
            DataBufferUtils.release(buffer);
            return text;
        }).collectList().block();
        assertThat(String.join("", first)).isEqualTo("hello-spooled");
        assertThat(String.join("", second)).isEqualTo("hello-spooled");
    }

    @Test
    void cancellationAbortsContent(@TempDir Path dir) throws Exception {
        var file = dir.resolve("spooled.txt");
        Files.writeString(file, "hello-spooled", StandardCharsets.UTF_8);
        var part = new RepeatableFilePart("a.txt", file, MediaType.TEXT_PLAIN,
            Mono.error(new IllegalStateException("stop")));
        StepVerifier.create(part.content())
            .expectError(IllegalStateException.class)
            .verify();
    }

    @Test
    void transferToCopiesSpooledContent(@TempDir Path dir) throws Exception {
        var file = dir.resolve("spooled.txt");
        Files.writeString(file, "hello-spooled", StandardCharsets.UTF_8);
        var target = dir.resolve("copy.txt");
        var part = new RepeatableFilePart("a.txt", file, MediaType.TEXT_PLAIN, Mono.never());
        part.transferTo(target).block();
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("hello-spooled");
    }
}
