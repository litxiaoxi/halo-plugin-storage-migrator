package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RecordContentScannerTest {

    private static final UrlMatcher MATCHER = UrlMatcher.of(
        new UrlPatternBuilder(Optional.of(URI.create("https://site.example.com")))
            .build(Map.of("att-1", List.of("https://site.example.com/upload/a.jpg"))));

    @Test
    void scansStringFieldsAndMetadataButSkipsIdentityFields() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", Map.of(
            "name", "https://site.example.com/upload/a.jpg",
            "labels", Map.of("cover", "/upload/a.jpg"),
            "annotations", Map.of("note", "see /upload/a.jpg"),
            "version", 3,
            "finalizers", List.of("/upload/a.jpg"),
            "ownerReferences", List.of(Map.of("name", "/upload/a.jpg"))));
        data.put("spec", Map.of(
            "title", "Post",
            "cover", "https://site.example.com/upload/a.jpg",
            "excerpt", Map.of("raw", "a /upload/a.jpg b /upload/a.jpg"),
            "tags", List.of("/upload/a.jpg")));
        var hits = RecordContentScanner.scan(data, MATCHER);
        var byPath = new LinkedHashMap<String, FieldHit>();
        hits.forEach(hit -> byPath.put(hit.path(), hit));
        assertThat(byPath).containsKeys(
            "/metadata/labels/cover", "/metadata/annotations/note",
            "/spec/cover", "/spec/excerpt/raw", "/spec/tags/0");
        assertThat(byPath).doesNotContainKeys(
            "/metadata/name", "/metadata/version", "/metadata/finalizers",
            "/metadata/ownerReferences", "/apiVersion", "/kind");
        assertThat(byPath.get("/spec/excerpt/raw").replacements()).isEqualTo(2);
    }

    @Test
    void scansNestedJsonStringRecursivelyButKeepsOuterPath() {
        var inner = "{\"theme\":{\"logo\":\"/upload/a.jpg\",\"list\":[\"/upload/a.jpg\"]}}";
        var data = new LinkedHashMap<String, Object>();
        data.put("data", Map.of("default", inner, "plain", "not /upload/a.jpg json"));
        var hits = RecordContentScanner.scan(data, MATCHER);
        var byPath = new LinkedHashMap<String, FieldHit>();
        hits.forEach(hit -> byPath.put(hit.path(), hit));
        assertThat(byPath.get("/data/default").replacements()).isEqualTo(2);
        assertThat(byPath.get("/data/plain").replacements()).isEqualTo(1);
    }

    @Test
    void scansSnapshotBaseContentAsPlainText() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Snapshot");
        data.put("metadata", Map.of("name", "snap-1",
            "annotations", Map.of("content.halo.run/keep-raw", "true")));
        data.put("spec", Map.of("rawPatch", "text /upload/a.jpg text /upload/a.jpg"));
        var hits = RecordContentScanner.scan(data, MATCHER);
        assertThat(hits).anyMatch(hit -> hit.path().equals("/spec/rawPatch")
            && hit.replacements() == 2);
    }

    @Test
    void scansSnapshotLineDiffOnlyInSourceAndTargetLines() {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Snapshot");
        data.put("metadata", Map.of("name", "snap-diff", "annotations", Map.of()));
        data.put("spec", Map.of(
            "rawPatch", "["
                + "{\"source\":{\"position\":5,\"lines\":[\"/upload/a.jpg line\"],"
                + "\"changePosition\":2},"
                + "\"target\":{\"position\":5,\"lines\":[\"/upload/a.jpg new\"],"
                + "\"changePosition\":2},\"type\":\"CHANGE\"},"
                + "{\"source\":{\"position\":9,\"lines\":[],\"changePosition\":3},"
                + "\"target\":{\"position\":9,\"lines\":[\"plain\"],\"changePosition\":3},"
                + "\"type\":\"INSERT\"}"
                + "]",
            "contentPatch", ""));
        var hits = RecordContentScanner.scan(data, MATCHER);
        assertThat(hits).anyMatch(hit -> hit.path().equals("/spec/rawPatch")
            && hit.replacements() == 2);
    }

    @Test
    void escapesJsonPointerTokens() {
        var data = new LinkedHashMap<String, Object>();
        data.put("data", Map.of("a/b~c", "/upload/a.jpg"));
        var hits = RecordContentScanner.scan(data, MATCHER);
        assertThat(hits).extracting(FieldHit::path).containsExactly("/data/a~1b~0c");
    }

    @Test
    void extractsDisplayLabelAndPermalink() {
        var post = new LinkedHashMap<String, Object>();
        post.put("spec", Map.of("title", "示例文章"));
        post.put("status", Map.of("permalink", "/archives/example"));
        assertThat(RecordContentScanner.extractDisplayLabel(post)).isEqualTo("示例文章");
        assertThat(RecordContentScanner.extractPermalink(post)).isEqualTo("/archives/example");
    }

    @Test
    void scansUserAvatarAttachmentNameAnnotationsWhenRenamesProvided() {
        var patterns = new UrlPatternBuilder(
            Optional.of(URI.create("https://site.example.com")))
            .build(Map.of("att-1", List.of("https://site.example.com/upload/a.jpg")));
        var matcher = UrlMatcher.of(patterns, Map.of("att-1", "att-new"));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "User");
        data.put("metadata", Map.of("name", "admin", "annotations", Map.of(
            "halo.run/avatar-attachment-name", "att-1",
            "halo.run/last-avatar-attachment-name", "att-1",
            "other/annotation", "att-1")));
        data.put("spec", Map.of("avatar", "https://site.example.com/upload/a.jpg"));

        var hits = RecordContentScanner.scan(data, matcher);

        var byPath = new LinkedHashMap<String, FieldHit>();
        hits.forEach(hit -> byPath.put(hit.path(), hit));
        assertThat(byPath).containsOnlyKeys(
            "/metadata/annotations/halo.run~1avatar-attachment-name",
            "/metadata/annotations/halo.run~1last-avatar-attachment-name",
            "/spec/avatar");
        var avatarAnnotation = byPath.get(
            "/metadata/annotations/halo.run~1avatar-attachment-name");
        assertThat(avatarAnnotation.attachmentNames()).containsExactly("att-1");
        assertThat(avatarAnnotation.replacements()).isEqualTo(1);
    }

    @Test
    void ignoresAvatarAnnotationsOnNonUserRecords() {
        var patterns = new UrlPatternBuilder(
            Optional.of(URI.create("https://site.example.com")))
            .build(Map.of("att-1", List.of("https://site.example.com/upload/a.jpg")));
        var matcher = UrlMatcher.of(patterns, Map.of("att-1", "att-new"));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", Map.of("name", "post-1", "annotations", Map.of(
            "halo.run/avatar-attachment-name", "att-1")));

        var hits = RecordContentScanner.scan(data, matcher);

        assertThat(hits).isEmpty();
    }
}
