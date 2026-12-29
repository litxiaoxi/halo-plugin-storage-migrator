package cn.litx.storagemigrator.rewrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RewriteMappingBuilderTest {

    private ReactiveExtensionClient client;
    private AttachmentUrlService urlService;
    private AttachmentLineageService lineageService;
    private RewriteMappingBuilder builder;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        urlService = mock(AttachmentUrlService.class);
        lineageService = mock(AttachmentLineageService.class);
        builder = new RewriteMappingBuilder(client, urlService, lineageService);
        when(urlService.siteOrigin()).thenReturn(Optional.of(URI.create("https://site.example.com")));
        when(urlService.listAllAttachments()).thenReturn(Mono.just(List.of(attachment("old-1"))));
        when(lineageService.historicalAliases(anyList(), anyList()))
            .thenReturn(Mono.just(Map.of()));
        when(client.fetch(eq(Attachment.class), any())).thenAnswer(invocation -> {
            String name = invocation.getArgument(1);
            return Mono.justOrEmpty("old-1".equals(name) ? attachment(name) : null);
        });
    }

    private static Attachment attachment(String name) {
        return attachment(name, null);
    }

    private static Attachment attachment(String name, String lineage) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        if (lineage != null) {
            metadata.setAnnotations(Map.of("storage-migrator.litx.cn/lineage", lineage));
        }
        attachment.setMetadata(metadata);
        return attachment;
    }

    private static MigrationItem transferred(String attachmentName, String oldPermalink,
        Map<String, String> oldThumbs, String newPermalink, Map<String, String> newThumbs) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-" + attachmentName);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName(attachmentName);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setPermalink(oldPermalink);
        snapshot.setThumbnails(oldThumbs);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setNewAttachmentName("new-" + attachmentName);
        status.setNewPermalink(newPermalink);
        status.setNewThumbnails(newThumbs);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    @Test
    void mapsPermalinkAndSameSizeThumbnailsWithFallbackToNewPermalink() {
        var oldThumbs = new LinkedHashMap<String, String>();
        oldThumbs.put("small", "https://site.example.com/upload/old/s.jpg");
        oldThumbs.put("large", "https://site.example.com/upload/old/l.jpg");
        var newThumbs = new LinkedHashMap<String, String>();
        newThumbs.put("small", "https://site.example.com/upload/new/s.jpg");
        var item = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            oldThumbs, "https://site.example.com/upload/new/b.jpg", newThumbs);

        var result = builder.build(List.of(item)).block();

        assertThat(result.hasConflict()).isFalse();
        assertThat(result.entries()).extracting(e -> e.getOldUrl() + "->" + e.getNewUrl() + "|"
                + e.getAttachmentName())
            .containsExactly(
                "https://site.example.com/upload/old/a.jpg->https://site.example.com/upload/new/b.jpg|old-1",
                "https://site.example.com/upload/old/s.jpg->https://site.example.com/upload/new/s.jpg|old-1",
                "https://site.example.com/upload/old/l.jpg->https://site.example.com/upload/new/b.jpg|old-1");
    }

    @Test
    void includesHistoricalAliasesOfDeletedAncestors() {
        var aliasThumbs = Map.of("small", "https://site.example.com/upload/anc/s.jpg");
        when(lineageService.historicalAliases(anyList(), anyList()))
            .thenReturn(Mono.just(Map.of("old-1", List.of(
                new AttachmentLineageService.AliasGeneration(
                    "https://site.example.com/upload/anc/x.jpg", aliasThumbs)))));
        var item = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg",
            Map.of("small", "https://site.example.com/upload/new/s.jpg"));

        var result = builder.build(List.of(item)).block();

        assertThat(result.hasConflict()).isFalse();
        assertThat(result.entries()).extracting(e -> e.getOldUrl() + "->" + e.getNewUrl())
            .containsExactly(
                "https://site.example.com/upload/old/a.jpg->https://site.example.com/upload/new/b.jpg",
                "https://site.example.com/upload/anc/x.jpg->https://site.example.com/upload/new/b.jpg",
                "https://site.example.com/upload/anc/s.jpg->https://site.example.com/upload/new/s.jpg");
    }

    @Test
    void skipsIdenticalOldAndNewUrls() {
        var item = transferred("old-1", "https://site.example.com/upload/same.jpg",
            Map.of(), "https://site.example.com/upload/same.jpg", Map.of());

        var result = builder.build(List.of(item)).block();

        assertThat(result.hasConflict()).isFalse();
        assertThat(result.entries()).isEmpty();
    }

    @Test
    void ignoresNonTransferredItems() {
        var item = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());
        item.getStatus().setUploadState(UploadState.FAILED);

        var result = builder.build(List.of(item)).block();

        assertThat(result.entries()).isEmpty();
    }

    @Test
    void detectsSameOldUrlMappingToDifferentNewUrls() {
        var item1 = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());
        var item2 = transferred("old-2", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/c.jpg", Map.of());
        when(client.fetch(eq(Attachment.class), eq("old-2")))
            .thenReturn(Mono.just(attachment("old-2")));

        var result = builder.build(List.of(item1, item2)).block();

        assertThat(result.hasConflict()).isTrue();
        assertThat(result.entries()).isEmpty();
        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.conflicts().get(0).oldUrl())
            .isEqualTo("https://site.example.com/upload/old/a.jpg");
        assertThat(result.conflicts().get(0).attachmentNames()).containsExactly("old-1", "old-2");
        assertThat(RewriteMappingBuilder.toConflictDetails(result.conflicts()))
            .extracting(map -> map.get("oldUrl")).containsExactly(
                "https://site.example.com/upload/old/a.jpg");
    }

    @Test
    void sameLineageDuplicatesPickDeterministicTargetInsteadOfConflict() {
        var item1 = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/c.jpg", Map.of());
        var item2 = transferred("old-2", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());
        when(client.fetch(eq(Attachment.class), eq("old-1")))
            .thenReturn(Mono.just(attachment("old-1", "lineage-1")));
        when(client.fetch(eq(Attachment.class), eq("old-2")))
            .thenReturn(Mono.just(attachment("old-2", "lineage-1")));

        var result = builder.build(List.of(item2, item1)).block();

        assertThat(result.hasConflict()).isFalse();
        assertThat(result.entries()).singleElement()
            .satisfies(entry -> assertThat(entry.getNewUrl())
                .isEqualTo("https://site.example.com/upload/new/c.jpg"));
        assertThat(result.entries().get(0).getAttachmentName()).isEqualTo("old-1");
    }

    @Test
    void recordsNewAttachmentNameAndCarriesRenamesIntoMatcherAndReplacer() {
        var item = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());

        var result = builder.build(List.of(item)).block();

        assertThat(result.entries()).singleElement()
            .satisfies(entry -> assertThat(entry.getNewAttachmentName()).isEqualTo("new-old-1"));
        var patternBuilder = RewriteMappingBuilder.patternBuilder(
            Optional.of(URI.create("https://site.example.com")));
        assertThat(RewriteMappingBuilder.matcher(result.entries(), patternBuilder)
            .attachmentRenames()).containsExactlyEntriesOf(Map.of("old-1", "new-old-1"));
        assertThat(RewriteMappingBuilder.replacer(result.entries(), patternBuilder)
            .attachmentRenames()).containsExactlyEntriesOf(Map.of("old-1", "new-old-1"));
    }

    @Test
    void sameOldUrlToSameNewUrlIsNotAConflict() {
        var item1 = transferred("old-1", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());
        var item2 = transferred("old-2", "https://site.example.com/upload/old/a.jpg",
            Map.of(), "https://site.example.com/upload/new/b.jpg", Map.of());
        when(client.fetch(eq(Attachment.class), eq("old-2")))
            .thenReturn(Mono.just(attachment("old-2")));

        var result = builder.build(List.of(item1, item2)).block();

        assertThat(result.hasConflict()).isFalse();
        assertThat(result.entries()).hasSize(1);
    }
}
