package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class AttachmentLineageHistoricalAliasesTest {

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

    private static AttachmentMigrationState.Generation generation(String jobName,
        String sourceName, String sourcePermalink, String attachmentName, Instant at) {
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName(jobName);
        generation.setSourceAttachmentName(sourceName);
        generation.setSourcePermalink(sourcePermalink);
        generation.setSourceThumbnails(Map.of("small", sourcePermalink + "?small"));
        generation.setAttachmentName(attachmentName);
        generation.setPolicyName("target");
        generation.setSourcePolicyName("source");
        generation.setCreatedAt(at);
        return generation;
    }

    @Test
    void includesOnlyDeletedAncestorGenerations() {
        var client = mock(ReactiveExtensionClient.class);
        var urlService = mock(AttachmentUrlService.class);
        var service = new AttachmentLineageService(client, urlService);
        var ledger = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName("old-3");
        ledger.setMetadata(metadata);
        var spec = ledger.ensureSpec();
        spec.setLineage("old-3");
        var t = Instant.parse("2026-01-01T00:00:00Z");
        // old-1 (deleted) -> old-2 (still live) -> old-3 (selected)
        spec.setGenerations(List.of(
            generation("job-a", "old-1", "https://s/old-1.jpg", "old-2", t),
            generation("job-b", "old-2", "https://s/old-2.jpg", "old-3", t.plusSeconds(60))));
        when(client.fetch(AttachmentMigrationState.class, "old-3"))
            .thenReturn(Mono.just(ledger));
        var selected = List.of(attachment("old-3", "old-3"));
        var all = List.of(attachment("old-2", "old-3"), attachment("old-3", "old-3"));

        var aliases = service.historicalAliases(selected, all).block();

        assertThat(aliases).containsKey("old-3");
        // old-2 is still live: not an alias; old-1 record is missing: alias included.
        assertThat(aliases.get("old-3")).extracting(AttachmentLineageService.AliasGeneration::sourcePermalink)
            .containsExactly("https://s/old-1.jpg");
        assertThat(aliases.get("old-3").get(0).sourceThumbnails())
            .containsEntry("small", "https://s/old-1.jpg?small");
    }

    @Test
    void liveAncestorUrlsAreNotIncluded() {
        var client = mock(ReactiveExtensionClient.class);
        var urlService = mock(AttachmentUrlService.class);
        var service = new AttachmentLineageService(client, urlService);
        var ledger = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName("old-2");
        ledger.setMetadata(metadata);
        var spec = ledger.ensureSpec();
        spec.setLineage("old-2");
        var t = Instant.parse("2026-01-01T00:00:00Z");
        spec.setGenerations(List.of(
            generation("job-a", "old-1", "https://s/old-1.jpg", "old-2", t)));
        when(client.fetch(AttachmentMigrationState.class, "old-2"))
            .thenReturn(Mono.just(ledger));
        var selected = List.of(attachment("old-2", "old-2"));
        var all = List.of(attachment("old-1", "old-2"), attachment("old-2", "old-2"));

        var aliases = service.historicalAliases(selected, all).block();

        assertThat(aliases.get("old-2")).isEmpty();
    }

}
