package cn.litx.storagemigrator.match;

/**
 * One literal replacement rule: an old URL surface maps to a new URL and is
 * attributed to the old attachment it came from.
 */
public record UrlReplacement(String oldUrl, String newUrl, String attachmentName) {
}
