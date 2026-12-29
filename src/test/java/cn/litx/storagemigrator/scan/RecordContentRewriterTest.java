package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.match.UrlReplacement;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.support.Digests;
import cn.litx.storagemigrator.support.HaloJson;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RecordContentRewriterTest {

    private static final String OLD = "https://old.example.com/upload/a.jpg";
    private static final String NEW = "https://new.example.com/upload/b.jpg";

    private static UrlReplacer replacer() {
        return UrlReplacer.of(new UrlPatternBuilder(Optional.empty()),
            List.of(new UrlReplacement(OLD, NEW, "att-old")));
    }

    @Test
    void rewritesOnlyStringValuesAndKeepsIdentityFields() {
        var labels = new LinkedHashMap<String, Object>();
        labels.put(OLD, "value");
        labels.put("link", OLD);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "post-1");
        metadata.put("version", 42L);
        metadata.put("deletionTimestamp", null);
        metadata.put("labels", labels);
        metadata.put("annotations", Map.of("note", "see " + OLD));
        var spec = new LinkedHashMap<String, Object>();
        spec.put("title", "Title without url");
        spec.put("cover", OLD);
        var excerpt = new LinkedHashMap<String, Object>();
        excerpt.put("raw", "twice " + OLD + " and " + OLD);
        spec.put("excerpt", excerpt);
        spec.put("htmlMetas", List.of(Map.of("name", "og:image", "content", OLD)));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", metadata);
        data.put("spec", spec);

        var result = RecordContentRewriter.rewrite(data, replacer());

        assertThat(result.changed()).isTrue();
        assertThat(result.totalReplacements()).isEqualTo(6);
        var rewritten = result.data();
        assertThat(rewritten.get("apiVersion")).isEqualTo("content.halo.run/v1alpha1");
        assertThat(rewritten.get("kind")).isEqualTo("Post");
        var rewrittenMetadata = (Map<?, ?>) rewritten.get("metadata");
        assertThat(rewrittenMetadata.get("name")).isEqualTo("post-1");
        assertThat(rewrittenMetadata.get("version")).isEqualTo(42L);
        var rewrittenLabels = (Map<?, ?>) rewrittenMetadata.get("labels");
        // Key names are never rewritten.
        assertThat(rewrittenLabels.containsKey(OLD)).isTrue();
        assertThat(rewrittenLabels.get("link")).isEqualTo(NEW);
        var rewrittenSpec = (Map<?, ?>) rewritten.get("spec");
        assertThat(rewrittenSpec.get("title")).isEqualTo("Title without url");
        assertThat(rewrittenSpec.get("cover")).isEqualTo(NEW);
        assertThat(((Map<?, ?>) rewrittenSpec.get("excerpt")).get("raw"))
            .isEqualTo("twice " + NEW + " and " + NEW);

        assertThat(result.fields()).extracting(FieldRewrite::path).containsExactlyInAnyOrder(
            "/metadata/labels/link", "/metadata/annotations/note", "/spec/cover",
            "/spec/excerpt/raw", "/spec/htmlMetas/0/content");
        var cover = result.fields().stream()
            .filter(field -> field.path().equals("/spec/cover")).findFirst().orElseThrow();
        assertThat(cover.replacements()).isEqualTo(1);
        assertThat(cover.attachmentNames()).containsExactly("att-old");
        assertThat(cover.beforeHash()).isEqualTo(Digests.sha256Hex(OLD));
        assertThat(cover.afterHash()).isEqualTo(Digests.sha256Hex(NEW));
        var raw = result.fields().stream()
            .filter(field -> field.path().equals("/spec/excerpt/raw")).findFirst().orElseThrow();
        assertThat(raw.replacements()).isEqualTo(2);
        // Input map untouched.
        assertThat(((Map<?, ?>) spec).get("cover")).isEqualTo(OLD);
    }

    @Test
    void rewritesSnapshotBaseContent() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Snapshot");
        data.put("metadata", Map.of("name", "snap-1",
            "annotations", Map.of("content.halo.run/keep-raw", "true")));
        data.put("spec", Map.of("rawPatch", "img: " + OLD,
            "contentPatch", "<p><img src=\"" + OLD + "\"></p>"));

        var result = RecordContentRewriter.rewrite(data, replacer());

        assertThat(result.totalReplacements()).isEqualTo(2);
        var spec = (Map<?, ?>) result.data().get("spec");
        assertThat(spec.get("rawPatch")).isEqualTo("img: " + NEW);
        assertThat(spec.get("contentPatch")).isEqualTo("<p><img src=\"" + NEW + "\"></p>");
        assertThat(result.fields()).extracting(FieldRewrite::path)
            .containsExactlyInAnyOrder("/spec/rawPatch", "/spec/contentPatch");
    }

    @Test
    void rewritesSnapshotDiffStructurallyPreservingFieldOrderAndTypes() {
        var diff = "[{\"source\":{\"position\":0,\"lines\":[\"line one " + OLD
            + "\"],\"changePosition\":1},"
            + "\"target\":{\"position\":1,\"lines\":[\"new line " + OLD
            + "\",\"plain\"],\"changePosition\":2},\"type\":\"CHANGE\"}]";
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Snapshot");
        data.put("metadata", Map.of("name", "snap-2"));
        var spec = new LinkedHashMap<String, Object>();
        spec.put("rawPatch", diff);
        data.put("spec", spec);

        var result = RecordContentRewriter.rewrite(data, replacer());

        assertThat(result.totalReplacements()).isEqualTo(2);
        var rewrittenPatch = (String) ((Map<?, ?>) result.data().get("spec")).get("rawPatch");
        assertThat(rewrittenPatch).doesNotContain(OLD).contains(NEW);
        var node = HaloJson.readTree(rewrittenPatch);
        assertThat(node.isArray()).isTrue();
        var element = node.get(0);
        var names = new ArrayList<String>();
        element.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("source", "target", "type");
        assertThat(element.get("source").get("lines").get(0).asText())
            .isEqualTo("line one " + NEW);
        assertThat(element.get("source").get("changePosition").asInt()).isEqualTo(1);
        assertThat(element.get("target").get("lines").get(1).asText()).isEqualTo("plain");
        assertThat(element.get("type").asText()).isEqualTo("CHANGE");
        var sourceNames = new ArrayList<String>();
        element.get("source").fieldNames().forEachRemaining(sourceNames::add);
        assertThat(sourceNames).containsExactly("position", "lines", "changePosition");
    }

    @Test
    void rewritesNestedJsonStringsAsValidEscapedJson() {
        var nested = "{\"theme\":{\"logo\":\"" + OLD
            + "\",\"cdata\":{\"img\":\"" + OLD + "\"}},\"list\":[\"x " + OLD + "\"]}";
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1");
        data.put("kind", "ConfigMap");
        data.put("metadata", Map.of("name", "theme-config"));
        data.put("data", Map.of("default", nested));

        var result = RecordContentRewriter.rewrite(data, replacer());

        assertThat(result.fields()).extracting(FieldRewrite::path).containsExactly("/data/default");
        assertThat(result.fields().get(0).replacements()).isEqualTo(3);
        var rewritten = (String) ((Map<?, ?>) result.data().get("data")).get("default");
        var parsed = HaloJson.readTree(rewritten);
        assertThat(parsed.get("theme").get("logo").asText()).isEqualTo(NEW);
        assertThat(parsed.get("theme").get("cdata").get("img").asText()).isEqualTo(NEW);
        assertThat(parsed.get("list").get(0).asText()).isEqualTo("x " + NEW);
        assertThat(result.fields().get(0).afterHash()).isEqualTo(Digests.sha256Hex(rewritten));
    }

    @Test
    void leavesRecordsWithoutReferencesUnchanged() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1");
        data.put("kind", "ConfigMap");
        data.put("metadata", Map.of("name", "c1"));
        data.put("data", Map.of("default", "no url here", "other", "{\"a\":\"b\"}"));

        var result = RecordContentRewriter.rewrite(data, replacer());

        assertThat(result.changed()).isFalse();
        assertThat(result.fields()).isEmpty();
    }

    @Test
    void lookupReadsJsonPointerPaths() {
        var data = new LinkedHashMap<String, Object>();
        data.put("spec", Map.of("cover", OLD,
            "excerpt", Map.of("raw", "x"),
            "list", List.of(Map.of("name", "a"), "str")));

        assertThat(RecordContentRewriter.lookup(data, "/spec/cover").value()).isEqualTo(OLD);
        assertThat(RecordContentRewriter.lookup(data, "/spec/cover").present()).isTrue();
        assertThat(RecordContentRewriter.lookup(data, "/spec/list/0/name").value())
            .isEqualTo("a");
        assertThat(RecordContentRewriter.lookup(data, "/spec/list/0").string()).isFalse();
        assertThat(RecordContentRewriter.lookup(data, "/spec/missing").present()).isFalse();
        assertThat(RecordContentRewriter.lookup(data, "/spec/list/9").present()).isFalse();
    }

    @Test
    void rewritePathsTouchesOnlySelectedPointersOnACopy() {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "post-1");
        metadata.put("annotations", new LinkedHashMap<>(Map.of("example/payload",
            "{\"cover\":\"" + OLD + "\"}")));
        var spec = new LinkedHashMap<String, Object>();
        spec.put("cover", OLD);
        spec.put("other", OLD);
        spec.put("list", new ArrayList<>(List.of(OLD, "skip")));
        spec.put("count", 5);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", metadata);
        data.put("spec", spec);

        var result = RecordContentRewriter.rewritePaths(data,
            List.of("/spec/cover", "/spec/list/0", "/metadata/annotations/example~1payload",
                "/spec/missing", "/spec/count"), replacer());

        assertThat(result.changed()).isTrue();
        assertThat(result.replacements()).isEqualTo(3);
        var rewrittenSpec = (Map<?, ?>) result.data().get("spec");
        assertThat(rewrittenSpec.get("cover")).isEqualTo(NEW);
        assertThat(rewrittenSpec.get("other")).isEqualTo(OLD);
        assertThat(((List<?>) rewrittenSpec.get("list")).get(0)).isEqualTo(NEW);
        assertThat(((List<?>) rewrittenSpec.get("list")).get(1)).isEqualTo("skip");
        assertThat(rewrittenSpec.get("count")).isEqualTo(5);
        @SuppressWarnings("unchecked")
        var annotations = (Map<String, Object>) ((Map<String, Object>) result.data()
            .get("metadata")).get("annotations");
        assertThat(HaloJson.readTree((String) annotations.get("example/payload"))
            .get("cover").asText()).isEqualTo(NEW);
        // Input data is never mutated.
        assertThat(((Map<?, ?>) data.get("spec")).get("cover")).isEqualTo(OLD);
    }

    @Test
    void rewritePathsHandlesSnapshotDiffStructurally() {
        var diff = "[{\"source\":{\"position\":0,\"lines\":[\"line " + OLD + "\"],"
            + "\"changePosition\":2},\"target\":{\"position\":0,\"lines\":[\"line "
            + NEW + "\"],\"changePosition\":3},\"type\":\"CHANGE\"}]";
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Snapshot");
        data.put("metadata", Map.of("name", "snap-1"));
        data.put("spec", Map.of("rawPatch", diff, "other", OLD));

        var result = RecordContentRewriter.rewritePaths(data, List.of("/spec/rawPatch"), replacer());

        assertThat(result.replacements()).isEqualTo(1);
        var rewritten = (String) ((Map<?, ?>) result.data().get("spec")).get("rawPatch");
        var node = HaloJson.readTree(rewritten);
        assertThat(node.isArray()).isTrue();
        assertThat(node.get(0).get("source").get("lines").get(0).asText())
            .isEqualTo("line " + NEW);
        assertThat(node.get(0).get("source").get("changePosition").asInt()).isEqualTo(2);
        assertThat(node.get(0).get("target").get("lines").get(0).asText())
            .isEqualTo("line " + NEW);
        assertThat(node.get(0).get("target").get("changePosition").asInt()).isEqualTo(3);
        assertThat(((Map<?, ?>) result.data().get("spec")).get("other")).isEqualTo(OLD);
    }

    @Test
    void rewritesUserAvatarAnnotationAttachmentNames() {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "admin");
        metadata.put("annotations", new LinkedHashMap<>(Map.of(
            "halo.run/avatar-attachment-name", "att-old",
            "halo.run/last-avatar-attachment-name", "att-old")));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "User");
        data.put("metadata", metadata);
        data.put("spec", new LinkedHashMap<>(Map.of("avatar", OLD)));
        var replacer = UrlReplacer.of(new UrlPatternBuilder(Optional.empty()),
            List.of(new UrlReplacement(OLD, NEW, "att-old")),
            Map.of("att-old", "att-new"));

        var result = RecordContentRewriter.rewrite(data, replacer);

        assertThat(result.totalReplacements()).isEqualTo(3);
        var rewrittenMetadata = (Map<?, ?>) result.data().get("metadata");
        var rewrittenAnnotations = (Map<?, ?>) rewrittenMetadata.get("annotations");
        assertThat(rewrittenAnnotations.get("halo.run/avatar-attachment-name"))
            .isEqualTo("att-new");
        assertThat(rewrittenAnnotations.get("halo.run/last-avatar-attachment-name"))
            .isEqualTo("att-new");
        assertThat(((Map<?, ?>) result.data().get("spec")).get("avatar")).isEqualTo(NEW);
        assertThat(result.fields()).extracting(FieldRewrite::path).containsExactlyInAnyOrder(
            "/metadata/annotations/halo.run~1avatar-attachment-name",
            "/metadata/annotations/halo.run~1last-avatar-attachment-name", "/spec/avatar");
        var annotation = result.fields().stream()
            .filter(field -> field.path().equals(
                "/metadata/annotations/halo.run~1avatar-attachment-name"))
            .findFirst().orElseThrow();
        assertThat(annotation.attachmentNames()).containsExactly("att-old");
        assertThat(annotation.beforeHash()).isEqualTo(Digests.sha256Hex("att-old"));
        assertThat(annotation.afterHash()).isEqualTo(Digests.sha256Hex("att-new"));
        // Input map untouched.
        assertThat(((Map<?, ?>) ((Map<?, ?>) metadata.get("annotations")))
            .get("halo.run/avatar-attachment-name")).isEqualTo("att-old");
    }

    @Test
    void rewritePathsRestoresUserAvatarAnnotationAttachmentNames() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "User");
        data.put("metadata", new LinkedHashMap<>(Map.of("name", "admin",
            "annotations", new LinkedHashMap<>(Map.of(
                "halo.run/avatar-attachment-name", "att-new",
                "halo.run/last-avatar-attachment-name", "att-new")))));
        data.put("spec", new LinkedHashMap<>(Map.of("avatar", NEW)));
        var inverse = UrlReplacer.of(new UrlPatternBuilder(Optional.empty()),
            List.of(new UrlReplacement(NEW, OLD, "att-old")),
            Map.of("att-new", "att-old"));

        var result = RecordContentRewriter.rewritePaths(data, List.of(
            "/metadata/annotations/halo.run~1avatar-attachment-name",
            "/metadata/annotations/halo.run~1last-avatar-attachment-name",
            "/spec/avatar"), inverse);

        assertThat(result.replacements()).isEqualTo(3);
        var rewrittenMetadata = (Map<?, ?>) result.data().get("metadata");
        var rewrittenAnnotations = (Map<?, ?>) rewrittenMetadata.get("annotations");
        assertThat(rewrittenAnnotations.get("halo.run/avatar-attachment-name"))
            .isEqualTo("att-old");
        assertThat(rewrittenAnnotations.get("halo.run/last-avatar-attachment-name"))
            .isEqualTo("att-old");
        assertThat(((Map<?, ?>) result.data().get("spec")).get("avatar")).isEqualTo(OLD);
    }
}
