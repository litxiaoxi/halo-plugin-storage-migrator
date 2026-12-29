package cn.litx.storagemigrator.match;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class UrlMatcherTest {

    private static final Optional<URI> SITE = Optional.of(URI.create("https://site.example.com"));

    private static UrlMatcher matcherOf(String attachmentName, String... urls) {
        var builder = new UrlPatternBuilder(SITE);
        var map = new LinkedHashMap<String, List<String>>();
        map.put(attachmentName, List.of(urls));
        return UrlMatcher.of(builder.build(map));
    }

    @Test
    void matchesAbsoluteRelativeQueryAndSrcset() {
        var matcher = matcherOf("att-1", "https://site.example.com/upload/cover.png?v=1");
        assertThat(matcher.count("img https://site.example.com/upload/cover.png?v=1 end")
            .replacements()).isEqualTo(1);
        assertThat(matcher.count("img /upload/cover.png?v=1 end").replacements()).isEqualTo(1);
        assertThat(matcher.count("<img src=\"https://site.example.com/upload/cover.png?v=1\">")
            .replacements()).isEqualTo(1);
        assertThat(matcher.count("srcset=\"/upload/cover.png?v=1 1x, /other.png 2x\"")
            .replacements()).isEqualTo(1);
    }

    @Test
    void matchesPercentEncodedHtmlEntityAndJsonEscapedForms() {
        var matcher = matcherOf("att-1", "https://cdn.example.com/a b.png?x=1&y=2");
        assertThat(matcher.count("https://cdn.example.com/a b.png?x=1&y=2").replacements())
            .isEqualTo(1);
        assertThat(matcher.count(
            "https%3A%2F%2Fcdn.example.com%2Fa%20b.png%3Fx%3D1%26y%3D2").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("https://cdn.example.com/a b.png?x=1&amp;y=2").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("https:\\/\\/cdn.example.com\\/a b.png?x=1&y=2").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("&#x2F;upload&#x2F;a.jpg").replacements()).isZero();
    }

    @Test
    void matchesSlashHtmlEntityForms() {
        var matcher = matcherOf("att-1", "https://site.example.com/upload/a.jpg");
        assertThat(matcher.count("href=\"&#x2F;upload&#x2F;a.jpg\"").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("href=\"&#47;upload&#47;a.jpg\"").replacements())
            .isEqualTo(1);
    }

    @Test
    void boundaryRulesRejectAdjacentNameCharacters() {
        var matcher = matcherOf("att-1", "https://site.example.com/upload/a.jpg");
        assertThat(matcher.count("/upload/a.jpg.webp").replacements()).isZero();
        assertThat(matcher.count("notexample.com/upload/a.jpg").replacements()).isZero();
        assertThat(matcher.count("/upload/a.jpg2").replacements()).isZero();
        assertThat(matcher.count("(/upload/a.jpg)").replacements()).isEqualTo(1);
        assertThat(matcher.count("/upload/a.jpg?x=1").replacements()).isEqualTo(1);
        assertThat(matcher.count("/upload/a.jpg#frag").replacements()).isEqualTo(1);
        assertThat(matcher.count("/upload/a.jpg, /upload/a.jpg").replacements()).isEqualTo(2);
    }

    @Test
    void longestPatternWinsAndNonOverlappingScan() {
        var builder = new UrlPatternBuilder(SITE);
        var map = new LinkedHashMap<String, List<String>>();
        map.put("att-1", List.of("https://cdn.example.com/a.jpg"));
        map.put("att-2", List.of("https://cdn.example.com/a.jpg?v=2"));
        var matcher = UrlMatcher.of(builder.build(map));
        var stats = matcher.count(
            "https://cdn.example.com/a.jpg?v=2 and https://cdn.example.com/a.jpg");
        assertThat(stats.replacements()).isEqualTo(2);
        assertThat(stats.byAttachment()).containsEntry("att-2", 1)
            .containsEntry("att-1", 1);
    }

    @Test
    void doesNotCrossProtocol() {
        var matcher = matcherOf("att-1", "/upload/a.jpg");
        assertThat(matcher.count("https://site.example.com/upload/a.jpg").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("http://site.example.com/upload/a.jpg").replacements())
            .isZero();
        assertThat(matcher.count("http://other.example.com/upload/a.jpg").replacements())
            .isZero();
    }

    @Test
    void literalSpecialCharactersAreNotRegex() {
        var matcher = matcherOf("att-1", "https://cdn.example.com/a(1).png");
        assertThat(matcher.count("https://cdn.example.com/a(1).png").replacements())
            .isEqualTo(1);
        assertThat(matcher.count("https://cdn.example.com/a1.png").replacements()).isZero();
    }

    @Test
    void canonicalizeCompletesRelativeAndNormalizesHost() {
        var builder = new UrlPatternBuilder(SITE);
        assertThat(builder.canonicalize("/upload/a.jpg"))
            .isEqualTo("https://site.example.com/upload/a.jpg");
        assertThat(builder.canonicalize("HTTPS://SITE.EXAMPLE.COM:443/upload/a.jpg"))
            .isEqualTo("https://site.example.com/upload/a.jpg");
        assertThat(builder.canonicalize("http://site.example.com/upload/a.jpg"))
            .isEqualTo("http://site.example.com/upload/a.jpg");
    }
}
