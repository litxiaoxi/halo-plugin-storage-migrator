package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.match.UrlPatternBuilder;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MappingConflictDetectorTest {

    private final UrlPatternBuilder builder =
        new UrlPatternBuilder(Optional.of(URI.create("https://site.example.com")));

    @Test
    void detectsSameCanonicalUrlAcrossAttachments() {
        var urls = new LinkedHashMap<String, List<String>>();
        urls.put("att-1", List.of("/upload/a.jpg"));
        urls.put("att-2", List.of("https://site.example.com/upload/a.jpg",
            "https://site.example.com/upload/b.jpg"));
        var conflicts = MappingConflictDetector.detect(urls, builder);
        assertThat(conflicts).hasSize(1);
        assertThat(conflicts.get(0).oldUrl())
            .isEqualTo("https://site.example.com/upload/a.jpg");
        assertThat(conflicts.get(0).attachmentNames())
            .containsExactly("att-1", "att-2");
    }

    @Test
    void sameLineageAttachmentsSharingHistoricalUrlAreNotAConflict() {
        var urls = new LinkedHashMap<String, List<String>>();
        urls.put("att-1", List.of("https://site.example.com/upload/old.jpg"));
        urls.put("att-2", List.of("https://site.example.com/upload/old.jpg"));
        var conflicts = MappingConflictDetector.detect(urls,
            Map.of("att-1", "lineage-1", "att-2", "lineage-1"), builder);
        assertThat(conflicts).isEmpty();
    }

    @Test
    void differentLineagesSharingUrlStillConflict() {
        var urls = new LinkedHashMap<String, List<String>>();
        urls.put("att-1", List.of("https://site.example.com/upload/old.jpg"));
        urls.put("att-2", List.of("https://site.example.com/upload/old.jpg"));
        var conflicts = MappingConflictDetector.detect(urls,
            Map.of("att-1", "lineage-1", "att-2", "lineage-2"), builder);
        assertThat(conflicts).hasSize(1);
    }

    @Test
    void noConflictWhenUrlsDiffer() {
        var urls = new LinkedHashMap<String, List<String>>();
        urls.put("att-1", List.of("/upload/a.jpg", "/upload/thumb-a.jpg"));
        urls.put("att-2", List.of("/upload/b.jpg"));
        assertThat(MappingConflictDetector.detect(urls, builder)).isEmpty();
    }
}
