package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.support.SharedStorageObjectMatcher.StorageObjectRef;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SharedStorageObjectMatcherTest {

    @Test
    void matchesEqualSingleLocationKeys() {
        var path = Map.of("storage.halo.run/local-relative-path", "upload/a.png");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(path, path).shared()).isTrue();

        var left = Map.of("storage.halo.run/uri", "s3://bucket/a.png");
        var right = Map.of("storage.halo.run/uri", "s3://bucket/a.png");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(left, right))
            .isEqualTo(new SharedStorageObjectMatcher.Decision(true, "key:storage.halo.run/uri"));
    }

    @Test
    void doesNotMatchDifferentSingleLocationValues() {
        var left = Map.of("file-id", "id-1");
        var right = Map.of("file-id", "id-2");
        var decision = SharedStorageObjectMatcher.compareAnnotations(left, right);
        assertThat(decision.shared()).isFalse();
        assertThat(decision.basis()).isEqualTo("no_matching_location");
    }

    @Test
    void compositeRequiresAllKeysEqual() {
        var left = Map.of("bucket", "b1", "key", "k1");
        var right = Map.of("bucket", "b1", "key", "k1");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(left, right))
            .isEqualTo(new SharedStorageObjectMatcher.Decision(true, "composite:bucket+key"));

        var otherBucket = Map.of("bucket", "b2", "key", "k1");
        var decision = SharedStorageObjectMatcher.compareAnnotations(left, otherBucket);
        assertThat(decision.shared()).isFalse();
        assertThat(decision.basis()).isEqualTo("no_matching_location");
    }

    @Test
    void equalBucketAloneDoesNotMatch() {
        var left = Map.of("bucket", "b1", "key", "k1");
        var right = Map.of("bucket", "b1", "key", "k2");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(left, right).shared()).isFalse();
    }

    @Test
    void incompleteCompositeDoesNotMatch() {
        var left = Map.of("bucket", "b1");
        var right = Map.of("bucket", "b1");
        var decision = SharedStorageObjectMatcher.compareAnnotations(left, right);
        assertThat(decision.shared()).isFalse();
        assertThat(decision.basis()).isEqualTo("no_matching_location");
    }

    @Test
    void standaloneKeyIsNotComparedAcrossBuckets() {
        var left = Map.of("bucket", "b1", "key", "same-key");
        var right = Map.of("key", "same-key");
        var decision = SharedStorageObjectMatcher.compareAnnotations(left, right);
        assertThat(decision.shared()).isFalse();
        assertThat(decision.basis()).isEqualTo("no_matching_location");
    }

    @Test
    void containerAndBlobComposite() {
        var left = Map.of("container", "c1", "blob", "x.png");
        var right = Map.of("container", "c1", "blob", "x.png");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(left, right))
            .isEqualTo(new SharedStorageObjectMatcher.Decision(true, "composite:container+blob"));
    }

    @Test
    void ignoresBusinessAndPluginAnnotations() {
        var left = Map.of("custom/tag", "same", "storage-migrator.litx.cn/lineage", "att-1");
        var right = Map.of("custom/tag", "same", "storage-migrator.litx.cn/lineage", "att-1");
        var decision = SharedStorageObjectMatcher.compareAnnotations(left, right);
        assertThat(decision.shared()).isFalse();
        assertThat(decision.basis()).isEqualTo("missing_location_info");
    }

    @Test
    void blankValuesAreTreatedAsMissing() {
        var left = new LinkedHashMap<String, String>();
        left.put("object-name", "  ");
        var right = new LinkedHashMap<String, String>();
        right.put("object-name", "  ");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(left, right).shared()).isFalse();
    }

    @Test
    void requiresSamePolicyAndTemplate() {
        var annotations = Map.of("object-name", "obj-1");
        var left = new StorageObjectRef("p1", "local", annotations);
        var same = new StorageObjectRef("p1", "local", annotations);
        assertThat(SharedStorageObjectMatcher.compare(left, same).shared()).isTrue();

        var otherPolicy = new StorageObjectRef("p2", "local", annotations);
        assertThat(SharedStorageObjectMatcher.compare(left, otherPolicy))
            .isEqualTo(new SharedStorageObjectMatcher.Decision(false, "different_policy_or_template"));

        var otherTemplate = new StorageObjectRef("p1", "s3", annotations);
        assertThat(SharedStorageObjectMatcher.compare(left, otherTemplate).shared()).isFalse();
    }

    @Test
    void externalLinkAndPathAreSingleLocationKeys() {
        var external = Map.of("storage.halo.run/external-link", "https://cdn.example.com/a.png");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(external, external).shared()).isTrue();
        var path = Map.of("path", "files/a.png");
        assertThat(SharedStorageObjectMatcher.compareAnnotations(path, path).shared()).isTrue();
    }

    @Test
    void locationSignaturesIntersectExactlyWhenCompareIsShared() {
        var template = "s3";
        var path = Map.of("storage.halo.run/local-relative-path", "upload/a.png");
        var samePath = Map.of("storage.halo.run/local-relative-path", "upload/a.png");
        var otherPath = Map.of("storage.halo.run/local-relative-path", "upload/b.png");
        assertThat(signatures("p1", template, path))
            .containsAnyElementsOf(signatures("p1", template, samePath));
        assertThat(signatures("p1", template, path))
            .doesNotContainAnyElementsOf(signatures("p1", template, otherPath));

        var composite = Map.of("bucket", "b1", "key", "k1");
        var otherBucket = Map.of("bucket", "b2", "key", "k1");
        assertThat(signatures("p1", template, composite))
            .containsAnyElementsOf(signatures("p1", template, composite));
        assertThat(signatures("p1", template, composite))
            .doesNotContainAnyElementsOf(signatures("p1", template, otherBucket));

        var standalone = Map.of("key", "k1");
        assertThat(signatures("p1", template, composite))
            .doesNotContainAnyElementsOf(signatures("p1", template, standalone));
        assertThat(signatures("p1", template, Map.of("custom/tag", "x"))).isEmpty();
        assertThat(signatures("p1", "", composite)).isEmpty();
    }

    private static java.util.Set<String> signatures(String policy, String template,
        Map<String, String> annotations) {
        return SharedStorageObjectMatcher.locationSignatures(
            new StorageObjectRef(policy, template, annotations));
    }
}
