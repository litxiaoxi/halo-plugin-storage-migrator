package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.support.HaloJson;
import cn.litx.storagemigrator.support.Texts;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import run.halo.app.extension.ConfigMap;

/**
 * Extracts recognized restriction fields from {@code ConfigMap.data["default"]}:
 * {@code maxFileSize} / {@code maxFileSizeMb}, {@code allowedFileTypes} and an
 * extension whitelist. Unrecognized fields are ignored. Missing or empty fields
 * mean unlimited; malformed fields are ignored individually.
 */
public final class PolicyConfigParser {

    public static final String DEFAULT_KEY = "default";

    private static final Set<String> VALID_CATEGORIES = Set.of(
        "ALL", "IMAGE", "SVG", "AUDIO", "VIDEO", "ARCHIVE", "DOCUMENT");

    private static final List<String> EXTENSION_FIELDS = List.of(
        "extensions", "allowedExtensions", "allowedFileExtensions");

    private static final Pattern DATA_SIZE = Pattern.compile(
        "^\\s*(\\d+(?:\\.\\d+)?)\\s*([A-Za-z]*)\\s*$");

    private static final Pattern EXTENSION = Pattern.compile("^\\.[a-z0-9][a-z0-9._+-]*$");

    private PolicyConfigParser() {
    }

    /**
     * Parses the policy ConfigMap. A blank ConfigMap name, missing ConfigMap,
     * missing {@code data["default"]} or unparseable JSON yields an invalid
     * result.
     */
    public static ParsedPolicyConfig parse(String configMapName, ConfigMap configMap) {
        if (Texts.isBlank(configMapName) || configMap == null || configMap.getData() == null) {
            return ParsedPolicyConfig.invalid();
        }
        var raw = configMap.getData().get(DEFAULT_KEY);
        if (Texts.isBlank(raw)) {
            return ParsedPolicyConfig.invalid();
        }
        JsonNode root;
        try {
            root = HaloJson.readTree(raw);
        } catch (RuntimeException error) {
            return ParsedPolicyConfig.invalid();
        }
        if (root == null || !root.isObject()) {
            return ParsedPolicyConfig.invalid();
        }
        return ParsedPolicyConfig.valid(parseConstraints(root));
    }

    /** Parses recognized constraints from a JSON object node. */
    public static PolicyConstraints parseConstraints(JsonNode root) {
        var constraints = new PolicyConstraints();
        if (root == null || !root.isObject()) {
            return constraints;
        }
        Long maxFileSize = parseMaxFileSize(root.get("maxFileSize"));
        if (maxFileSize == null) {
            maxFileSize = parseMaxFileSizeMb(root.get("maxFileSizeMb"));
        }
        constraints.setMaxFileSize(maxFileSize);
        constraints.setAllowedFileTypes(parseAllowedFileTypes(root.get("allowedFileTypes")));
        constraints.setExtensions(parseExtensions(root));
        return constraints;
    }

    private static Long parseMaxFileSize(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            long value = node.longValue();
            return value > 0 ? value : null;
        }
        if (node.isNumber()) {
            BigDecimal value = node.decimalValue();
            if (value.signum() <= 0) {
                return null;
            }
            return value.longValue();
        }
        if (node.isTextual()) {
            return parseDataSize(node.asText());
        }
        return null;
    }

    private static Long parseDataSize(String raw) {
        if (Texts.isBlank(raw)) {
            return null;
        }
        var matcher = DATA_SIZE.matcher(raw);
        if (!matcher.matches()) {
            return null;
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(matcher.group(1));
        } catch (NumberFormatException error) {
            return null;
        }
        if (amount.signum() <= 0) {
            return null;
        }
        Long multiplier = unitMultiplier(matcher.group(2));
        if (multiplier == null) {
            return null;
        }
        try {
            long value = amount.multiply(BigDecimal.valueOf(multiplier)).longValue();
            return value > 0 ? value : null;
        } catch (ArithmeticException error) {
            return null;
        }
    }

    private static Long unitMultiplier(String unitRaw) {
        var unit = unitRaw == null ? "" : unitRaw.toUpperCase(Locale.ROOT);
        return switch (unit) {
            case "", "B", "BYTE", "BYTES" -> 1L;
            case "K", "KB", "KIB" -> 1024L;
            case "M", "MB", "MIB" -> 1024L * 1024L;
            case "G", "GB", "GIB" -> 1024L * 1024L * 1024L;
            case "T", "TB", "TIB" -> 1024L * 1024L * 1024L * 1024L;
            default -> null;
        };
    }

    private static Long parseMaxFileSizeMb(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        BigDecimal megabytes = null;
        if (node.isNumber()) {
            megabytes = node.decimalValue();
        } else if (node.isTextual()) {
            var text = node.asText().strip();
            if (text.isEmpty()) {
                return null;
            }
            try {
                megabytes = new BigDecimal(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (megabytes == null || megabytes.signum() <= 0) {
            return null;
        }
        try {
            long value = megabytes.multiply(BigDecimal.valueOf(1024L * 1024L)).longValue();
            return value > 0 ? value : null;
        } catch (ArithmeticException error) {
            return null;
        }
    }

    private static List<String> parseAllowedFileTypes(JsonNode node) {
        var values = stringList(node);
        if (values == null || values.isEmpty()) {
            return null;
        }
        var categories = new LinkedHashSet<String>();
        var sawRecognized = false;
        for (var value : values) {
            if (Texts.isBlank(value)) {
                continue;
            }
            sawRecognized = true;
            var normalized = value.strip().toUpperCase(Locale.ROOT);
            if (VALID_CATEGORIES.contains(normalized)) {
                categories.add(normalized);
            }
        }
        if (!sawRecognized || categories.isEmpty()) {
            return null;
        }
        return new ArrayList<>(categories);
    }

    private static List<String> parseExtensions(JsonNode root) {
        for (var field : EXTENSION_FIELDS) {
            var values = stringList(root.get(field));
            if (values == null || values.isEmpty()) {
                continue;
            }
            var extensions = new LinkedHashSet<String>();
            for (var value : values) {
                if (Texts.isBlank(value)) {
                    continue;
                }
                var normalized = value.strip().toLowerCase(Locale.ROOT);
                if (!normalized.startsWith(".")) {
                    normalized = "." + normalized;
                }
                if (EXTENSION.matcher(normalized).matches()) {
                    extensions.add(normalized);
                }
            }
            if (!extensions.isEmpty()) {
                return new ArrayList<>(extensions);
            }
        }
        return null;
    }

    /**
     * Reads a JSON array of strings or a comma-separated string as a list.
     * Returns null when the node type is not recognized.
     */
    private static List<String> stringList(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isArray()) {
            var values = new ArrayList<String>();
            for (var element : node) {
                if (!element.isTextual()) {
                    return null;
                }
                values.add(element.asText());
            }
            return values;
        }
        if (node.isTextual()) {
            var text = node.asText();
            if (Texts.isBlank(text)) {
                return List.of();
            }
            var values = new ArrayList<String>();
            for (var part : text.split(",")) {
                var trimmed = part.strip();
                if (!trimmed.isEmpty()) {
                    values.add(trimmed);
                }
            }
            return values;
        }
        return null;
    }
}
