package cn.litx.storagemigrator.match;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class UrlReplacerTest {

    private static final String OLD = "https://blog.example.com/upload/old/a.jpg";
    private static final String NEW = "https://blog.example.com/upload/new/b.jpg";

    private static UrlReplacer replacer(UrlReplacement... replacements) {
        var builder = new UrlPatternBuilder(Optional.of(URI.create("https://blog.example.com")));
        return UrlReplacer.of(builder, List.of(replacements));
    }

    @Test
    void replacesAbsoluteAndRecordsAttachmentStats() {
        var replacer = replacer(new UrlReplacement(OLD, NEW, "att-old"));

        var result = replacer.replace("cover: " + OLD + " and " + OLD + "?w=100");

        assertThat(result.text())
            .isEqualTo("cover: " + NEW + " and " + NEW + "?w=100");
        assertThat(result.stats().replacements()).isEqualTo(2);
        assertThat(result.stats().byAttachment()).containsEntry("att-old", 2);
    }

    @Test
    void replacesRelativeOccurrenceInRawForm() {
        var replacer = replacer(new UrlReplacement(OLD,
            "/upload/new/b.jpg", "att-old"));

        var result = replacer.replace("src=\"/upload/old/a.jpg\"");

        assertThat(result.text()).isEqualTo("src=\"/upload/new/b.jpg\"");
    }

    @Test
    void writesBackSameEncodingFormForPercentEncoded() {
        var oldEncoded = UrlPatternBuilder.percentEncode(OLD);
        var newEncoded = UrlPatternBuilder.percentEncode(NEW);
        var replacer = replacer(new UrlReplacement(OLD, NEW, "att-old"));

        var result = replacer.replace("redirect=" + oldEncoded + "&x=1");

        assertThat(result.text()).isEqualTo("redirect=" + newEncoded + "&x=1");
    }

    @Test
    void writesBackSameEncodingFormForHtmlEntitiesJsonAndSlashEntities() {
        var oldQuery = "https://blog.example.com/upload/old/a.jpg?a=1&b=2";
        var newQuery = "https://blog.example.com/upload/new/b.jpg?c=3&d=4";
        var replacer = replacer(new UrlReplacement(oldQuery, newQuery, "att-old"));

        assertThat(replacer.replace("<a href=\"" + UrlPatternBuilder.htmlEscape(oldQuery) + "\">")
            .text())
            .contains(UrlPatternBuilder.htmlEscape(newQuery));

        var slashReplacer = replacer(new UrlReplacement(OLD, NEW, "att-old"));
        assertThat(slashReplacer.replace(OLD.replace("/", "&#x2F;")).text())
            .isEqualTo(NEW.replace("/", "&#x2F;"));
        assertThat(slashReplacer.replace(OLD.replace("/", "&#47;")).text())
            .isEqualTo(NEW.replace("/", "&#47;"));
        assertThat(slashReplacer.replace(OLD.replace("/", "\\/")).text())
            .isEqualTo(NEW.replace("/", "\\/"));
    }

    @Test
    void respectsBoundaries() {
        var replacer = replacer(new UrlReplacement(OLD, NEW, "att-old"));

        assertThat(replacer.replace("/upload/old/a.jpg.webp").text())
            .isEqualTo("/upload/old/a.jpg.webp");
        assertThat(replacer.replace("notexample.com/upload/old/a.jpg").text())
            .isEqualTo("notexample.com/upload/old/a.jpg");
        assertThat(replacer.replace("prefix" + OLD).text()).isEqualTo("prefix" + OLD);
        assertThat(replacer.replace("(" + OLD + ")").text()).isEqualTo("(" + NEW + ")");
        assertThat(replacer.replace(OLD + "#frag").text()).isEqualTo(NEW + "#frag");
    }

    @Test
    void mergesSuffixQueryWithExistingQueryUsingAmpersand() {
        var newWithQuery = "https://cdn.example.com/n.jpg?token=1";
        var replacer = replacer(new UrlReplacement(OLD, newWithQuery, "att-old"));

        assertThat(replacer.replace("img:" + OLD + "?w=100&h=50").text())
            .isEqualTo("img:https://cdn.example.com/n.jpg?token=1&w=100&h=50");
        assertThat(replacer.replace("img:" + OLD + "#top").text())
            .isEqualTo("img:https://cdn.example.com/n.jpg?token=1#top");
    }

    @Test
    void keepsOnlyOneFragmentWhenNewUrlHasFragment() {
        var newWithFragment = "https://cdn.example.com/n.jpg?token=1#version";
        var replacer = replacer(new UrlReplacement(OLD, newWithFragment, "att-old"));

        assertThat(replacer.replace(OLD + "#top").text())
            .isEqualTo("https://cdn.example.com/n.jpg?token=1#top");
        assertThat(replacer.replace(OLD + "?w=1#top").text())
            .isEqualTo("https://cdn.example.com/n.jpg?token=1&w=1#top");
        assertThat(replacer.replace(OLD).text())
            .isEqualTo("https://cdn.example.com/n.jpg?token=1#version");
    }

    @Test
    void prefersLongestPatternAtSameStart() {
        var longer = "https://blog.example.com/upload/old/a.jpg?size=large";
        var longerNew = "https://blog.example.com/upload/new/large.jpg";
        var replacer = replacer(
            new UrlReplacement(OLD, NEW, "att-old"),
            new UrlReplacement(longer, longerNew, "att-old"));

        var result = replacer.replace(OLD + "?size=large for " + OLD);

        assertThat(result.text()).isEqualTo(longerNew + " for " + NEW);
        assertThat(result.stats().replacements()).isEqualTo(2);
    }

    @Test
    void doesNotChainReplacementsWithinOnePass() {
        var middle = "https://blog.example.com/upload/mid.jpg";
        var finalUrl = "https://blog.example.com/upload/final.jpg";
        var replacer = replacer(
            new UrlReplacement(OLD, middle, "att-old"),
            new UrlReplacement(middle, finalUrl, "att-old"));

        assertThat(replacer.replace("x " + OLD + " y").text())
            .isEqualTo("x " + middle + " y");
        assertThat(replacer.replace("x " + middle + " y").text())
            .isEqualTo("x " + finalUrl + " y");
    }

    @Test
    void ignoresIdenticalMapping() {
        var builder = new UrlPatternBuilder(Optional.empty());
        var replacer = UrlReplacer.of(builder,
            List.of(new UrlReplacement(OLD, OLD, "att-old")));

        assertThat(replacer.isEmpty()).isTrue();
        assertThat(replacer.replace(OLD).text()).isEqualTo(OLD);
    }
}
