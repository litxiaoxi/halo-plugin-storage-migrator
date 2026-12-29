package cn.litx.storagemigrator.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Repeatable {@link FilePart} backed by a spooled temporary file.
 *
 * <p>Halo attachment handlers may subscribe to {@link #content()} more than
 * once: the local handler validates {@code maxFileSize}/{@code allowedFileTypes}
 * against the content stream and then writes the content again. A
 * single-subscription network stream would be drained by the validation pass
 * and leave an empty target object, so the source stream is spooled once to a
 * temporary file and each {@code content()} subscription reads the file from
 * the beginning. The caller owns the temporary file lifecycle and deletes it
 * after the upload finishes.</p>
 */
public final class RepeatableFilePart implements FilePart {

    private static final int BUFFER_SIZE = 8192;

    private final String filename;
    private final Path file;
    private final MediaType mediaType;
    private final Mono<Void> cancellation;

    public RepeatableFilePart(String filename, Path file, MediaType mediaType,
        Mono<Void> cancellation) {
        this.filename = filename;
        this.file = file;
        this.mediaType = mediaType;
        this.cancellation = cancellation;
    }

    @Override
    public String name() {
        return filename;
    }

    @Override
    public String filename() {
        return filename;
    }

    @Override
    public Mono<Void> transferTo(Path dest) {
        return Mono.fromRunnable(() -> {
                try {
                    Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            })
            .subscribeOn(Schedulers.boundedElastic())
            .then();
    }

    @Override
    public HttpHeaders headers() {
        var headers = new HttpHeaders();
        if (mediaType != null) {
            headers.setContentType(mediaType);
        }
        return HttpHeaders.readOnlyHttpHeaders(headers);
    }

    @Override
    public Flux<DataBuffer> content() {
        Flux<DataBuffer> content = DataBufferUtils.read(file,
            DefaultDataBufferFactory.sharedInstance, BUFFER_SIZE);
        if (cancellation != null) {
            content = content.takeUntilOther(cancellation);
        }
        return content;
    }
}
