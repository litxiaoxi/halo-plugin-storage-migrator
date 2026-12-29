package cn.litx.storagemigrator.http;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.support.ExternalUrlSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpRequest;
import run.halo.app.infra.ExternalUrlSupplier;

class SafeAttachmentHttpClientTest {

    private static HttpServer server;
    private static HttpServer otherServer;
    private static SafeAttachmentHttpClient client;

    private static ExternalUrlSupplier supplier(String origin) {
        return new ExternalUrlSupplier() {
            @Override
            public URI get() {
                return URI.create(origin);
            }

            @Override
            public URL getURL(HttpRequest request) {
                return null;
            }

            @Override
            public URL getRaw() {
                try {
                    return URI.create(origin).toURL();
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            }
        };
    }

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/ok", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, "HEAD".equals(exchange.getRequestMethod()) ? -1 : body.length);
            if (!"HEAD".equals(exchange.getRequestMethod())) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/missing", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/head-405", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            byte[] body = "abcdefgh".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.getResponseHeaders().set("Content-Range", "bytes 0-7/8");
            exchange.sendResponseHeaders(206, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/range-ignored", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            // Server ignores Range and returns the full 200 response.
            byte[] body = "0123456789".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/head-missing-headers-404", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/head-missing-headers-403", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "/ok");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-loop", exchange -> {
            exchange.getResponseHeaders().set("Location", "/redirect-loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/big", exchange -> {
            byte[] body = new byte[4096];
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/slow-body", exchange -> {
            byte[] body = "0123456789".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try {
                exchange.getResponseBody().write(body, 0, 5);
                exchange.getResponseBody().flush();
                Thread.sleep(600);
                exchange.getResponseBody().write(body, 5, 5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // The client may close the connection after the idle timeout.
            }
            exchange.close();
        });
        server.createContext("/redirect-file", exchange -> {
            exchange.getResponseHeaders().set("Location", "file:///etc/passwd");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-userinfo", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://user:pass@127.0.0.1:"
                + server.getAddress().getPort() + "/ok");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();

        otherServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        otherServer.setExecutor(Executors.newCachedThreadPool());
        otherServer.createContext("/other", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        otherServer.start();

        var origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new SafeAttachmentHttpClient(new ExternalUrlSupport(supplier(origin)));
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
        otherServer.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void siteOriginProbeClassifiesStatuses() {
        var ok = client.probe(base() + "/ok").block(Duration.ofSeconds(10));
        assertThat(ok).isNotNull();
        assertThat(ok.reachability()).as("ok result %s", ok).isEqualTo(Reachability.REACHABLE);

        var missing = client.probe(base() + "/missing").block(Duration.ofSeconds(10));
        assertThat(missing.reachability()).isEqualTo(Reachability.UNREACHABLE);
        assertThat(missing.statusCode()).isEqualTo(404);

        var head405 = client.probe(base() + "/head-405").block(Duration.ofSeconds(10));
        assertThat(head405.reachability()).isEqualTo(Reachability.REACHABLE);
    }

    @Test
    void checkLinkReadsHeadersWithoutConsumingRangeIgnoredBody() {
        var ok = client.checkLink(base() + "/ok").block(Duration.ofSeconds(10));
        assertThat(ok.reachability()).isEqualTo(Reachability.REACHABLE);
        assertThat(ok.contentLength()).isEqualTo(5L);
        assertThat(ok.contentType()).contains("text/plain");

        var range = client.checkLink(base() + "/head-405").block(Duration.ofSeconds(10));
        assertThat(range.reachability()).isEqualTo(Reachability.REACHABLE);
        assertThat(range.contentLength()).isEqualTo(8L);

        var ignored = client.checkLink(base() + "/range-ignored").block(Duration.ofSeconds(10));
        assertThat(ignored.reachability()).isEqualTo(Reachability.REACHABLE);
        assertThat(ignored.contentLength()).isEqualTo(10L);
    }

    @Test
    void checkLinkFallbackPreservesRangeClassification() {
        var missing = client.checkLink(base() + "/head-missing-headers-404")
            .block(Duration.ofSeconds(10));
        assertThat(missing.reachability()).isEqualTo(Reachability.UNREACHABLE);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.reason()).isEqualTo("http_404");

        var forbidden = client.checkLink(base() + "/head-missing-headers-403")
            .block(Duration.ofSeconds(10));
        assertThat(forbidden.reachability()).isEqualTo(Reachability.UNVERIFIABLE);
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(forbidden.reason()).isEqualTo("http_403");
    }

    @Test
    void streamEnforcesTotalTimeoutAcrossChunks() {
        var stream = client.openStream(base() + "/slow-body", 1024, Duration.ofSeconds(5),
                Duration.ofMillis(300))
            .flatMapMany(result -> result.body())
            .doOnNext(DataBufferUtils::release);
        reactor.test.StepVerifier.create(stream)
            .expectNextCount(1)
            .expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(SafeHttpException.class);
                assertThat(((SafeHttpException) error).reason())
                    .isEqualTo(SafeHttpException.TOTAL_TIMEOUT);
            })
            .verify(Duration.ofSeconds(10));
    }

    @Test
    void followsRedirectsWithinSiteOriginAndLimits() {
        var redirected = client.probe(base() + "/redirect").block(Duration.ofSeconds(10));
        assertThat(redirected.reachability()).isEqualTo(Reachability.REACHABLE);

        var loop = client.probe(base() + "/redirect-loop").block(Duration.ofSeconds(10));
        assertThat(loop.reachability()).isEqualTo(Reachability.UNVERIFIABLE);
        assertThat(loop.reason()).isEqualTo(SafeHttpException.TOO_MANY_REDIRECTS);
    }

    @Test
    void rejectsUserInfoAndNonHttpSchemes() {
        var userInfo = client.probe("http://user:pass@" + base().substring("http://".length()) + "/ok")
            .block(Duration.ofSeconds(10));
        assertThat(userInfo.reachability()).isEqualTo(Reachability.UNREACHABLE);
        assertThat(userInfo.reason()).isEqualTo(SafeHttpException.INVALID_URL);

        var file = client.probe("file:///etc/passwd").block(Duration.ofSeconds(10));
        assertThat(file.reachability()).isEqualTo(Reachability.UNREACHABLE);
    }

    @Test
    void rejectsLoopbackOutsideSiteOriginAndRedirectLeavingOrigin() {
        var otherPort = otherServer.getAddress().getPort();
        var otherClient = new SafeAttachmentHttpClient(new ExternalUrlSupport(
            supplier("http://example.com")));
        var blocked = otherClient.probe("http://127.0.0.1:" + otherPort + "/other")
            .block(Duration.ofSeconds(10));
        assertThat(blocked.reachability()).isEqualTo(Reachability.UNREACHABLE);
        assertThat(blocked.reason()).isEqualTo(SafeHttpException.BLOCKED_ADDRESS);

        // Hostnames resolving to loopback are validated by the DNS resolver.
        var blockedHostname = otherClient.probe("http://localhost:" + otherPort + "/other")
            .block(Duration.ofSeconds(10));
        assertThat(blockedHostname.reachability()).isEqualTo(Reachability.UNREACHABLE);
        assertThat(blockedHostname.reason()).isEqualTo(SafeHttpException.BLOCKED_ADDRESS);

        // A redirect from the site origin to another loopback port (different
        // origin) must lose the exception and be rejected.
        var crossOriginServer = createCrossOriginRedirectServer();
        try {
            var crossPort = crossOriginServer.getAddress().getPort();
            var crossOrigin = "http://127.0.0.1:" + crossPort;
            var redirectClient = new SafeAttachmentHttpClient(new ExternalUrlSupport(
                supplier(crossOrigin)));
            var result = redirectClient.probe(crossOrigin + "/redirect-out")
                .block(Duration.ofSeconds(10));
            assertThat(result.reachability()).isEqualTo(Reachability.UNREACHABLE);
            assertThat(result.reason()).isEqualTo(SafeHttpException.BLOCKED_ADDRESS);
        } finally {
            crossOriginServer.stop(0);
        }
    }

    @Test
    void enforcesRequestTimeoutAndStreamIdleTimeout() {
        var slow = client.probe(base() + "/slow", Duration.ofMillis(150))
            .block(Duration.ofSeconds(10));
        assertThat(slow.reachability()).isEqualTo(Reachability.UNVERIFIABLE);
        assertThat(slow.reason()).isEqualTo("timeout");

        var stream = client.openStream(base() + "/slow-body", 1024, Duration.ofMillis(150),
                Duration.ofSeconds(5))
            .flatMapMany(result -> result.body())
            .doOnNext(DataBufferUtils::release);
        reactor.test.StepVerifier.create(stream)
            .expectNextCount(1)
            .expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(SafeHttpException.class);
                assertThat(((SafeHttpException) error).reason())
                    .isEqualTo(SafeHttpException.IDLE_TIMEOUT);
            })
            .verify(Duration.ofSeconds(10));
    }

    @Test
    void rejectsRedirectToUserInfoOrNonHttpScheme() {
        var fileRedirect = client.probe(base() + "/redirect-file")
            .block(Duration.ofSeconds(10));
        assertThat(fileRedirect.reachability()).isEqualTo(Reachability.UNVERIFIABLE);
        assertThat(fileRedirect.reason()).isEqualTo(SafeHttpException.INVALID_REDIRECT);

        var userInfoRedirect = client.probe(base() + "/redirect-userinfo")
            .block(Duration.ofSeconds(10));
        assertThat(userInfoRedirect.reachability()).isEqualTo(Reachability.UNVERIFIABLE);
        assertThat(userInfoRedirect.reason()).isEqualTo(SafeHttpException.INVALID_REDIRECT);
    }

    @Test
    void openStreamRejectsRedirectLeavingSiteOrigin() {
        var crossOriginServer = createCrossOriginRedirectServer();
        try {
            var crossPort = crossOriginServer.getAddress().getPort();
            var crossOrigin = "http://127.0.0.1:" + crossPort;
            var redirectClient = new SafeAttachmentHttpClient(new ExternalUrlSupport(
                supplier(crossOrigin)));
            reactor.test.StepVerifier.create(
                    redirectClient.openStream(crossOrigin + "/redirect-out", 1024,
                        Duration.ofSeconds(2), Duration.ofSeconds(5)))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(SafeHttpException.class);
                    assertThat(((SafeHttpException) error).reason())
                        .isEqualTo(SafeHttpException.BLOCKED_ADDRESS);
                })
                .verify(Duration.ofSeconds(10));
        } finally {
            crossOriginServer.stop(0);
        }
    }

    private static HttpServer createCrossOriginRedirectServer() {
        try {
            var redirectServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            redirectServer.createContext("/redirect-out", exchange -> {
                exchange.getResponseHeaders().set("Location",
                    "http://127.0.0.1:" + otherServer.getAddress().getPort() + "/other");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            redirectServer.start();
            return redirectServer;
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    @Test
    void openStreamEnforcesMaxBytesAndStreams() {
        var ok = client.openStream(base() + "/ok", 1024, Duration.ofSeconds(5),
                Duration.ofSeconds(10))
            .block(Duration.ofSeconds(10));
        assertThat(ok).isNotNull();
        assertThat(ok.statusCode()).isEqualTo(200);
        var bytes = ok.body().map(buffer -> {
            try {
                return buffer.readableByteCount();
            } finally {
                DataBufferUtils.release(buffer);
            }
        }).reduce(0, Integer::sum).block(Duration.ofSeconds(10));
        assertThat(bytes).isEqualTo(5);

        var bigStream = client.openStream(base() + "/big", 100, Duration.ofSeconds(5),
                Duration.ofSeconds(10))
            .flatMapMany(result -> result.body())
            .doOnNext(DataBufferUtils::release);
        reactor.test.StepVerifier.create(bigStream)
            .expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(SafeHttpException.class);
                assertThat(((SafeHttpException) error).reason())
                    .isEqualTo(SafeHttpException.MAX_BYTES_EXCEEDED);
            })
            .verify(Duration.ofSeconds(10));
    }
}
