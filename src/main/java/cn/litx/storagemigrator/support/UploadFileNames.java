package cn.litx.storagemigrator.support;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Sanitizes the upload file name passed to the target attachment handler.
 * The new attachment record keeps the source display name unless the target
 * policy handler renames the upload according to the policy's naming rule,
 * in which case the handler-generated display name is preserved.
 */
public final class UploadFileNames {

    /** Halo local handler hard-coded upload file name limit. */
    public static final int MAX_UPLOAD_NAME_BYTES = 255;

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cc}\\u0000]");
    /**
     * Path separators, filesystem-illegal characters and URI-reserved
     * characters ({@code #}, {@code %}) that Halo's local handler would
     * otherwise leave malformed in {@code status.permalink}.
     */
    private static final Pattern ILLEGAL_CHARS = Pattern.compile("[\\\\/:*?\"<>|#%]");

    private static final Map<String, String> MEDIA_TYPE_TO_EXTENSION = Map.ofEntries(
        Map.entry("image/png", ".png"),
        Map.entry("image/jpeg", ".jpg"),
        Map.entry("image/jpg", ".jpg"),
        Map.entry("image/gif", ".gif"),
        Map.entry("image/webp", ".webp"),
        Map.entry("image/svg+xml", ".svg"),
        Map.entry("image/bmp", ".bmp"),
        Map.entry("image/avif", ".avif"),
        Map.entry("video/mp4", ".mp4"),
        Map.entry("video/webm", ".webm"),
        Map.entry("video/quicktime", ".mov"),
        Map.entry("audio/mpeg", ".mp3"),
        Map.entry("audio/mp4", ".m4a"),
        Map.entry("audio/ogg", ".ogg"),
        Map.entry("audio/wav", ".wav"),
        Map.entry("audio/x-wav", ".wav"),
        Map.entry("application/pdf", ".pdf"),
        Map.entry("application/zip", ".zip"),
        Map.entry("application/gzip", ".gz"),
        Map.entry("application/x-tar", ".tar"),
        Map.entry("application/json", ".json"),
        Map.entry("text/plain", ".txt"),
        Map.entry("text/csv", ".csv"),
        Map.entry("text/html", ".html"),
        Map.entry("text/markdown", ".md"),
        Map.entry("text/xml", ".xml"),
        Map.entry("application/xml", ".xml"),
        Map.entry("application/rtf", ".rtf"),
        Map.entry("application/msword", ".doc"),
        Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx"),
        Map.entry("application/vnd.ms-excel", ".xls"),
        Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx"),
        Map.entry("application/vnd.ms-powerpoint", ".ppt"),
        Map.entry("application/vnd.openxmlformats-officedocument.presentationml.presentation", ".pptx")
    );

    private static final List<Map.Entry<String, String>> EXTENSION_TO_MEDIA_TYPE_ORDERED = MEDIA_TYPE_TO_EXTENSION
        .entrySet().stream()
        .sorted(Map.Entry.comparingByValue())
        .map(entry -> Map.entry(entry.getValue(), entry.getKey()))
        .toList();

    private UploadFileNames() {
    }

    /** Sanitizes the display name without media type fallback. */
    public static String sanitize(String displayName) {
        return sanitize(displayName, null, null);
    }

    /**
     * Sanitizes a display name into a safe upload basename:
     * <ul>
     *   <li>takes the basename for both {@code /} and {@code \} separators;</li>
     *   <li>removes control characters and null bytes;</li>
     *   <li>replaces {@code ..} sequences and illegal filename characters;</li>
     *   <li>trims surrounding whitespace;</li>
     *   <li>falls back to {@code attachment-<attachmentName>} plus an
     *       extension inferred from the media type when nothing remains.</li>
     * </ul>
     */
    public static String sanitize(String displayName, String mediaType, String fallbackAttachmentName) {
        var cleaned = cleanBase(displayName);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        var token = cleanBase(fallbackAttachmentName);
        if (token.isEmpty()) {
            token = "file";
        }
        return "attachment-" + token + inferExtension(mediaType);
    }

    static String cleanBase(String value) {
        if (value == null) {
            return "";
        }
        var normalized = value.replace('\\', '/');
        var lastSlash = normalized.lastIndexOf('/');
        var base = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        base = base.replace("\u0000", "");
        base = CONTROL_CHARS.matcher(base).replaceAll("");
        // Replace ".." repeatedly so "../../" style tokens cannot survive.
        while (base.contains("..")) {
            base = base.replace("..", "_");
        }
        base = ILLEGAL_CHARS.matcher(base).replaceAll("_");
        base = base.strip();
        // A name made up only of dots and traversal-replacement underscores
        // carries no usable file name (e.g. "." / ".." / "...").
        if (base.isEmpty() || base.chars().allMatch(ch -> ch == '.' || ch == '_')) {
            return "";
        }
        return base;
    }

    /** Infers a leading-dot file extension from a media type, or empty string. */
    public static String inferExtension(String mediaType) {
        return normalizeMediaType(mediaType)
            .map(MEDIA_TYPE_TO_EXTENSION::get)
            .orElse("");
    }

    /** Infers a media type from a file name extension, if known. */
    public static Optional<String> inferMediaType(String filename) {
        if (Texts.isBlank(filename)) {
            return Optional.empty();
        }
        var lower = filename.toLowerCase(Locale.ROOT);
        for (var entry : EXTENSION_TO_MEDIA_TYPE_ORDERED) {
            if (lower.endsWith(entry.getKey())) {
                return Optional.of(entry.getValue());
            }
        }
        return Optional.empty();
    }

    private static Optional<String> normalizeMediaType(String mediaType) {
        if (Texts.isBlank(mediaType)) {
            return Optional.empty();
        }
        var normalized = mediaType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? Optional.empty() : Optional.of(normalized);
    }

    public static int byteLength(String filename) {
        return filename == null ? 0 : filename.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Approximate check of Halo local handler's 255-byte upload name limit. */
    public static boolean fitsUploadNameLimit(String filename) {
        return byteLength(filename) <= MAX_UPLOAD_NAME_BYTES;
    }
}
