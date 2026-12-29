package cn.litx.storagemigrator.rollback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.model.ConflictAction;
import cn.litx.storagemigrator.model.RewriteConflictReason;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.Digests;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

class RollbackItemProcessorTest {

    private static final String OLD = "https://old.example.com/upload/a.jpg";
    private static final String NEW = "https://new.example.com/upload/b.jpg";

    private ReactiveExtensionClient client;
    private RollbackItemProcessor processor;

    private final AtomicReference<RewriteItem> itemRef = new AtomicReference<>();
    private final AtomicReference<Unstructured> recordRef = new AtomicReference<>();
    private final AtomicInteger recordUpdateCalls = new AtomicInteger();
    private final Deque<RuntimeException> updateFailures = new ArrayDeque<>();
    private final MigrationJob job = job();

    static final class OptimisticLockingFailureException extends RuntimeException {
    }

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        var urlService = mock(AttachmentUrlService.class);
        when(urlService.siteOrigin()).thenReturn(Optional.empty());
        processor = new RollbackItemProcessor(client, new ExtensionOps(client), urlService);

        when(client.fetch(eq(RewriteItem.class), eq("rw-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(itemRef.get()));
        when(client.update(any(RewriteItem.class))).thenAnswer(invocation ->
            Mono.just(invocation.getArgument(0)));
        when(client.fetch(any(GroupVersionKind.class), eq("post-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(recordRef.get()));
        when(client.update(any(Unstructured.class))).thenAnswer(invocation -> {
            recordUpdateCalls.incrementAndGet();
            if (!updateFailures.isEmpty()) {
                return Mono.error(updateFailures.removeFirst());
            }
            Unstructured submitted = invocation.getArgument(0);
            @SuppressWarnings("unchecked")
            var metadata = new LinkedHashMap<String, Object>(
                (Map<String, Object>) submitted.getData().get("metadata"));
            long version = ((Number) metadata.get("version")).longValue() + 1;
            metadata.put("version", version);
            var data = new LinkedHashMap<String, Object>(submitted.getData());
            data.put("metadata", metadata);
            var updated = new Unstructured(data);
            recordRef.set(updated);
            return Mono.just(updated);
        });
    }

    private static MigrationJob job() {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        job.ensureSpec();
        var status = job.ensureStatus();
        status.setRewriteMapping(List.of(
            new RewriteMappingEntry(OLD, NEW, "old-1")));
        return job;
    }

    private static RewriteItem rewriteItem(RewriteItemState state,
        RewriteItem.RewriteField... fields) {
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
        status.setReplacedCount(fields.length);
        status.setFields(new ArrayList<>(List.of(fields)));
        return item;
    }

    private static RewriteItem.RewriteField field(String path, String before, String after) {
        var field = new RewriteItem.RewriteField();
        field.setPath(path);
        field.setReplacements(1);
        field.setAttachmentNames(List.of("old-1"));
        field.setBeforeHash(Digests.sha256Hex(before));
        field.setAfterHash(Digests.sha256Hex(after));
        return field;
    }

    private static RewriteItem.RewriteField coverField() {
        return field("/spec/cover", OLD, NEW);
    }

    private static Unstructured record(long version, Map<String, Object> spec) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "post-1");
        metadata.put("version", version);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "content.halo.run/v1alpha1");
        data.put("kind", "Post");
        data.put("metadata", metadata);
        data.put("spec", spec);
        return new Unstructured(data);
    }

    private static Map<String, Object> specOf(Unstructured record) {
        @SuppressWarnings("unchecked")
        var spec = (Map<String, Object>) record.getData().get("spec");
        return spec;
    }

    private static Map<String, Object> mutableSpec(Object... pairs) {
        var spec = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            spec.put((String) pairs[i], pairs[i + 1]);
        }
        return spec;
    }

    @Test
    void rewrittenItemRestoresOnlyAffectedFieldAndPreservesOtherContent() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        recordRef.set(record(7L, mutableSpec(
            "cover", NEW,
            "title", "Edited title",
            "other", NEW)));

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(result.getStatus().getConflict()).isNull();
        assertThat(result.getStatus().getRecordVersion()).isEqualTo(8L);
        var spec = specOf(recordRef.get());
        assertThat(spec.get("cover")).isEqualTo(OLD);
        assertThat(spec.get("title")).isEqualTo("Edited title");
        // A field not listed in fields[] is never touched.
        assertThat(spec.get("other")).isEqualTo(NEW);
        assertThat(recordUpdateCalls.get()).isEqualTo(1);
    }

    @Test
    void rewrittenItemAlreadyAtBeforeHashMarksRolledBackWithoutUpdate() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        recordRef.set(record(7L, mutableSpec("cover", OLD)));

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void externallyModifiedFieldMarksConflictWithDigestDetails() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        var modified = NEW + " edited by user";
        recordRef.set(record(9L, mutableSpec("cover", modified)));

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        assertThat(recordUpdateCalls.get()).isZero();
        var conflicts = result.getStatus().getConflict().getFields();
        assertThat(conflicts).hasSize(1);
        assertThat(conflicts.get(0).getPath()).isEqualTo("/spec/cover");
        assertThat(conflicts.get(0).getReason()).isEqualTo(RewriteConflictReason.MODIFIED);
        assertThat(conflicts.get(0).getCurrentHash())
            .isEqualTo(Digests.sha256Hex(modified));
        assertThat(conflicts.get(0).getExpectedHash()).isEqualTo(Digests.sha256Hex(NEW));
        assertThat(result.getStatus().getFields()).hasSize(1);
    }

    @Test
    void missingAndNonStringFieldsProduceReasons() {
        var second = field("/spec/rawPatch", "before", "after");
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField(), second));
        recordRef.set(record(3L, mutableSpec("rawPatch", 123)));

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        var conflicts = result.getStatus().getConflict().getFields();
        assertThat(conflicts).extracting(RewriteItem.RewriteConflictField::getReason)
            .containsExactly(RewriteConflictReason.MISSING,
                RewriteConflictReason.NOT_STRING);
        assertThat(conflicts).allMatch(field -> field.getCurrentHash() == null);
        assertThat(conflicts).allMatch(field -> field.getExpectedHash() != null);
    }

    @Test
    void deletedOrDeletingRecordMarksRollbackSkippedDeleted() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        recordRef.set(null);
        var missing = processor.rollbackRewritten(job, itemRef.get()).block();
        assertThat(missing.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_DELETED);

        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        var deleting = record(3L, mutableSpec("cover", NEW));
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) deleting.getData().get("metadata");
        metadata.put("deletionTimestamp", "2026-12-27T00:00:00Z");
        recordRef.set(deleting);
        var result = processor.rollbackRewritten(job, itemRef.get()).block();
        assertThat(result.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void writingItemWithAllAfterHashRestoresAndRollsBack() {
        itemRef.set(rewriteItem(RewriteItemState.WRITING, coverField()));
        recordRef.set(record(4L, mutableSpec("cover", NEW)));

        var result = processor.rollbackWriting(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(specOf(recordRef.get()).get("cover")).isEqualTo(OLD);
    }

    @Test
    void writingItemWithAllBeforeHashMarksSkippedUnwrittenWithoutUpdate() {
        itemRef.set(rewriteItem(RewriteItemState.WRITING, coverField()));
        recordRef.set(record(4L, mutableSpec("cover", OLD)));

        var result = processor.rollbackWriting(job, itemRef.get()).block();

        assertThat(result.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void writingItemWithMixedDigestsMarksConflict() {
        itemRef.set(rewriteItem(RewriteItemState.WRITING, coverField()));
        recordRef.set(record(4L, mutableSpec("cover", NEW + " changed")));

        var result = processor.rollbackWriting(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void pendingAndFailedItemsMarkSkippedUnwrittenWithoutTouchingRecord() {
        for (var state : List.of(RewriteItemState.PENDING, RewriteItemState.FAILED)) {
            itemRef.set(rewriteItem(state, coverField()));
            recordRef.set(record(4L, mutableSpec("cover", NEW)));
            var result = processor.markSkippedUnwritten(itemRef.get()).block();
            assertThat(result.getStatus().getState())
                .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN);
            assertThat(result.getStatus().getError()).isNull();
            assertThat(specOf(recordRef.get()).get("cover")).isEqualTo(NEW);
        }
        // A REWRITTEN item is not affected by markSkippedUnwritten.
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        var untouched = processor.markSkippedUnwritten(itemRef.get()).block();
        assertThat(untouched.getStatus().getState()).isEqualTo(RewriteItemState.REWRITTEN);
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void overwriteRestoresModifiedFieldPreservingOtherEditsAndSkipsUnrestorableFields() {
        var excerpt = field("/spec/excerpt", OLD, "before-excerpt");
        // Restore beforeHash for excerpt to represent an already-restored field.
        excerpt.setBeforeHash(Digests.sha256Hex(OLD));
        excerpt.setAfterHash(Digests.sha256Hex(NEW));
        var missing = field("/spec/missing", OLD, NEW);
        var nonString = field("/spec/count", OLD, NEW);
        var item = rewriteItem(RewriteItemState.ROLLBACK_CONFLICT,
            coverField(), excerpt, missing, nonString);
        itemRef.set(item);
        var record = record(11L, mutableSpec(
            "cover", NEW + " extra edit",
            "excerpt", OLD,
            "count", 42));
        recordRef.set(record);

        var result = processor.applyConflictAction(job, item, ConflictAction.OVERWRITE).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(result.getStatus().getConflict()).isNull();
        var spec = specOf(recordRef.get());
        assertThat(spec.get("cover")).isEqualTo(OLD + " extra edit");
        assertThat(spec.get("excerpt")).isEqualTo(OLD);
        assertThat(spec).doesNotContainKey("missing");
        assertThat(spec.get("count")).isEqualTo(42);
        assertThat(recordUpdateCalls.get()).isEqualTo(1);
    }

    @Test
    void skipMarksRollbackSkippedUserWithoutChangingRecord() {
        var item = rewriteItem(RewriteItemState.ROLLBACK_CONFLICT, coverField());
        itemRef.set(item);
        recordRef.set(record(3L, mutableSpec("cover", NEW + " edit")));

        var result = processor.applyConflictAction(job, item, ConflictAction.SKIP).block();

        assertThat(result.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_USER);
        assertThat(result.getStatus().getConflict()).isNull();
        assertThat(specOf(recordRef.get()).get("cover")).isEqualTo(NEW + " edit");
        assertThat(recordUpdateCalls.get()).isZero();
    }

    @Test
    void overwriteOnDeletedRecordMarksSkippedDeleted() {
        var item = rewriteItem(RewriteItemState.ROLLBACK_CONFLICT, coverField());
        itemRef.set(item);
        recordRef.set(null);

        var result = processor.applyConflictAction(job, item, ConflictAction.OVERWRITE).block();

        assertThat(result.getStatus().getState())
            .isEqualTo(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
    }

    @Test
    void optimisticConflictReloadsRecordAndRetriesRestore() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        recordRef.set(record(7L, mutableSpec("cover", NEW)));
        updateFailures.add(new OptimisticLockingFailureException());

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        assertThat(recordUpdateCalls.get()).isEqualTo(2);
        assertThat(specOf(recordRef.get()).get("cover")).isEqualTo(OLD);
    }

    @Test
    void optimisticConflictAfterExternalEditMarksConflict() {
        itemRef.set(rewriteItem(RewriteItemState.REWRITTEN, coverField()));
        recordRef.set(record(7L, mutableSpec("cover", NEW)));
        when(client.update(any(Unstructured.class))).thenAnswer(invocation -> {
            recordUpdateCalls.incrementAndGet();
            recordRef.set(record(8L, mutableSpec("cover", NEW + " concurrent edit")));
            return Mono.error(new OptimisticLockingFailureException());
        });

        var result = processor.rollbackRewritten(job, itemRef.get()).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        assertThat(recordUpdateCalls.get()).isEqualTo(1);
    }

    @Test
    void inverseMappingMapsNewUrlBackToOldUrlWithFirstWins() {
        var replacer = processor.inverseReplacer(List.of(
            new RewriteMappingEntry(OLD, NEW, "old-1"),
            new RewriteMappingEntry("https://old.example.com/thumb.jpg", NEW, "old-1")));
        var result = replacer.replace("cover " + NEW + "!").text();
        assertThat(result).isEqualTo("cover " + OLD + "!");
    }

    @Test
    void inverseMappingRevertsAttachmentNameRenames() {
        var replacer = processor.inverseReplacer(List.of(
            new RewriteMappingEntry(OLD, NEW, "old-1", "new-1")));
        assertThat(replacer.attachmentRenames()).containsExactlyEntriesOf(
            Map.of("new-1", "old-1"));
    }

    @Test
    void rollbackRestoresUserAvatarAttachmentNameAnnotations() {
        when(client.fetch(any(GroupVersionKind.class), eq("admin")))
            .thenAnswer(invocation -> Mono.justOrEmpty(recordRef.get()));
        var avatarField = field("/spec/avatar", OLD, NEW);
        var annotationField = field(
            "/metadata/annotations/halo.run~1avatar-attachment-name", "old-1", "new-1");
        var item = rewriteItem(RewriteItemState.REWRITTEN, avatarField, annotationField);
        var spec = item.getSpec();
        spec.setGroup("");
        spec.setKind("User");
        spec.setName("admin");
        itemRef.set(item);
        job.getStatus().setRewriteMapping(List.of(
            new RewriteMappingEntry(OLD, NEW, "old-1", "new-1")));
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "admin");
        metadata.put("version", 2L);
        metadata.put("annotations",
            new LinkedHashMap<>(Map.of("halo.run/avatar-attachment-name", "new-1")));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", "v1alpha1");
        data.put("kind", "User");
        data.put("metadata", metadata);
        data.put("spec", new LinkedHashMap<>(Map.of("avatar", NEW)));
        recordRef.set(new Unstructured(data));

        var result = processor.rollbackRewritten(job, item).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        var restoredMetadata = (Map<?, ?>) recordRef.get().getData().get("metadata");
        var restoredAnnotations = (Map<?, ?>) restoredMetadata.get("annotations");
        assertThat(restoredAnnotations.get("halo.run/avatar-attachment-name"))
            .isEqualTo("old-1");
        assertThat(((Map<?, ?>) recordRef.get().getData().get("spec")).get("avatar"))
            .isEqualTo(OLD);
    }

    @Test
    void nestedJsonFieldIsRestoredAsValidJson() {
        var field = field("/metadata/annotations/example~1payload",
            "{\"cover\":\"" + OLD + "\"}", "{\"cover\":\"" + NEW + "\"}");
        var item = rewriteItem(RewriteItemState.REWRITTEN, field);
        itemRef.set(item);
        var record = record(2L, mutableSpec("cover", NEW));
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) record.getData().get("metadata");
        var annotations = new LinkedHashMap<String, Object>();
        annotations.put("example/payload", "{\"cover\":\"" + NEW + "\"}");
        metadata.put("annotations", annotations);
        recordRef.set(record);

        var result = processor.rollbackRewritten(job, item).block();

        assertThat(result.getStatus().getState()).isEqualTo(RewriteItemState.ROLLED_BACK);
        @SuppressWarnings("unchecked")
        var restored = (Map<String, Object>) ((Map<String, Object>) recordRef.get()
            .getData().get("metadata")).get("annotations");
        assertThat(restored.get("example/payload")).isEqualTo("{\"cover\":\"" + OLD + "\"}");
    }
}
