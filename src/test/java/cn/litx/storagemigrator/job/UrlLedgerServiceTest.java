package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class UrlLedgerServiceTest {

    private ReactiveExtensionClient client;
    private UrlLedgerService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        service = new UrlLedgerService(client);
    }

    private static AttachmentMigrationState.Generation generation(String jobName, String attachmentName) {
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName(jobName);
        generation.setSourceAttachmentName("old");
        generation.setAttachmentName(attachmentName);
        generation.setPolicyName("target");
        generation.setSourcePolicyName("source");
        generation.setPermalink("/upload/new.png");
        generation.setCreatedAt(Instant.now());
        return generation;
    }

    private static AttachmentMigrationState ledger(String lineage,
        AttachmentMigrationState.Generation... generations) {
        var state = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName(lineage);
        state.setMetadata(metadata);
        var spec = state.ensureSpec();
        spec.setLineage(lineage);
        spec.setGenerations(new ArrayList<>(List.of(generations)));
        return state;
    }

    @Test
    void createsLedgerWhenAbsent() {
        when(client.fetch(AttachmentMigrationState.class, "lineage-1")).thenReturn(Mono.empty());
        when(client.create(any(AttachmentMigrationState.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var result = service.appendGeneration("lineage-1",
            generation("job-1", "new-1")).block();
        assertThat(result).isNotNull();
        assertThat(result.getMetadata().getName()).isEqualTo("lineage-1");
        assertThat(result.getSpec().getLineage()).isEqualTo("lineage-1");
        assertThat(result.getSpec().getGenerations()).hasSize(1);
    }

    @Test
    void appendsGenerationToExistingLedger() {
        var existing = ledger("lineage-1", generation("job-1", "new-1"));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));
        when(client.update(any(AttachmentMigrationState.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var result = service.appendGeneration("lineage-1",
            generation("job-2", "new-2")).block();
        assertThat(result.getSpec().getGenerations()).hasSize(2);
        assertThat(result.getSpec().getGenerations().get(0).getAttachmentName()).isEqualTo("new-1");
        assertThat(result.getSpec().getGenerations().get(1).getAttachmentName()).isEqualTo("new-2");
    }

    @Test
    void appendIsIdempotentPerJobAndAttachment() {
        var existing = ledger("lineage-1", generation("job-1", "new-1"));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));
        var result = service.appendGeneration("lineage-1",
            generation("job-1", "new-1")).block();
        assertThat(result.getSpec().getGenerations()).hasSize(1);
        verify(client, never()).update(any());
        verify(client, never()).create(any());
    }

    @Test
    void retriesOnOptimisticConflictAndKeepsExistingNodes() {
        var first = ledger("lineage-1", generation("job-1", "new-1"));
        var second = ledger("lineage-1", generation("job-1", "new-1"),
            generation("job-2", "new-2"));
        var calls = new AtomicInteger();
        when(client.fetch(AttachmentMigrationState.class, "lineage-1")).thenAnswer(invocation ->
            Mono.just(calls.getAndIncrement() == 0 ? first : second));
        var updates = new AtomicInteger();
        when(client.update(any(AttachmentMigrationState.class))).thenAnswer(invocation -> {
            if (updates.getAndIncrement() == 0) {
                return Mono.error(new OptimisticLockingFailureException());
            }
            return Mono.just(invocation.getArgument(0));
        });
        var result = service.appendGeneration("lineage-1",
            generation("job-3", "new-3")).block();
        assertThat(result.getSpec().getGenerations()).hasSize(3);
        assertThat(result.getSpec().getGenerations())
            .extracting(AttachmentMigrationState.Generation::getAttachmentName)
            .containsExactly("new-1", "new-2", "new-3");
        verify(client, times(2)).update(any());
    }

    @Test
    void appendReplacesNodeWhenSameJobItemIsRetriedWithNewAttachment() {
        var existing = ledger("lineage-1", generation("job-1", "new-1"));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));
        when(client.update(any(AttachmentMigrationState.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var result = service.appendGeneration("lineage-1",
            generation("job-1", "new-2")).block();
        assertThat(result.getSpec().getGenerations()).hasSize(1);
        assertThat(result.getSpec().getGenerations().get(0).getAttachmentName())
            .isEqualTo("new-2");
        verify(client, times(1)).update(any());
    }

    @Test
    void appendKeepsDistinctNodesForSameJobDifferentSourceAttachments() {
        var existing = ledger("lineage-1", generation("job-1", "new-1"));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));
        when(client.update(any(AttachmentMigrationState.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var otherSource = generation("job-1", "new-2");
        otherSource.setSourceAttachmentName("old-2");
        var result = service.appendGeneration("lineage-1", otherSource).block();
        assertThat(result.getSpec().getGenerations()).hasSize(2);
        assertThat(result.getSpec().getGenerations())
            .extracting(AttachmentMigrationState.Generation::getAttachmentName)
            .containsExactly("new-1", "new-2");
    }

    @Test
    void locationAnnotationsWhitelistOnlyStorageKeys() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        var annotations = new LinkedHashMap<String, String>();
        annotations.put("storage.halo.run/local-relative-path", "upload/a.png");
        annotations.put("storage.halo.run/uri", "s3://bucket/a");
        annotations.put("bucket", "b1");
        annotations.put("key", "k1");
        annotations.put("storage-migrator.litx.cn/lineage", "lin");
        annotations.put("business-tag", "secret-business");
        metadata.setAnnotations(annotations);
        attachment.setMetadata(metadata);
        Map<String, String> result = UrlLedgerService.locationAnnotations(attachment);
        assertThat(result).containsEntry("storage.halo.run/local-relative-path", "upload/a.png")
            .containsEntry("storage.halo.run/uri", "s3://bucket/a")
            .containsEntry("bucket", "b1")
            .containsEntry("key", "k1")
            .doesNotContainKey("storage-migrator.litx.cn/lineage")
            .doesNotContainKey("business-tag");
    }

    @Test
    void revokeJobGenerationsMarksOnlyMatchingNodesAndKeepsThem() {
        var matching = generation("job-1", "new-1");
        var other = generation("job-2", "new-2");
        var alreadyRevoked = generation("job-1", "new-0");
        alreadyRevoked.setRevoked(true);
        var existing = ledger("lineage-1", matching, other, alreadyRevoked);
        when(client.list(org.mockito.ArgumentMatchers.eq(AttachmentMigrationState.class),
            any(), any(Comparator.class))).thenReturn(Flux.just(existing));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));
        when(client.update(any(AttachmentMigrationState.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var count = service.revokeJobGenerations("job-1").block();

        assertThat(count).isEqualTo(1);
        assertThat(matching.getRevoked()).isTrue();
        assertThat(matching.getRevokedAt()).isNotNull();
        assertThat(alreadyRevoked.getRevokedAt()).isNull();
        assertThat(other.getRevoked()).isNull();
        assertThat(existing.getSpec().getGenerations()).hasSize(3);
        verify(client, times(1)).update(any());
    }

    @Test
    void revokeJobGenerationsIsIdempotent() {
        var revoked = generation("job-1", "new-1");
        revoked.setRevoked(true);
        revoked.setRevokedAt(Instant.now());
        var existing = ledger("lineage-1", revoked);
        when(client.list(org.mockito.ArgumentMatchers.eq(AttachmentMigrationState.class),
            any(), any(Comparator.class))).thenReturn(Flux.just(existing));
        when(client.fetch(AttachmentMigrationState.class, "lineage-1"))
            .thenReturn(Mono.just(existing));

        var count = service.revokeJobGenerations("job-1").block();

        assertThat(count).isZero();
        verify(client, never()).update(any());
    }

    private static final class OptimisticLockingFailureException extends RuntimeException {
    }
}
