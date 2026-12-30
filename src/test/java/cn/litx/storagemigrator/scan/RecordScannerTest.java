package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.Unstructured;

class RecordScannerTest {

    private static final UrlMatcher MATCHER = UrlMatcher.of(
        new UrlPatternBuilder(Optional.of(URI.create("https://site.example.com")))
            .build(Map.of("att-1", List.of("https://site.example.com/upload/a.jpg"))));

    @Test
    void pagedScanReadsRawRecordsSoUndeclaredFieldsAreNotDropped() {
        var schemeManager = mock(SchemeManager.class);
        var client = mock(ReactiveExtensionClient.class);
        var configMapScheme = Scheme.buildFromType(ConfigMap.class);
        when(schemeManager.schemes()).thenReturn(List.of(configMapScheme));
        when(client.listNamesBy(eq(ConfigMap.class), any(ListOptions.class),
            any(run.halo.app.extension.PageRequest.class)))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(
                1, 100, 1, List.of("cm-1"))));
        var recordData = new LinkedHashMap<String, Object>();
        recordData.put("apiVersion", "v1alpha1");
        recordData.put("kind", "ConfigMap");
        recordData.put("metadata", Map.of("name", "cm-1"));
        recordData.put("data", Map.of("note", "see https://site.example.com/upload/a.jpg"));
        GroupVersionKind configMapGvk = configMapScheme.groupVersionKind();
        when(client.fetch(eq(configMapGvk), eq("cm-1")))
            .thenReturn(Mono.just(new Unstructured(recordData)));

        var outcomes = new RecordScanner(schemeManager, client)
            .scanPaged(MATCHER, 100)
            .collectList()
            .block();

        assertThat(outcomes).hasSize(1);
        assertThat(outcomes.get(0).hasHit()).isTrue();
        assertThat(outcomes.get(0).hit().fields()).extracting(FieldHit::path)
            .containsExactly("/data/note");
    }

    @Test
    void scansReadableModelsAndSkipsExcludedRecordsAndModels() {
        var schemeManager = mock(SchemeManager.class);
        var client = mock(ReactiveExtensionClient.class);
        var configMapScheme = Scheme.buildFromType(ConfigMap.class);
        var attachmentScheme = Scheme.buildFromType(
            run.halo.app.core.extension.attachment.Attachment.class);
        when(schemeManager.schemes()).thenReturn(List.of(configMapScheme, attachmentScheme));

        when(client.listAllNames(eq(ConfigMap.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just("cm-1", "storage-migrator-config"));

        var recordData = new LinkedHashMap<String, Object>();
        recordData.put("apiVersion", "v1alpha1");
        recordData.put("kind", "ConfigMap");
        recordData.put("metadata", Map.of("name", "cm-1"));
        recordData.put("data", Map.of("note", "see https://site.example.com/upload/a.jpg"));
        GroupVersionKind configMapGvk = configMapScheme.groupVersionKind();
        when(client.fetch(eq(configMapGvk), eq("cm-1")))
            .thenReturn(Mono.just(new Unstructured(recordData)));

        var outcomes = new RecordScanner(schemeManager, client)
            .scan(MATCHER)
            .collectList()
            .block();

        assertThat(outcomes).hasSize(1);
        var outcome = outcomes.get(0);
        assertThat(outcome.hasHit()).isTrue();
        assertThat(outcome.record().getName()).isEqualTo("cm-1");
        assertThat(outcome.hit().fields()).extracting(FieldHit::path)
            .containsExactly("/data/note");
        assertThat(outcome.hit().fields().get(0).attachmentNames())
            .containsExactly("att-1");
    }

    @Test
    void recordsReadFailuresWithoutStopping() {
        var schemeManager = mock(SchemeManager.class);
        var client = mock(ReactiveExtensionClient.class);
        var configMapScheme = Scheme.buildFromType(ConfigMap.class);
        when(schemeManager.schemes()).thenReturn(List.of(configMapScheme));
        when(client.listAllNames(eq(ConfigMap.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just("broken"));
        GroupVersionKind configMapGvk = configMapScheme.groupVersionKind();
        when(client.fetch(eq(configMapGvk), eq("broken")))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        var outcomes = new RecordScanner(schemeManager, client)
            .scan(MATCHER)
            .collectList()
            .block();

        assertThat(outcomes).hasSize(1);
        assertThat(outcomes.get(0).failed()).isTrue();
        assertThat(outcomes.get(0).errorMessage()).doesNotContain("boom");
    }
}
