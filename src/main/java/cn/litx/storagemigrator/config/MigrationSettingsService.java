package cn.litx.storagemigrator.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;

/**
 * Reads {@code transfer.concurrency} and {@code transfer.rateLimitPerSecond}
 * from the plugin setting group {@code transfer} through Halo's
 * {@link ReactiveSettingFetcher}, which caches settings and refreshes them on
 * config changes. Legacy flat setting keys ({@code transfer.concurrency} and
 * {@code transfer.rateLimitPerSecond}) are still honored when no
 * {@code transfer} group object exists. {@code rateLimitPerSecond} is
 * expressed in MB/s (1 MB = 1048576 bytes). Missing values use defaults;
 * each field is parsed independently so one malformed value only falls back
 * for that field, without logging configuration contents or secrets.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigrationSettingsService {

    public static final String TRANSFER_GROUP = "transfer";
    public static final String CONCURRENCY_KEY = "concurrency";
    public static final String RATE_LIMIT_KEY = "rateLimitPerSecond";
    public static final String FLAT_CONCURRENCY_KEY = "transfer.concurrency";
    public static final String FLAT_RATE_LIMIT_KEY = "transfer.rateLimitPerSecond";

    private final ReactiveSettingFetcher settingFetcher;

    /** Reads current settings, falling back to defaults on any failure. */
    public Mono<TransferSettings> current() {
        return settingFetcher.getSettingValues()
            .map(MigrationSettingsService::normalize)
            .defaultIfEmpty(TransferSettings.defaults())
            .onErrorResume(error -> {
                log.warn("Failed to read storage-migrator settings, using defaults: {}",
                    error.getClass().getSimpleName());
                return Mono.just(TransferSettings.defaults());
            });
    }

    static TransferSettings normalize(Map<String, JsonNode> values) {
        if (values == null || values.isEmpty()) {
            return TransferSettings.defaults();
        }
        var warnings = new ArrayList<String>();
        Integer concurrency;
        Integer rateLimit;
        var group = values.get(TRANSFER_GROUP);
        if (group != null && group.isObject()) {
            concurrency = integerNode(group.get(CONCURRENCY_KEY), FLAT_CONCURRENCY_KEY, warnings);
            rateLimit = integerNode(group.get(RATE_LIMIT_KEY), FLAT_RATE_LIMIT_KEY, warnings);
        } else {
            if (group != null && !group.isMissingNode() && !group.isNull()) {
                warnings.add("transfer group is not a JSON object, using flat keys or defaults");
            }
            concurrency = integerNode(values.get(FLAT_CONCURRENCY_KEY),
                FLAT_CONCURRENCY_KEY, warnings);
            rateLimit = integerNode(values.get(FLAT_RATE_LIMIT_KEY),
                FLAT_RATE_LIMIT_KEY, warnings);
        }
        var settings = TransferSettings.normalize(concurrency, rateLimit, warnings);
        warnings.forEach(warning ->
            log.warn("storage-migrator settings fallback: {}", warning));
        return settings;
    }

    private static Integer integerNode(JsonNode node, String field, List<String> warnings) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber() && node.canConvertToInt()) {
            return node.intValue();
        }
        if (node.isString()) {
            var raw = node.asText().strip();
            if (raw.isEmpty()) {
                return null;
            }
            try {
                return Integer.valueOf(raw);
            } catch (NumberFormatException ignored) {
                // Fall through to the warning below.
            }
        }
        warnings.add(field + " is not an integer, using default");
        return null;
    }
}
