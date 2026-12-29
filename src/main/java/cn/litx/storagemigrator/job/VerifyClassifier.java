package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import cn.litx.storagemigrator.support.Texts;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Classifies a new-link check into verified, unverifiable (success with
 * explicit confirm later) or explicit failure, and compares length/media type
 * with tolerance rules from implementation §6.3.
 */
public final class VerifyClassifier {

    public static final String LENGTH_MISMATCH = "length_mismatch";

    public static final String CONTENT_TYPE_MISMATCH = "content_type_mismatch";

    private static final Map<String, Set<String>> MEDIA_TYPE_ALIASES = Map.of(
        "image/jpeg", Set.of("image/jpg"),
        "image/jpg", Set.of("image/jpeg"),
        "audio/mpeg", Set.of("audio/mp3"),
        "audio/mp3", Set.of("audio/mpeg"),
        "image/x-png", Set.of("image/png"),
        "image/png", Set.of("image/x-png"));

    private static final Set<String> GENERIC_BINARY_TYPES = Set.of(
        "application/octet-stream", "binary/octet-stream");

    private VerifyClassifier() {
    }

    public enum Outcome {
        VERIFIED,
        UNVERIFIABLE,
        EXPLICIT_FAILURE
    }

    public record Decision(Outcome outcome, String reason) {

        public static Decision verified() {
            return new Decision(Outcome.VERIFIED, null);
        }
    }

    public static Decision classify(LinkCheck check, Long expectedSize, String sourceMediaType) {
        if (check == null) {
            return new Decision(Outcome.UNVERIFIABLE, "no_result");
        }
        if (check.reachability() == Reachability.REACHABLE) {
            if (expectedSize != null && expectedSize > 0 && check.contentLength() != null
                && !expectedSize.equals(check.contentLength())) {
                return new Decision(Outcome.EXPLICIT_FAILURE, LENGTH_MISMATCH);
            }
            if (!mediaTypeCompatible(sourceMediaType, check.contentType())) {
                return new Decision(Outcome.EXPLICIT_FAILURE, CONTENT_TYPE_MISMATCH);
            }
            return Decision.verified();
        }
        if (check.reachability() == Reachability.UNREACHABLE) {
            return new Decision(Outcome.EXPLICIT_FAILURE,
                Texts.defaultIfBlank(check.reason(), "unreachable"));
        }
        return new Decision(Outcome.UNVERIFIABLE,
            Texts.defaultIfBlank(check.reason(), "unverifiable"));
    }

    public static boolean mediaTypeCompatible(String sourceMediaType, String responseContentType) {
        var source = normalizeMediaType(sourceMediaType);
        var response = normalizeMediaType(responseContentType);
        if (source == null || response == null) {
            return true;
        }
        if (source.equals(response)) {
            return true;
        }
        if (GENERIC_BINARY_TYPES.contains(response)) {
            return true;
        }
        var aliases = MEDIA_TYPE_ALIASES.get(source);
        return aliases != null && aliases.contains(response);
    }

    static String normalizeMediaType(String value) {
        if (Texts.isBlank(value)) {
            return null;
        }
        var normalized = value.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    /** User-facing failure message for explicit verification failures. */
    public static String failureMessage(String reason) {
        if (LENGTH_MISMATCH.equals(reason)) {
            return "新附件长度与源文件不一致";
        }
        if (CONTENT_TYPE_MISMATCH.equals(reason)) {
            return "新附件内容类型与源文件不兼容";
        }
        if (reason != null && reason.startsWith("http_")) {
            return "新附件链接不可访问（" + reason + "）";
        }
        return "新附件链接校验失败（" + Texts.defaultIfBlank(reason, "unknown") + "）";
    }

    /** User-facing verifyError for unverifiable new links. */
    public static String unverifiableMessage(String reason) {
        return "新附件链接无法验证（" + Texts.defaultIfBlank(reason, "unknown") + "）";
    }
}
