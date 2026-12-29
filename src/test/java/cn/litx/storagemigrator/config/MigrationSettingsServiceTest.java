package cn.litx.storagemigrator.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MigrationSettingsServiceTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void missingSettingUsesDefaults() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        when(fetcher.getSettingValues()).thenReturn(Mono.just(Map.of()));
        var service = new MigrationSettingsService(fetcher);

        assertThat(service.current().block()).isEqualTo(TransferSettings.defaults());
        assertThat(TransferSettings.defaults().concurrency()).isEqualTo(3);
        assertThat(TransferSettings.defaults().rateLimitMbPerSecond()).isZero();
        assertThat(TransferSettings.defaults().rateLimited()).isFalse();
        assertThat(TransferSettings.defaults().rateLimitBytesPerSecond()).isZero();
    }

    @Test
    void readsTransferGroupInMbPerSecond() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        when(fetcher.getSettingValues()).thenReturn(Mono.just(
            values("{\"transfer\":{\"concurrency\":4,\"rateLimitPerSecond\":2}}")));
        var service = new MigrationSettingsService(fetcher);

        var settings = service.current().block();
        assertThat(settings.concurrency()).isEqualTo(4);
        assertThat(settings.rateLimitMbPerSecond()).isEqualTo(2);
        assertThat(settings.rateLimited()).isTrue();
        assertThat(settings.rateLimitBytesPerSecond()).isEqualTo(2L * 1024 * 1024);
        verify(fetcher).getSettingValues();
    }

    @Test
    void zeroOrMissingRateLimitMeansUnlimited() {
        assertThat(settingsOf(values(
            "{\"transfer\":{\"concurrency\":3,\"rateLimitPerSecond\":0}}")))
            .extracting(TransferSettings::rateLimitMbPerSecond).isEqualTo(0);
        assertThat(settingsOf(values("{\"transfer\":{\"concurrency\":3}}")))
            .extracting(TransferSettings::rateLimitMbPerSecond).isEqualTo(0);
    }

    @Test
    void invalidValuesFallBackSafely() {
        var settings = settingsOf(values(
            "{\"transfer\":{\"concurrency\":0,\"rateLimitPerSecond\":1025}}"));
        assertThat(settings.concurrency()).isEqualTo(TransferSettings.DEFAULT_CONCURRENCY);
        assertThat(settings.rateLimitMbPerSecond()).isZero();

        var tooMany = settingsOf(values(
            "{\"transfer\":{\"concurrency\":11,\"rateLimitPerSecond\":-1}}"));
        assertThat(tooMany.concurrency()).isEqualTo(3);
        assertThat(tooMany.rateLimitMbPerSecond()).isZero();
    }

    @Test
    void malformedFieldOnlyFallsBackForThatField() {
        var settings = settingsOf(values(
            "{\"transfer\":{\"concurrency\":\"abc\",\"rateLimitPerSecond\":5}}"));
        assertThat(settings.concurrency()).isEqualTo(TransferSettings.DEFAULT_CONCURRENCY);
        assertThat(settings.rateLimitMbPerSecond()).isEqualTo(5);
    }

    @Test
    void textualIntegersAreAccepted() {
        var settings = settingsOf(values(
            "{\"transfer\":{\"concurrency\":\"6\",\"rateLimitPerSecond\":\"4\"}}"));
        assertThat(settings).isEqualTo(new TransferSettings(6, 4));
    }

    @Test
    void legacyFlatSettingKeysAreSupported() {
        var settings = settingsOf(values(
            "{\"transfer.concurrency\":6,\"transfer.rateLimitPerSecond\":4}"));
        assertThat(settings).isEqualTo(new TransferSettings(6, 4));

        var textual = settingsOf(values(
            "{\"transfer.concurrency\":\"6\",\"transfer.rateLimitPerSecond\":\"4\"}"));
        assertThat(textual).isEqualTo(new TransferSettings(6, 4));
    }

    @Test
    void acceptsBoundaryValues() {
        assertThat(settingsOf(values(
            "{\"transfer\":{\"concurrency\":1,\"rateLimitPerSecond\":1}}")))
            .isEqualTo(new TransferSettings(1, 1));
        assertThat(settingsOf(values(
            "{\"transfer\":{\"concurrency\":10,\"rateLimitPerSecond\":1024}}")))
            .isEqualTo(new TransferSettings(10, 1024));
        assertThat(new TransferSettings(1, 1024).rateLimitBytesPerSecond())
            .isEqualTo(1024L * 1024 * 1024);
    }

    @Test
    void fetchFailureUsesDefaults() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        when(fetcher.getSettingValues())
            .thenReturn(Mono.error(new IllegalStateException("boom")));
        var service = new MigrationSettingsService(fetcher);

        assertThat(service.current().block()).isEqualTo(TransferSettings.defaults());
    }

    @Test
    void normalizeCollectsWarningsForOutOfRangeValues() {
        var warnings = new ArrayList<String>();
        var settings = TransferSettings.normalize(99, 2048, warnings);
        assertThat(settings).isEqualTo(TransferSettings.defaults());
        assertThat(warnings).hasSize(2);
    }

    private static TransferSettings settingsOf(Map<String, JsonNode> values) {
        var fetcher = mock(ReactiveSettingFetcher.class);
        when(fetcher.getSettingValues()).thenReturn(Mono.just(values));
        return new MigrationSettingsService(fetcher).current().block();
    }

    private static Map<String, JsonNode> values(String json) {
        var result = new LinkedHashMap<String, JsonNode>();
        MAPPER.readTree(json).properties()
            .forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }
}
