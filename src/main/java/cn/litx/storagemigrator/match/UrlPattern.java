package cn.litx.storagemigrator.match;

/**
 * A literal URL surface pattern bound to an old attachment.
 *
 * @param pattern        literal surface text to match
 * @param canonicalUrl   normalized old URL used for conflict detection
 * @param attachmentName old attachment metadata.name
 * @param encoding       surface encoding form
 */
public record UrlPattern(String pattern, String canonicalUrl, String attachmentName,
    UrlEncoding encoding) {
}
