package cn.litx.storagemigrator.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Determines whether two attachments of the same storage policy and template
 * point at the same storage object, using only explicit storage location
 * annotations (implementation §6.4).
 * <ul>
 *   <li>Business annotations and plugin-owned annotations never participate.</li>
 *   <li>Single-key location identifiers match only when both sides are non-empty
 *       and equal.</li>
 *   <li>Composite identifiers ({@code bucket+key}, {@code container+blob}) match
 *       only when every key in the group is non-empty and equal.</li>
 *   <li>{@code key} is not compared standalone when a bucket companion exists,
 *       avoiding false positives across buckets.</li>
 *   <li>When no usable location information exists, objects are treated as
 *       different and the basis records why.</li>
 * </ul>
 */
public final class SharedStorageObjectMatcher {

    /** Explicit single-key storage location annotations, in comparison order. */
    public static final List<String> SINGLE_LOCATION_KEYS = List.of(
        "storage.halo.run/local-relative-path",
        "storage.halo.run/uri",
        "storage.halo.run/external-link",
        "file-id",
        "object-name",
        "key",
        "path");

    /** Composite storage location annotations. */
    public static final List<List<String>> COMPOSITE_LOCATION_KEYS = List.of(
        List.of("bucket", "key"),
        List.of("container", "blob"));

    /** Companions of keys that also appear in a composite group. */
    private static final Map<String, Set<String>> COMPOSITE_COMPANIONS = Map.of(
        "key", Set.of("bucket"),
        "bucket", Set.of("key"),
        "container", Set.of("blob"),
        "blob", Set.of("container"));

    private static final Set<String> RELEVANT_KEYS = relevantKeys();

    private SharedStorageObjectMatcher() {
    }

    /**
     * Minimal input required for the comparison. Callers resolve the policy's
     * template name; both attachments must come from the same policy and
     * template for location annotations to be comparable.
     */
    public record StorageObjectRef(String policyName, String templateName, Map<String, String> annotations) {

        public static StorageObjectRef of(String policyName, String templateName, Attachment attachment) {
            Map<String, String> annotations = null;
            if (attachment != null && attachment.getMetadata() != null) {
                annotations = attachment.getMetadata().getAnnotations();
            }
            return new StorageObjectRef(policyName, templateName, annotations);
        }
    }

    /**
     * Result of the comparison. {@code basis} is a safe diagnostic key that
     * never contains annotation values.
     */
    public record Decision(boolean shared, String basis) {
    }

    public static Decision compare(StorageObjectRef left, StorageObjectRef right) {
        if (left == null || right == null) {
            return new Decision(false, "missing_location_info");
        }
        if (Texts.isBlank(left.policyName()) || Texts.isBlank(right.policyName())
            || !Objects.equals(left.policyName(), right.policyName())
            || !Objects.equals(left.templateName(), right.templateName())) {
            return new Decision(false, "different_policy_or_template");
        }
        return compareAnnotations(left.annotations(), right.annotations());
    }

    public static Decision compareAnnotations(Map<String, String> left, Map<String, String> right) {
        var a = normalized(left);
        var b = normalized(right);
        if (a.isEmpty() || b.isEmpty()) {
            return new Decision(false, "missing_location_info");
        }

        boolean anyLocationKeyPresent = false;
        for (var group : COMPOSITE_LOCATION_KEYS) {
            boolean leftComplete = allPresent(a, group);
            boolean rightComplete = allPresent(b, group);
            if (leftComplete && rightComplete) {
                anyLocationKeyPresent = true;
                if (group.stream().allMatch(key -> a.get(key).equals(b.get(key)))) {
                    return new Decision(true, "composite:" + String.join("+", group));
                }
            } else if (anyPresent(a, group) || anyPresent(b, group)) {
                anyLocationKeyPresent = true;
            }
        }

        for (var key : SINGLE_LOCATION_KEYS) {
            if (hasCompositeCompanion(key, a, b)) {
                continue;
            }
            var leftValue = a.get(key);
            var rightValue = b.get(key);
            if (Texts.isNotBlank(leftValue) && Texts.isNotBlank(rightValue)) {
                anyLocationKeyPresent = true;
                if (leftValue.equals(rightValue)) {
                    return new Decision(true, "key:" + key);
                }
            }
        }

        return new Decision(false, anyLocationKeyPresent ? "no_matching_location" : "missing_location_info");
    }

    private static boolean hasCompositeCompanion(String key, Map<String, String> a, Map<String, String> b) {
        var companions = COMPOSITE_COMPANIONS.get(key);
        if (companions == null) {
            return false;
        }
        return companions.stream().anyMatch(companion -> Texts.isNotBlank(a.get(companion))
            || Texts.isNotBlank(b.get(companion)));
    }

    /** Whether the annotations carry any usable storage location information. */
    public static boolean hasLocationInfo(Map<String, String> annotations) {
        return !normalized(annotations).isEmpty();
    }

    /** Whether the attachment carries any usable storage location information. */
    public static boolean hasLocationInfo(Attachment attachment) {
        if (attachment == null || attachment.getMetadata() == null) {
            return false;
        }
        return hasLocationInfo(attachment.getMetadata().getAnnotations());
    }

    /**
     * Location signatures for indexed matching: two attachments of the same
     * policy and template share a storage object iff their signature sets
     * intersect. Attachments without usable location info yield an empty set.
     */
    public static Set<String> locationSignatures(StorageObjectRef ref) {
        if (ref == null || Texts.isBlank(ref.policyName())
            || Texts.isBlank(ref.templateName())) {
            return Set.of();
        }
        var a = normalized(ref.annotations());
        if (a.isEmpty()) {
            return Set.of();
        }
        var signatures = new LinkedHashSet<String>();
        for (var group : COMPOSITE_LOCATION_KEYS) {
            if (!allPresent(a, group)) {
                continue;
            }
            var parts = new ArrayList<String>(group.size());
            for (var key : group) {
                parts.add(key + "=" + a.get(key));
            }
            signatures.add("composite:" + String.join("\u0000", parts));
        }
        for (var key : SINGLE_LOCATION_KEYS) {
            if (hasCompositeCompanion(key, a, Map.of())) {
                continue;
            }
            var value = a.get(key);
            if (Texts.isNotBlank(value)) {
                signatures.add("key:" + key + "=" + value);
            }
        }
        return signatures;
    }

    private static Map<String, String> normalized(Map<String, String> annotations) {
        var result = new LinkedHashMap<String, String>();
        if (annotations == null) {
            return result;
        }
        for (var key : RELEVANT_KEYS) {
            var value = annotations.get(key);
            if (Texts.isNotBlank(value)) {
                result.put(key, value);
            }
        }
        return result;
    }

    private static Set<String> relevantKeys() {
        var keys = SINGLE_LOCATION_KEYS.stream().collect(Collectors.toSet());
        COMPOSITE_LOCATION_KEYS.forEach(keys::addAll);
        return keys;
    }

    private static boolean allPresent(Map<String, String> annotations, List<String> keys) {
        return keys.stream().allMatch(key -> Texts.isNotBlank(annotations.get(key)));
    }

    private static boolean anyPresent(Map<String, String> annotations, List<String> keys) {
        return keys.stream().anyMatch(key -> Texts.isNotBlank(annotations.get(key)));
    }
}
