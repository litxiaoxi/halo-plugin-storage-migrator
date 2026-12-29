package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.support.SharedStorageObjectMatcher.StorageObjectRef;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpRequest;
import run.halo.app.infra.ExternalUrlSupplier;

class SupportUtilitiesTest {

    @Test
    void sha256DigestMatchesKnownVector() {
        assertThat(Digests.sha256Hex("abc"))
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(Digests.sha256Hex("")).isEqualTo(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(Digests.sha256Hex((String) null)).isNull();
    }

    @Test
    void idsAreShortPrefixedAndDnsSafe() {
        var first = Ids.shortId();
        var second = Ids.shortId();
        assertThat(first).matches("[0-9a-z]{12}");
        assertThat(second).matches("[0-9a-z]{12}").isNotEqualTo(first);
        assertThat(Ids.named("job")).matches("job-[0-9a-z]{12}");
        assertThat(Ids.named("")).matches("[0-9a-z]{12}");
        assertThat(Ids.traceId()).matches("[0-9a-z]{16}");
    }

    @Test
    void timesFormatRfc3339Utc() {
        var instant = Instant.parse("2026-12-25T10:30:00Z");
        assertThat(Times.format(instant)).isEqualTo("2026-12-25T10:30:00Z");
        assertThat(Times.format(instant.plusMillis(123))).isEqualTo("2026-12-25T10:30:00.123Z");
        assertThat(Times.parse("2026-12-25T10:30:00Z")).isEqualTo(instant);
        assertThat(Times.format(null)).isNull();
        assertThat(Times.parse(" ")).isNull();
    }

    @Test
    void haloJsonRoundTripsAndPreservesTypes() {
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("apiVersion", "storage-migrator.litx.cn/v1alpha1");
        data.put("kind", "MigrationLock");
        data.put("metadata", Map.of("name", "migration-lock", "version", 42L));
        var json = HaloJson.toJson(data);
        var node = HaloJson.readTree(json);
        assertThat(node.get("metadata").get("version").isIntegralNumber()).isTrue();
        var map = HaloJson.toMap(data);
        assertThat(map).isEqualTo(data);
        assertThat(HaloJson.mutableCopy(null)).isEmpty();
        assertThat(HaloJson.deepCopy(null)).isNull();
    }

    @Test
    void urlSupportNormalizesOriginsAndRejectsUserInfo() {
        var http = URI.create("http://Example.com:80/upload/a.png");
        var https = URI.create("https://example.com/upload/a.png");
        var explicitHttps = URI.create("https://example.com:443/upload/a.png");
        var otherPort = URI.create("https://example.com:8443/upload/a.png");

        assertThat(UrlSupport.sameOrigin(http, URI.create("http://example.com/b"))).isTrue();
        assertThat(UrlSupport.sameOrigin(https, explicitHttps)).isTrue();
        assertThat(UrlSupport.sameOrigin(https, http)).isFalse();
        assertThat(UrlSupport.sameOrigin(https, otherPort)).isFalse();
        assertThat(UrlSupport.originString(explicitHttps)).isEqualTo("https://example.com");
        assertThat(UrlSupport.originString(URI.create("http://example.com:8080/x")))
            .isEqualTo("http://example.com:8080");
        assertThat(UrlSupport.hasUserInfo(URI.create("https://user:pass@example.com/a"))).isTrue();
        assertThat(UrlSupport.hasUserInfo(https)).isFalse();
        assertThat(UrlSupport.isAbsoluteHttpUrl(URI.create("file:///etc/passwd"))).isFalse();
        assertThat(UrlSupport.stripQueryAndFragment("https://a.com/x.png?y=1#z")).isEqualTo("https://a.com/x.png");
        assertThat(UrlSupport.parse("http://example.com/x").isPresent()).isTrue();
        assertThat(UrlSupport.parse("not a url ::")).isEmpty();
    }

    @Test
    void externalUrlSupportPrefersRawAndTreatsSlashAsUnavailable() {
        var rawSupplier = new StubExternalUrlSupplier(
            URI.create("https://cdn.example.com/"), URI.create("https://cdn.example.com/"), "/");
        var rawSupport = new ExternalUrlSupport(rawSupplier);
        assertThat(rawSupport.siteOrigin()).contains(URI.create("https://cdn.example.com"));
        assertThat(rawSupport.resolveAbsolute("/upload/a.png"))
            .contains("https://cdn.example.com/upload/a.png");
        assertThat(rawSupport.resolveAbsolute("upload/a.png"))
            .contains("https://cdn.example.com/upload/a.png");
        assertThat(rawSupport.resolveAbsolute("https://other.example.com/upload/a.png"))
            .contains("https://other.example.com/upload/a.png");
        assertThat(rawSupport.resolveAbsolute("file:///etc/passwd")).isEmpty();
        assertThat(rawSupport.resolveAbsolute(" ")).isEmpty();
        assertThat(rawSupport.isSiteOrigin(URI.create("https://cdn.example.com:443/x"))).isTrue();
        assertThat(rawSupport.isSiteOrigin("http://cdn.example.com/x")).isFalse();
    }

    @Test
    void externalUrlSupportFallsBackToResolvedWhenRawMissing() {
        var supplier = new StubExternalUrlSupplier(
            null, URI.create("https://blog.example.com/"), "/");
        var support = new ExternalUrlSupport(supplier);
        assertThat(support.siteOrigin()).contains(URI.create("https://blog.example.com"));
        assertThat(support.resolveAbsolute("/upload/a.png")).contains("https://blog.example.com/upload/a.png");
    }

    @Test
    void relativeUrlFailsWithoutAbsoluteExternalAddress() {
        var slashSupplier = new StubExternalUrlSupplier(null, URI.create("/"), "/");
        var support = new ExternalUrlSupport(slashSupplier);
        assertThat(support.siteOrigin()).isEmpty();
        assertThat(support.resolveAbsolute("/upload/a.png")).isEmpty();
        assertThat(support.resolveAbsolute("https://cdn.example.com/a.png"))
            .contains("https://cdn.example.com/a.png");
        assertThat(support.isSiteOrigin("https://cdn.example.com/a.png")).isFalse();
    }

    @Test
    void textsHelpersHandleBlankValues() {
        assertThat(Texts.isBlank(null)).isTrue();
        assertThat(Texts.isBlank(" \t")).isTrue();
        assertThat(Texts.isNotBlank("a")).isTrue();
        assertThat(Texts.trimToNull("  x  ")).isEqualTo("x");
        assertThat(Texts.trimToNull("  ")).isNull();
        assertThat(Texts.defaultIfBlank(" ", "fallback")).isEqualTo("fallback");
        assertThat(Texts.firstNonBlank(null, "", "b", "c")).isEqualTo("b");
        assertThat(Texts.truncate("abcdef", 3)).isEqualTo("abc");
        assertThat(Texts.truncate(null, 3)).isEmpty();
        assertThat(Texts.truncateToNull(null, 3)).isNull();
    }

    @Test
    void storageObjectRefOfAttachmentReadsAnnotations() {
        var attachment = new run.halo.app.core.extension.attachment.Attachment();
        var metadata = new run.halo.app.extension.Metadata();
        metadata.setAnnotations(Map.of("storage.halo.run/local-relative-path", "upload/a.png"));
        attachment.setMetadata(metadata);
        var ref = StorageObjectRef.of("p1", "local", attachment);
        assertThat(ref.annotations()).containsEntry("storage.halo.run/local-relative-path", "upload/a.png");
    }

    private static final class StubExternalUrlSupplier implements ExternalUrlSupplier {

        private final URI raw;
        private final URI resolved;

        private StubExternalUrlSupplier(URI raw, URI resolved, String ignoredRawValue) {
            this.raw = raw;
            this.resolved = resolved;
        }

        @Override
        public URI get() {
            return resolved;
        }

        @Override
        public URL getURL(HttpRequest request) {
            return null;
        }

        @Override
        public URL getRaw() {
            if (raw == null) {
                return null;
            }
            try {
                return raw.toURL();
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        }
    }
}
