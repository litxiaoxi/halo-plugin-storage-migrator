package cn.litx.storagemigrator.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class AttachmentLineageServiceTest {

    private static Attachment attachment(String name, String lineage) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        if (lineage != null) {
            metadata.setAnnotations(Map.of("storage-migrator.litx.cn/lineage", lineage));
        }
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName("source");
        attachment.setSpec(spec);
        return attachment;
    }

    @Test
    void buildCatalogListsUnselectedSameLineageLiveAttachments() {
        var client = mock(ReactiveExtensionClient.class);
        var urlService = mock(AttachmentUrlService.class);
        when(urlService.siteOrigin()).thenReturn(Optional.empty());
        when(urlService.ownUrls(any())).thenReturn(Mono.just(List.of("/upload/a.png")));
        when(client.fetch(AttachmentMigrationState.class, "line-1")).thenReturn(Mono.empty());
        var service = new AttachmentLineageService(client, urlService);
        var selected = attachment("a-1", "line-1");
        var live = attachment("a-2", "line-1");
        var other = attachment("b-1", "line-2");

        var catalog = service.buildCatalog(List.of(selected), List.of(selected, live, other))
            .block();

        assertThat(catalog.sameLineageLiveAttachments())
            .extracting(AttachmentLineageService.SameLineageLiveAttachment::attachmentName)
            .containsExactly("a-2");
    }

    @Test
    void migrationStatesResolvesLedgerNamesAndSortsLiveNames() {
        var client = mock(ReactiveExtensionClient.class);
        var service = new AttachmentLineageService(client, mock(AttachmentUrlService.class));
        var ledger = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName("line-1");
        ledger.setMetadata(metadata);
        var spec = ledger.ensureSpec();
        spec.setLineage("line-1");
        var generation = new AttachmentMigrationState.Generation();
        generation.setAttachmentName("a-old");
        generation.setJobName("job-1");
        spec.setGenerations(List.of(generation));
        var selected = attachment("a-old", "line-1");
        var liveOther = attachment("a-new", "line-1");

        var states = service.migrationStates(List.of(selected),
            List.of(selected, liveOther), Map.of("line-1", ledger));

        assertThat(states.get("a-old").liveSameLineageAttachmentNames())
            .containsExactly("a-new", "a-old");
        assertThat(states.get("a-old").latestJobName()).isEqualTo("job-1");
    }
}
