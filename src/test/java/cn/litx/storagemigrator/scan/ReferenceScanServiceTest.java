package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.model.RecordRef;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

class ReferenceScanServiceTest {

    private RecordScanner recordScanner;
    private AttachmentUrlService urlService;
    private ReferenceScanService service;

    @BeforeEach
    void setUp() {
        recordScanner = mock(RecordScanner.class);
        urlService = mock(AttachmentUrlService.class);
        when(urlService.siteOrigin()).thenReturn(Optional.of(URI.create("http://localhost:3005")));
        service = new ReferenceScanService(recordScanner, urlService);
    }

    @Test
    void blankUrlsAreNeverReferencedWithoutScanning() {
        assertThat(service.isAnyReferenced(List.of("", " ")).block()).isFalse();
        assertThat(service.isAnyReferenced(null).block()).isFalse();
        verify(recordScanner, never()).scan(any());
    }

    @Test
    void anyHitReportsReferencedAndBuildsMatchingPatterns() {
        var hit = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"),
            "Title", "/archives/p",
            List.of(new FieldHit("/spec/cover", List.of("att-old"), 1)), 1);
        when(recordScanner.scan(any())).thenReturn(Flux.just(ScanOutcome.hit(hit)));

        var referenced = service.isAnyReferenced(List.of("/upload/a.png")).block();

        assertThat(referenced).isTrue();
        var captor = ArgumentCaptor.forClass(UrlMatcher.class);
        verify(recordScanner).scan(captor.capture());
        var matcher = captor.getValue();
        assertThat(matcher.matches("![cover](/upload/a.png)")).isTrue();
        assertThat(matcher.matches("![cover](http://localhost:3005/upload/a.png)")).isTrue();
        assertThat(matcher.matches("![cover](/upload/other.png)")).isFalse();
    }

    @Test
    void noHitsReportsNotReferenced() {
        when(recordScanner.scan(any())).thenReturn(Flux.empty());
        assertThat(service.isAnyReferenced(List.of("/upload/a.png")).block()).isFalse();
    }

    @Test
    void anyHitStopsScanningWithoutCollectingAllHits() {
        var hit = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"),
            "Title", "/archives/p",
            List.of(new FieldHit("/spec/cover", List.of("att-old"), 1)), 1);
        when(recordScanner.scan(any())).thenReturn(Flux.concat(
            Flux.just(ScanOutcome.hit(hit)),
            Flux.error(new AssertionError("scan continued after the first hit"))));

        assertThat(service.isAnyReferenced(List.of("/upload/a.png")).block()).isTrue();
    }

    @Test
    void scanByNameReportsHitsMatchedOwnersAndErrors() {
        var hitOne = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"),
            "Title", "/archives/p",
            List.of(new FieldHit("/spec/cover", List.of("item-1"), 1)), 1);
        var hitTwo = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-2"),
            null, null,
            List.of(new FieldHit("/spec/content", List.of("item-2"), 2)), 2);
        when(recordScanner.scan(any())).thenReturn(Flux.just(
            ScanOutcome.hit(hitOne),
            ScanOutcome.error(new RecordRef("content.halo.run", "v1alpha1", "Post", "bad"),
                "read_failed"),
            ScanOutcome.hit(hitTwo)));

        var result = service.scanByName(Map.of(
            "item-1", List.of("/upload/a.png"),
            "item-2", List.of("/upload/b.png"),
            "item-3", List.of("/upload/c.png"))).block();

        assertThat(result).isNotNull();
        assertThat(result.hits()).hasSize(2);
        assertThat(result.referenced()).isTrue();
        assertThat(result.matchedOwners()).containsExactlyInAnyOrder("item-1", "item-2");
        assertThat(result.errors()).hasSize(1);
    }

    @Test
    void scanErrorsAreReportedAndProduceScanFailedError() {
        var result = new ReferenceScanService.ScanResult(List.of(),
            List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "bad")), Set.of());

        assertThat(result.hasErrors()).isTrue();
        assertThat(result.referenced()).isFalse();
        assertThat(ReferenceScanService.scanFailed(result).getMessage())
            .contains("引用扫描失败")
            .contains("content.halo.run/v1alpha1/Post/bad");
        assertThat(new ReferenceScanService.ScanResult(List.of(), List.of(), Set.of())
            .hasErrors()).isFalse();
    }

    @Test
    void scanByNameWithoutUrlsReturnsEmptyWithoutScanning() {
        var result = service.scanByName(Map.of("item-1", List.of(" "))).block();
        assertThat(result.referenced()).isFalse();
        verify(recordScanner, never()).scan(any());
    }
}
