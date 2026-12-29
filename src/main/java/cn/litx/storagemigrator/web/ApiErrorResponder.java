package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.support.Ids;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.codec.CodecException;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

/**
 * JSON response helpers and unified exception mapping for plugin endpoints.
 * Maps 400/404/409/412/422 business errors from {@link MigrationException} and
 * any unexpected failure to 500 with a trace id. Logged exceptions never
 * include secrets or record field contents.
 */
@Slf4j
public final class ApiErrorResponder {

    private static final MediaType JSON_UTF8 = MediaType.parseMediaType("application/json;charset=UTF-8");

    private ApiErrorResponder() {
    }

    public static Mono<ServerResponse> ok(Mono<?> body) {
        return body.flatMap(ApiErrorResponder::okValue)
            .onErrorResume(ApiErrorResponder::error);
    }

    public static Mono<ServerResponse> okValue(Object body) {
        return ServerResponse.ok()
            .contentType(JSON_UTF8)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .bodyValue(body);
    }

    public static Mono<ServerResponse> created(String location, Mono<?> body) {
        return body.flatMap(value -> ServerResponse.created(java.net.URI.create(location))
                .contentType(JSON_UTF8)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .bodyValue(value))
            .onErrorResume(ApiErrorResponder::error);
    }

    /** Creates a 201 response whose Location header is derived from the body. */
    public static <T> Mono<ServerResponse> createdWithLocation(
        java.util.function.Function<T, String> location, Mono<T> body) {
        return body.flatMap(value -> ServerResponse.created(
                    java.net.URI.create(location.apply(value)))
                .contentType(JSON_UTF8)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .bodyValue(value))
            .onErrorResume(ApiErrorResponder::error);
    }

    public static Mono<ServerResponse> noContent(Mono<Void> completion) {
        return completion.then(ServerResponse.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build())
            .onErrorResume(ApiErrorResponder::error);
    }

    public static Mono<ServerResponse> error(Throwable rawError) {
        var error = unwrap(rawError);
        if (error instanceof MigrationException migrationException) {
            return errorResponse(migrationException.status(), migrationException.toApiError());
        }
        if (error instanceof DataBufferLimitException) {
            return errorResponse(HttpStatus.BAD_REQUEST, MigrationException
                .requestInvalid("body", "payload_too_large").toApiError());
        }
        if (error instanceof ServerWebInputException
            || error instanceof DecodingException
            || error instanceof CodecException) {
            return errorResponse(HttpStatus.BAD_REQUEST, MigrationException
                .requestInvalid("body", "invalid_format").toApiError());
        }
        var traceId = Ids.shortId();
        log.error("Storage migrator endpoint failed [traceId={}]", traceId, error);
        return errorResponse(HttpStatus.INTERNAL_SERVER_ERROR, MigrationException.internal(traceId).toApiError());
    }

    private static Mono<ServerResponse> errorResponse(HttpStatus status, ApiError error) {
        return ServerResponse.status(status)
            .contentType(JSON_UTF8)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .bodyValue(error);
    }

    /**
     * Unwraps reactive/reflection wrappers until a known exception surfaces.
     */
    public static Throwable unwrap(Throwable error) {
        var current = error;
        while (current != null) {
            if (current instanceof MigrationException
                || current instanceof DataBufferLimitException
                || current instanceof ServerWebInputException
                || current instanceof DecodingException
                || current instanceof CodecException) {
                return current;
            }
            var cause = current.getCause();
            if (cause == null || cause == current) {
                break;
            }
            current = cause;
        }
        return current == null ? error : current;
    }
}
