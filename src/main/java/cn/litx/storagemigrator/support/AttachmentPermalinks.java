package cn.litx.storagemigrator.support;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Resolves and normalizes attachment permalinks.
 *
 * <p>Halo's local attachment handler writes the properly percent-encoded path
 * into the {@code storage.halo.run/uri} annotation, but derives
 * {@code status.permalink} through {@code HaloUtils.safeToUri}, which decodes
 * the annotation and reparses it. File names containing reserved characters
 * such as {@code #} therefore lose their encoding in {@code status.permalink}
 * (and literal {@code %XX} sequences get decoded), which makes the stored link
 * 404 and would put broken URLs into rewritten content. Prefer the encoded
 * annotation when it is a web path and repair malformed relative paths.</p>
 */
public final class AttachmentPermalinks {

    /** Halo local storage handler annotation holding the encoded path. */
    public static final String ANNOTATION_URI = "storage.halo.run/uri";

    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private AttachmentPermalinks() {
    }

    /**
     * Resolves the attachment permalink: the encoded URI annotation first,
     * then {@code status.permalink}. Returns {@code null} when neither is
     * present.
     */
    public static String resolvePermalink(Attachment attachment) {
        if (attachment == null) {
            return null;
        }
        var metadata = attachment.getMetadata();
        var annotations = metadata == null ? null : metadata.getAnnotations();
        var annotationUri = annotations == null ? null : annotations.get(ANNOTATION_URI);
        if (isWebPath(annotationUri)) {
            return normalize(annotationUri);
        }
        var status = attachment.getStatus();
        if (status != null && Texts.isNotBlank(status.getPermalink())) {
            return normalize(status.getPermalink());
        }
        return null;
    }

    /**
     * Percent-encodes characters that are not allowed in a relative URL path
     * (for example raw {@code #}, {@code ?} or unencoded non-ASCII text) while
     * preserving existing percent-escapes. Absolute URLs are returned
     * unchanged.
     */
    public static String normalize(String permalink) {
        if (Texts.isBlank(permalink)) {
            return permalink;
        }
        var trimmed = permalink.strip();
        if (SCHEME.matcher(trimmed).find()) {
            return trimmed;
        }
        var result = new StringBuilder(trimmed.length() + 16);
        int index = 0;
        while (index < trimmed.length()) {
            int codePoint = trimmed.codePointAt(index);
            int charCount = Character.charCount(codePoint);
            if (codePoint == '%' && hasHexEscape(trimmed, index)) {
                result.append(trimmed, index, index + 3);
                index += 3;
                continue;
            }
            if (isAllowedPathChar(codePoint)) {
                result.appendCodePoint(codePoint);
            } else {
                var bytes = new String(Character.toChars(codePoint))
                    .getBytes(StandardCharsets.UTF_8);
                for (byte value : bytes) {
                    result.append('%')
                        .append(HEX[(value >> 4) & 0xF])
                        .append(HEX[value & 0xF]);
                }
            }
            index += charCount;
        }
        return result.toString();
    }

    private static boolean isWebPath(String value) {
        if (Texts.isBlank(value)) {
            return false;
        }
        var trimmed = value.strip();
        return trimmed.startsWith("/")
            || trimmed.regionMatches(true, 0, "http://", 0, 7)
            || trimmed.regionMatches(true, 0, "https://", 0, 8);
    }

    private static boolean hasHexEscape(String value, int percentIndex) {
        if (percentIndex + 2 >= value.length()) {
            return false;
        }
        return isHex(value.charAt(percentIndex + 1))
            && isHex(value.charAt(percentIndex + 2));
    }

    private static boolean isHex(char ch) {
        return (ch >= '0' && ch <= '9')
            || (ch >= 'a' && ch <= 'f')
            || (ch >= 'A' && ch <= 'F');
    }

    /**
     * Characters allowed in a URI path: unreserved, sub-delims, {@code :},
     * {@code @} and the path separator {@code /}. Delimiters such as {@code ?}
     * and {@code #} are intentionally excluded so they get encoded.
     */
    private static boolean isAllowedPathChar(int codePoint) {
        if ((codePoint >= 'A' && codePoint <= 'Z')
            || (codePoint >= 'a' && codePoint <= 'z')
            || (codePoint >= '0' && codePoint <= '9')) {
            return true;
        }
        return switch (codePoint) {
            case '/', '-', '.', '_', '~', '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';',
                '=', ':', '@' -> true;
            default -> false;
        };
    }
}
