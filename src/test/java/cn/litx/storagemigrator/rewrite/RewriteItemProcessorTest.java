package cn.litx.storagemigrator.rewrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.match.UrlReplacement;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.support.Digests;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;

class RewriteItemProcessorTest {

    private static final String OLD = "https://old.example.com/upload/a.jpg";
    private static final String NEW = "https://new.example.com/upload/b.jpg";

    private ReactiveExtensionClient client;
    private RewriteCoordinator coordinator;
    private RewriteItemProcessor processor;

    private final AtomicReference<RewriteItem> itemRef = new AtomicReference<>();
    private final AtomicReference<Unstructured> recordRef = new AtomicReference<>();
    private final List<String> events = new ArrayList<>();
    private final AtomicInteger recordUpdateCalls = new AtomicInteger();
    private final List<RuntimeException> updateFailures = new ArrayList<>();

    static final class OptimisticLockingFailureException extends RuntimeException {
    }

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        coordinator = new RewriteCoordinator();
        processor = new RewriteItemProcessor(client, new ExtensionOps(client), coordinator);

        when(client.fetch(eq(RewriteItem.class), eq("rw-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(itemRef.get()));
        when(client.update(any(RewriteItem.class))).thenAnswer(invocation -> {
            RewriteItem item = invocation.getArgument(0);
            events.add("item:" + (item.getStatus() == null ? null : item.getStatus().getState()));
            return Mono.just(item);
        });
        when(client.fetch(any(GroupVersionKind.class), eq("post-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(recordRef.get()));
        when(client.update(any(Unstructured.class))).thenAnswer(invocation -> {
            recordUpdateCalls.incrementAndGet();
            events.add("record");
            if (!updateFailures.isEmpty()) {
                throw updateFailures.remove(0);
            }
            Unstructured submitted = invocation.getArgument(0);
            long version = ((Number) ((Map<?, ?>) submitted.getData().get("metadata"))
                .get("version")).longValue() + 1;
            var data = new LinkedHashMap<String, Object>(submitted.getData());
            @SuppressWarnings("unchecked")
            var metadata = new LinkedHashMap<String, Object>(
                (Map<String, Object>) data.get("metadata"));
            metadata.put("version", version);
            data.put("metadata", metadata);
            var updated = new Unstructured(data);
            recordRef.set(updated);
            return Mono.just(updated);
        });
    }

    private static UrlReplacer replacer() {
        return UrlReplacer.of(new UrlPatternBuilder(Optional.empty()),
            List.of(new UrlReplacement(OLD, NEW, "old-1")));
    }

    private static RewriteItem rewriteItem(RewriteItemState state) {
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName("rw-1");
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-1");
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = item.ensureStatus();
        status.setState(state);
        status.setReplacedCount(0);
        return item;
    }

    private static Unstructured postRecord(String cover, long version) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "post-1");
        metadata.put("version", version);
        var spec = new LinkedHashMap<String, Object>();
        spec.put("title", "Title");
        spec.put("cover", cover);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", metadata);
        data.put("spec", spec);
        return new Unstructured(data);
    }

    @Test
    void pendingItemPersistsIntentBeforeUpdateAndConfirmsRewritten() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 7L));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result).isNotNull();
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(result.getStatus().getRecordVersion()).isEqualTo(8L);
        assertThat(result.getStatus().getReplacedCount()).isEqualTo(1);
        assertThat(result.getStatus().getFields()).hasSize(1);
        var field = result.getStatus().getFields().get(0);
        assertThat(field.getPath()).isEqualTo("/spec/cover");
        assertThat(field.getReplacements()).isEqualTo(1);
        assertThat(field.getAttachmentNames()).containsExactly("old-1");
        assertThat(field.getBeforeHash()).isEqualTo(Digests.sha256Hex(OLD));
        assertThat(field.getAfterHash()).isEqualTo(Digests.sha256Hex(NEW));
        // Intent (WRITING) must be persisted before the record update.
        assertThat(events).containsExactly("item:WRITING", "record", "item:REWRITTEN");
        var recordSpec = (Map<?, ?>) recordRef.get().getData().get("spec");
        assertThat(recordSpec.get("cover")).isEqualTo(NEW);
        assertThat(((Map<?, ?>) recordRef.get().getData().get("metadata")).get("version"))
            .isEqualTo(8L);
    }

    @Test
    void failAfterErrorMarksPendingItemFailed() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);

        var result = processor.failAfterError("rw-1", new IllegalStateException("read failed"))
            .block();

        assertThat(result).isNotNull();
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
        assertThat(result.getStatus().getError()).isNotNull();
        assertThat(result.getStatus().getError().getMessage()).contains("改写过程异常");
    }

    @Test
    void failAfterErrorPreservesWritingIntentForConvergence() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);

        var result = processor.failAfterError("rw-1", new IllegalStateException("read failed"))
            .block();

        assertThat(result).isNotNull();
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.WRITING);
        assertThat(result.getStatus().getFields()).hasSize(1);
        assertThat(result.getStatus().getError()).isNull();
    }

    @Test
    void pendingItemWithoutReferenceMarksNoReference() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(postRecord("https://other.example.com/x.jpg", 3L));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.NO_REFERENCE);
        assertThat(result.getStatus().getFields()).isNullOrEmpty();
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void missingOrDeletingRecordMarksSkippedDeleted() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(null);

        var missing = processor.process("job-1", item, replacer()).block();
        assertThat(missing.getStatus().getState()).isEqualTo(RewriteItemState.SKIPPED_DELETED);

        var deleting = postRecord(OLD, 2L);
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) deleting.getData().get("metadata");
        metadata.put("deletionTimestamp", "2026-12-27T00:00:00Z");
        itemRef.set(rewriteItem(RewriteItemState.PENDING));
        recordRef.set(deleting);
        var result = processor.process("job-1", itemRef.get(), replacer()).block();
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.SKIPPED_DELETED);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void optimisticConflictRetriesWithRecomputedContent() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 10L));
        updateFailures.add(new OptimisticLockingFailureException());
        // Between conflict and retry, the record changes externally.
        when(client.update(any(Unstructured.class))).thenAnswer(invocation -> {
            recordUpdateCalls.incrementAndGet();
            events.add("record");
            if (!updateFailures.isEmpty()) {
                // Simulate concurrent edit: replace stored record with a newer version.
                var fresh = postRecord("see " + OLD, 12L);
                recordRef.set(fresh);
                return Mono.error(updateFailures.remove(0));
            }
            Unstructured submitted = invocation.getArgument(0);
            @SuppressWarnings("unchecked")
            var metadata = (Map<String, Object>) submitted.getData().get("metadata");
            long version = ((Number) metadata.get("version")).longValue() + 1;
            var data = new LinkedHashMap<String, Object>(submitted.getData());
            metadata.put("version", version);
            data.put("metadata", metadata);
            var updated = new Unstructured(data);
            recordRef.set(updated);
            return Mono.just(updated);
        });

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(recordUpdateCalls.get()).isEqualTo(2);
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(result.getStatus().getRecordVersion()).isEqualTo(13L);
        assertThat(result.getStatus().getFields().get(0).getBeforeHash())
            .isEqualTo(Digests.sha256Hex("see " + OLD));
        assertThat(result.getStatus().getFields().get(0).getAfterHash())
            .isEqualTo(Digests.sha256Hex("see " + NEW));
        var recordSpec = (Map<?, ?>) recordRef.get().getData().get("spec");
        assertThat(recordSpec.get("cover")).isEqualTo("see " + NEW);
    }

    @Test
    void conflictRetriesExhaustedMarksFailed() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 10L));
        when(client.update(any(Unstructured.class))).thenAnswer(invocation -> {
            recordUpdateCalls.incrementAndGet();
            return Mono.error(new OptimisticLockingFailureException());
        });

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(recordUpdateCalls.get()).isEqualTo(RewriteItemProcessor.MAX_WRITE_ATTEMPTS);
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
        assertThat(result.getStatus().getError().getCode())
            .isEqualTo(RewriteItemProcessor.ERROR_UPDATE_CONFLICT);
    }

    private static RewriteItem writingItem(String beforeValue, String afterValue, long version) {
        var item = rewriteItem(RewriteItemState.WRITING);
        var field = new RewriteItem.RewriteField();
        field.setPath("/spec/cover");
        field.setReplacements(1);
        field.setAttachmentNames(List.of("old-1"));
        field.setBeforeHash(Digests.sha256Hex(beforeValue));
        field.setAfterHash(Digests.sha256Hex(afterValue));
        var status = item.getStatus();
        status.setFields(List.of(field));
        status.setReplacedCount(1);
        return item;
    }

    @Test
    void writingConvergesToRewrittenWhenFieldsMatchAfterHash() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        recordRef.set(postRecord(NEW, 9L));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(result.getStatus().getRecordVersion()).isEqualTo(9L);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void writingRetriesOnceWhenFieldsMatchBeforeHash() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 9L));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(recordUpdateCalls.get()).isEqualTo(1);
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(result.getStatus().getRecordVersion()).isEqualTo(10L);
        assertThat(((Map<?, ?>) recordRef.get().getData().get("spec")).get("cover"))
            .isEqualTo(NEW);
    }

    @Test
    void writingUpdateErrorKeepsWritingIntentForLaterConvergence() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 9L));
        when(client.update(any(Unstructured.class)))
            .thenReturn(Mono.error(new IllegalStateException("timeout")));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.WRITING);
        assertThat(result.getStatus().getFields()).hasSize(1);
        assertThat(result.getStatus().getError()).isNull();
    }

    @Test
    void writingMarksFailedWhenFieldsWereModifiedExternally() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        recordRef.set(postRecord("externally changed", 9L));

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
        assertThat(result.getStatus().getError().getCode())
            .isEqualTo(RewriteItemProcessor.ERROR_STATE_INCONSISTENT);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void writingMarksFailedWhenFieldMissing() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        var record = postRecord(OLD, 9L);
        @SuppressWarnings("unchecked")
        var spec = (Map<String, Object>) record.getData().get("spec");
        spec.remove("cover");
        recordRef.set(record);

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
    }

    @Test
    void writingConvergesDeletedRecordToSkippedDeleted() {
        var item = writingItem(OLD, NEW, 9L);
        itemRef.set(item);
        recordRef.set(null);

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.SKIPPED_DELETED);
    }

    @Test
    void stopRequestedPreventsRecordUpdate() {
        var item = rewriteItem(RewriteItemState.PENDING);
        itemRef.set(item);
        recordRef.set(postRecord(OLD, 1L));
        coordinator.requestStop("job-1");

        var result = processor.process("job-1", item, replacer()).block();

        assertThat(result).isNull();
        assertThat(recordUpdateCalls.get()).isZero();
        assertThat(itemRef.get().getStatus().getState()).isEqualTo(RewriteItemState.PENDING);
        verify(client, never()).update(any(Unstructured.class));
    }

    @Test
    void rewritesUserAvatarUrlAndAttachmentNameAnnotationsTogether() {
        when(client.fetch(any(GroupVersionKind.class), eq("admin")))
            .thenAnswer(invocation -> Mono.justOrEmpty(recordRef.get()));
        var item = rewriteItem(RewriteItemState.PENDING);
        item.getSpec().setGroup("");
        item.getSpec().setKind("User");
        item.getSpec().setName("admin");
        itemRef.set(item);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "admin");
        metadata.put("version", 7L);
        metadata.put("annotations", new LinkedHashMap<>(Map.of(
            "halo.run/avatar-attachment-name", "old-1",
            "halo.run/last-avatar-attachment-name", "old-1")));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "User");
        data.put("metadata", metadata);
        data.put("spec", new LinkedHashMap<>(Map.of("avatar", OLD)));
        recordRef.set(new Unstructured(data));
        var renameReplacer = UrlReplacer.of(new UrlPatternBuilder(Optional.empty()),
            List.of(new UrlReplacement(OLD, NEW, "old-1")), Map.of("old-1", "new-1"));

        var result = processor.process("job-1", item, renameReplacer).block();

        assertThat(result).isNotNull();
        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(result.getStatus().getReplacedCount()).isEqualTo(3);
        assertThat(result.getStatus().getFields()).extracting(
                RewriteItem.RewriteField::getPath)
            .containsExactlyInAnyOrder("/spec/avatar",
                "/metadata/annotations/halo.run~1avatar-attachment-name",
                "/metadata/annotations/halo.run~1last-avatar-attachment-name");
        var annotations = (Map<?, ?>) ((Map<?, ?>) recordRef.get().getData()
            .get("metadata")).get("annotations");
        assertThat(annotations.get("halo.run/avatar-attachment-name")).isEqualTo("new-1");
        assertThat(annotations.get("halo.run/last-avatar-attachment-name"))
            .isEqualTo("new-1");
        assertThat(((Map<?, ?>) recordRef.get().getData().get("spec")).get("avatar"))
            .isEqualTo(NEW);
    }
}
