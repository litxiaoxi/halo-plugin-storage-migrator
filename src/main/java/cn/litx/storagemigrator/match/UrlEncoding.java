package cn.litx.storagemigrator.match;

/**
 * Surface encoding form of an old URL occurrence. Replacements write the new
 * URL back in the same form.
 */
public enum UrlEncoding {
    RAW,
    PERCENT_ENCODED,
    HTML_ESCAPE,
    HTML_SLASH_ENTITY_HEX,
    HTML_SLASH_ENTITY_DEC,
    JSON_ESCAPED
}
