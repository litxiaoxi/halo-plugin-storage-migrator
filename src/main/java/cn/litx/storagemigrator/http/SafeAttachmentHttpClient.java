package cn.litx.storagemigrator.http;

import cn.litx.storagemigrator.support.ExternalUrlSupport;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.UrlSupport;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;

/**
 * Outbound HTTP client for all server-side requests (reading source
 * attachments, verifying old/new links, precheck reachability).
 *
 * <ul>
 *   <li>only http/https, no userinfo;</li>
 *   <li>every hop's DNS answers are validated and used for the connection;</li>
 *   <li>the site's own origin (scheme+host+port exact match) may resolve to
 *       loopback/private addresses; redirects leaving that origin lose the
 *       exception;</li>
 *   <li>at most 3 redirects, each hop revalidated;</li>
 *   <li>connect timeout 5s, response header timeout 10s, total timeout 30s;
 *       streaming enforces max bytes and an idle timeout;</li>
 *   <li>header-only probes read headers and cancel/discard the body.</li>
 * </ul>
 */
@Component
public class SafeAttachmentHttpClient {

    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration RESPONSE_HEADER_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(15);
    public static final int MAX_REDIRECTS = 3;

    private static final String RANGE_FIRST_BYTES = "bytes=0-1023";
    private static final Pattern CONTENT_RANGE_TOTAL = Pattern.compile(
        "^\\s*bytes\\s+\\d+-\\d+/(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final NettyDataBufferFactory BUFFER_FACTORY = new NettyDataBufferFactory(
        io.netty.buffer.UnpooledByteBufAllocator.DEFAULT);

    private final ExternalUrlSupport externalUrlSupport;
    private final HttpClient baseClient;

    @Autowired
    public SafeAttachmentHttpClient(ExternalUrlSupport externalUrlSupport) {
        this(externalUrlSupport, defaultClient());
    }

    SafeAttachmentHttpClient(ExternalUrlSupport externalUrlSupport, HttpClient baseClient) {
        this.externalUrlSupport = externalUrlSupport;
        this.baseClient = baseClient;
    }

    private static HttpClient defaultClient() {
        return HttpClient.create()
            .keepAlive(false)
            .followRedirect(false)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) CONNECT_TIMEOUT.toMillis())
            .responseTimeout(RESPONSE_HEADER_TIMEOUT);
    }

    // ------------------------------------------------------------------ probe

    /** Reachability check using HEAD (Range GET fallback on 405/501). */
    public Mono<ProbeResult> probe(String url) {
        return probe(url, PROBE_TIMEOUT);
    }

    public Mono<ProbeResult> probe(String url, Duration totalTimeout) {
        return toUri(url)
            .flatMap(uri -> probeUri(uri, totalTimeout))
            .onErrorResume(this::classifyError);
    }

    private Mono<ProbeResult> probeUri(URI uri, Duration totalTimeout) {
        return sendHeaders(HttpMethod.HEAD, uri, null, totalTimeout)
            .flatMap(head -> classifyHead(head, totalTimeout));
    }

    private Mono<ProbeResult> classifyHead(RawResponse head, Duration totalTimeout) {
        int status = head.status();
        if (is2xx(status)) {
            return Mono.just(ProbeResult.reachable(status));
        }
        if (status == 404 || status == 410) {
            return Mono.just(ProbeResult.unreachable(status, "http_" + status));
        }
        if (status == 405 || status == 501) {
            return sendHeaders(HttpMethod.GET, head.finalUri(), RANGE_FIRST_BYTES, totalTimeout)
                .map(this::classifyRange);
        }
        return Mono.just(ProbeResult.unverifiable(status, "http_" + status));
    }

    private ProbeResult classifyRange(RawResponse response) {
        int status = response.status();
        if (is2xx(status)) {
            return ProbeResult.reachable(status);
        }
        if (status == 404 || status == 410) {
            return ProbeResult.unreachable(status, "http_" + status);
        }
        return ProbeResult.unverifiable(status, "http_" + status);
    }

    // ------------------------------------------------------------------ checkLink

    /** Header-only link verification with HEAD and Range GET fallback. */
    public Mono<LinkCheck> checkLink(String url) {
        return checkLink(url, TOTAL_TIMEOUT);
    }

    public Mono<LinkCheck> checkLink(String url, Duration totalTimeout) {
        return checkLink(url, false, totalTimeout);
    }

    /**
     * Header-only link verification.
     *
     * @param forceRange when true, use Range GET directly instead of HEAD
     */
    public Mono<LinkCheck> checkLink(String url, boolean forceRange, Duration totalTimeout) {
        // The total timeout covers the initial HEAD and any Range GET fallback.
        long deadlineNanos = System.nanoTime() + totalTimeout.toNanos();
        return toUri(url)
            .flatMap(uri -> forceRange
                ? rangeCheck(uri, deadlineNanos)
                : sendHeaders(HttpMethod.HEAD, uri, null, deadlineNanos)
                    .flatMap(head -> checkFromHead(head, deadlineNanos)))
            .onErrorResume(error -> classifyError(error).map(LinkCheck::error));
    }

    private Mono<LinkCheck> checkFromHead(RawResponse head, long deadlineNanos) {
        int status = head.status();
        if (is2xx(status)) {
            var contentType = header(head.contentType());
            var length = parseContentLength(head.contentLength());
            if (contentType != null && length != null) {
                return Mono.just(LinkCheck.from(ProbeResult.reachable(status), contentType, length));
            }
            return rangeHeaders(head.finalUri(), deadlineNanos)
                .map(range -> new LinkCheck(
                    range.reachability(), range.statusCode(), range.reason(),
                    firstNonBlank(range.contentType(), contentType),
                    range.contentLength() != null ? range.contentLength() : length));
        }
        if (status == 404 || status == 410) {
            return Mono.just(LinkCheck.error(ProbeResult.unreachable(status, "http_" + status)));
        }
        if (status == 405 || status == 501) {
            return rangeCheck(head.finalUri(), deadlineNanos);
        }
        return Mono.just(LinkCheck.error(ProbeResult.unverifiable(status, "http_" + status)));
    }

    private Mono<LinkCheck> rangeCheck(URI uri, long deadlineNanos) {
        return rangeHeaders(uri, deadlineNanos);
    }

    private Mono<LinkCheck> rangeHeaders(URI uri, long deadlineNanos) {
        return sendHeaders(HttpMethod.GET, uri, RANGE_FIRST_BYTES, deadlineNanos)
            .map(response -> {
                int status = response.status();
                var contentType = header(response.contentType());
                var length = extractRangeLength(response);
                Reachability reachability;
                String reason = null;
                if (is2xx(status)) {
                    reachability = Reachability.REACHABLE;
                } else if (status == 404 || status == 410) {
                    reachability = Reachability.UNREACHABLE;
                    reason = "http_" + status;
                } else {
                    reachability = Reachability.UNVERIFIABLE;
                    reason = "http_" + status;
                }
                return new LinkCheck(reachability, status, reason, contentType, length);
            });
    }

    private Long extractRangeLength(RawResponse response) {
        var contentRange = response.contentRange();
        if (Texts.isNotBlank(contentRange)) {
            var matcher = CONTENT_RANGE_TOTAL.matcher(contentRange);
            if (matcher.matches()) {
                try {
                    return Long.parseLong(matcher.group(1));
                } catch (NumberFormatException ignored) {
                    // Fall through to Content-Length when the range is malformed.
                }
            }
        }
        if (response.status() == 206) {
            return null;
        }
        return parseContentLength(response.contentLength());
    }

    // ------------------------------------------------------------------ stream

    /** Streaming GET with maximum byte protection and idle timeout. */
    public Mono<StreamResult> openStream(String url, long maxBytes, Duration idleTimeout,
        Duration totalTimeout) {
        var effectiveTimeout = totalTimeout == null ? TOTAL_TIMEOUT : totalTimeout;
        long deadline = System.nanoTime() + effectiveTimeout.toNanos();
        return toUri(url)
            .flatMap(uri -> openStreamInternal(uri, maxBytes, idleTimeout,
                effectiveTimeout, 0, deadline));
    }

    private Mono<StreamResult> openStreamInternal(URI uri, long maxBytes, Duration idleTimeout,
        Duration totalTimeout, int redirectsUsed, long deadlineNanos) {
        return Mono.<StreamResult>defer(() -> {
            var target = validateTarget(uri);
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return Mono.error(new TimeoutException("Request timed out"));
            }
            var remaining = Duration.ofNanos(remainingNanos);
            HttpClient client = baseClient.resolver(
                new ValidatingAddressResolverGroup(target.allowPrivate()));
            return client.request(HttpMethod.GET)
                .uri(uri)
                .responseConnection((response, connection) -> {
                    int status = response.status().code();
                    if (isRedirect(status) && response.responseHeaders()
                        .contains(HttpHeaderNames.LOCATION)) {
                        var location = response.responseHeaders()
                            .get(HttpHeaderNames.LOCATION);
                        connection.dispose();
                        if (redirectsUsed >= MAX_REDIRECTS) {
                            return Mono.error(new SafeHttpException(
                                SafeHttpException.TOO_MANY_REDIRECTS, "Too many redirects"));
                        }
                        var next = resolveLocation(uri, location);
                        if (next == null) {
                            return Mono.error(new SafeHttpException(
                                SafeHttpException.INVALID_REDIRECT, "Invalid redirect location"));
                        }
                        return openStreamInternal(next, maxBytes, idleTimeout, totalTimeout,
                            redirectsUsed + 1, deadlineNanos);
                    }
                    var contentType = header(response.responseHeaders()
                        .get(HttpHeaderNames.CONTENT_TYPE));
                    var contentLength = parseContentLength(response.responseHeaders()
                        .get(HttpHeaderNames.CONTENT_LENGTH));
                    if (!is2xx(status)) {
                        connection.dispose();
                        return Mono.just(new StreamResult(status, contentType, contentLength,
                            Flux.empty()));
                    }
                    Flux<DataBuffer> body = limitStream(connection, maxBytes, idleTimeout,
                        deadlineNanos);
                    return Mono.just(new StreamResult(status, contentType, contentLength, body));
                })
                .next()
                .timeout(remaining);
        });
    }

    private Flux<DataBuffer> limitStream(Connection connection, long maxBytes,
        Duration idleTimeout, long deadlineNanos) {
        var counter = new AtomicLong();
        // retain() disables reactor-netty's automatic per-buffer release so the
        // caller (the streaming consumer) owns each DataBuffer's reference.
        Flux<DataBuffer> stream = connection.inbound().receive().retain()
            .map(byteBuf -> (DataBuffer) BUFFER_FACTORY.wrap(byteBuf))
            .concatMap(buffer -> {
                if (System.nanoTime() - deadlineNanos > 0) {
                    org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                    return Mono.<DataBuffer>error(new SafeHttpException(
                        SafeHttpException.TOTAL_TIMEOUT, "Request timed out"));
                }
                long total = counter.addAndGet(buffer.readableByteCount());
                if (total > maxBytes) {
                    org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                    return Mono.<DataBuffer>error(new SafeHttpException(
                        SafeHttpException.MAX_BYTES_EXCEEDED, "Maximum response size exceeded"));
                }
                return Mono.just(buffer);
            });
        if (idleTimeout != null && !idleTimeout.isZero() && !idleTimeout.isNegative()) {
            stream = stream.timeout(idleTimeout)
                .onErrorMap(TimeoutException.class,
                    error -> new SafeHttpException(SafeHttpException.IDLE_TIMEOUT,
                        "Response read idle timeout"));
        }
        return stream.doFinally(signal -> connection.dispose());
    }

    // ------------------------------------------------------------------ core

    private Mono<RawResponse> sendHeaders(HttpMethod method, URI uri, String range,
        Duration totalTimeout) {
        long deadline = System.nanoTime() + totalTimeout.toNanos();
        return sendHeaders(method, uri, range, deadline);
    }

    private Mono<RawResponse> sendHeaders(HttpMethod method, URI uri, String range,
        long deadlineNanos) {
        return sendHeaders(method, uri, range, 0, deadlineNanos);
    }

    private Mono<RawResponse> sendHeaders(HttpMethod method, URI uri, String range,
        int redirectsUsed, long deadlineNanos) {
        return Mono.<RawResponse>defer(() -> {
            var target = validateTarget(uri);
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return Mono.error(new TimeoutException("Request timed out"));
            }
            var remaining = Duration.ofNanos(remainingNanos);
            HttpClient client = baseClient.resolver(
                new ValidatingAddressResolverGroup(target.allowPrivate()));
            return client.headers(headers -> {
                    if (range != null) {
                        headers.set(HttpHeaderNames.RANGE, range);
                    }
                })
                .request(method)
                .uri(uri)
                // Header-only: responseSingle discards the remaining body on completion.
                .responseSingle((response, body) -> Mono.just(rawFrom(uri, response)))
                .timeout(remaining)
                .flatMap(raw -> {
                    if (isRedirect(raw.status()) && Texts.isNotBlank(raw.location())) {
                        if (redirectsUsed >= MAX_REDIRECTS) {
                            return Mono.error(new SafeHttpException(
                                SafeHttpException.TOO_MANY_REDIRECTS, "Too many redirects"));
                        }
                        var next = resolveLocation(raw.finalUri(), raw.location());
                        if (next == null) {
                            return Mono.error(new SafeHttpException(
                                SafeHttpException.INVALID_REDIRECT, "Invalid redirect location"));
                        }
                        return sendHeaders(method, next, range, redirectsUsed + 1, deadlineNanos);
                    }
                    return Mono.just(raw);
                });
        });
    }

    private RawResponse rawFrom(URI uri, HttpClientResponse response) {
        var headers = response.responseHeaders();
        return new RawResponse(
            response.status().code(),
            uri,
            headers.get(HttpHeaderNames.LOCATION),
            headers.get(HttpHeaderNames.CONTENT_TYPE),
            headers.get(HttpHeaderNames.CONTENT_LENGTH),
            headers.get(HttpHeaderNames.CONTENT_RANGE));
    }

    private Mono<URI> toUri(String url) {
        if (Texts.isBlank(url)) {
            return Mono.error(new SafeHttpException(SafeHttpException.INVALID_URL,
                "URL is blank"));
        }
        var parsed = UrlSupport.parse(url);
        if (parsed.isEmpty()) {
            return Mono.error(new SafeHttpException(SafeHttpException.INVALID_URL,
                "URL is not parseable"));
        }
        return Mono.just(parsed.get());
    }

    /**
     * Validates scheme, userinfo and host, and computes whether the site's
     * origin exception applies. IP literals are checked here because the
     * HTTP client resolves numeric addresses without consulting the DNS
     * resolver group.
     */
    private Target validateTarget(URI uri) {
        if (!UrlSupport.isAbsoluteHttpUrl(uri) || UrlSupport.hasUserInfo(uri)) {
            throw new SafeHttpException(SafeHttpException.INVALID_URL,
                "Invalid or disallowed URL");
        }
        boolean allowPrivate = externalUrlSupport.siteOrigin()
            .map(origin -> UrlSupport.sameOrigin(origin, uri))
            .orElse(false);
        var host = uri.getHost();
        if (isIpLiteral(host)) {
            var literal = parseLiteral(host);
            if (literal == null) {
                throw new SafeHttpException(SafeHttpException.INVALID_URL,
                    "Invalid IP literal");
            }
            if (IpAddressPolicy.isForbidden(literal, allowPrivate)) {
                throw new SafeHttpException(SafeHttpException.BLOCKED_ADDRESS,
                    "Address is not allowed");
            }
        }
        return new Target(allowPrivate);
    }

    private static boolean isIpLiteral(String host) {
        if (Texts.isBlank(host)) {
            return false;
        }
        var value = host.startsWith("[") && host.endsWith("]")
            ? host.substring(1, host.length() - 1) : host;
        if (value.indexOf(':') >= 0) {
            return true;
        }
        return IPV4_LITERAL.matcher(value).matches();
    }

    private static java.net.InetAddress parseLiteral(String host) {
        try {
            var value = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
            return java.net.InetAddress.getByName(value);
        } catch (UnknownHostException error) {
            return null;
        }
    }

    private URI resolveLocation(URI current, String location) {
        if (Texts.isBlank(location)) {
            return null;
        }
        try {
            var resolved = current.resolve(new URI(location.strip()));
            if (!UrlSupport.isAbsoluteHttpUrl(resolved) || UrlSupport.hasUserInfo(resolved)) {
                return null;
            }
            return resolved;
        } catch (URISyntaxException | IllegalArgumentException error) {
            return null;
        }
    }

    private Mono<ProbeResult> classifyError(Throwable error) {
        if (hasCause(error, BlockedAddressException.class)) {
            return Mono.just(ProbeResult.unreachable(0, SafeHttpException.BLOCKED_ADDRESS));
        }
        var safeError = findCause(error, SafeHttpException.class);
        if (safeError != null) {
            var reachability = switch (safeError.reason()) {
                case SafeHttpException.INVALID_URL,
                    SafeHttpException.BLOCKED_ADDRESS -> Reachability.UNREACHABLE;
                default -> Reachability.UNVERIFIABLE;
            };
            return Mono.just(ProbeResult.of(reachability, 0, safeError.reason()));
        }
        if (hasCause(error, UnknownHostException.class)) {
            return Mono.just(ProbeResult.unreachable(0, "dns_failed"));
        }
        if (hasCause(error, TimeoutException.class)) {
            return Mono.just(ProbeResult.unverifiable(0, "timeout"));
        }
        return Mono.just(ProbeResult.unverifiable(0, "request_failed"));
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        return findCause(error, type) != null;
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            var cause = current.getCause();
            if (cause == current) {
                break;
            }
            current = cause;
            depth++;
        }
        return null;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    private static String header(String value) {
        if (Texts.isBlank(value)) {
            return null;
        }
        return value.strip();
    }

    private static Long parseContentLength(String value) {
        if (Texts.isBlank(value)) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value.strip());
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (Texts.isNotBlank(first)) {
            return first;
        }
        return Texts.isNotBlank(second) ? second : null;
    }

    /** Normalizes a media type to lowercase without parameters. */
    public static String normalizeContentType(String contentType) {
        if (Texts.isBlank(contentType)) {
            return null;
        }
        var normalized = contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    private record Target(boolean allowPrivate) {
    }

    private record RawResponse(int status, URI finalUri, String location, String contentType,
        String contentLength, String contentRange) {
    }
}
