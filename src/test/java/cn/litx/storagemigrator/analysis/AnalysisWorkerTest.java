package cn.litx.storagemigrator.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.job.BackgroundTaskRegistry;
import cn.litx.storagemigrator.model.PrecheckResult;
import cn.litx.storagemigrator.web.PrecheckService;
import cn.litx.storagemigrator.web.PreviewService;
import cn.litx.storagemigrator.web.dto.PrecheckItem;
import cn.litx.storagemigrator.web.dto.PrecheckRequest;
import cn.litx.storagemigrator.web.dto.PrecheckResponse;
import cn.litx.storagemigrator.web.dto.PreviewField;
import cn.litx.storagemigrator.web.dto.PreviewRecord;
import cn.litx.storagemigrator.web.dto.PreviewResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

class AnalysisWorkerTest {

    @TempDir
    Path directory;

    @Test
    void precheckSplitsLargeSelectionIntoBoundedBatchesAndKeepsAllResults() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var selection = selection(store, 45);
        var meta = task(store, selection, AnalysisModels.TaskType.PRECHECK);
        var precheck = mock(PrecheckService.class);
        when(precheck.precheck(any())).thenAnswer(invocation -> {
            PrecheckRequest request = invocation.getArgument(0);
            var items = request.getAttachmentNames().stream()
                .map(name -> new PrecheckItem(name, name, PrecheckResult.COMPATIBLE,
                    List.of()))
                .toList();
            var response = new PrecheckResponse();
            response.setItems(items);
            response.setSourceWarnings(List.of());
            return Mono.just(response);
        });
        var worker = new AnalysisWorker(store, precheck, mock(PreviewService.class),
            new BackgroundTaskRegistry());

        drain(worker, meta.getId());

        ArgumentCaptor<PrecheckRequest> requests = ArgumentCaptor.forClass(
            PrecheckRequest.class);
        verify(precheck, times(3)).precheck(requests.capture());
        var sizes = requests.getAllValues().stream()
            .map(request -> request.getAttachmentNames().size()).toList();
        assertEquals(List.of(20, 20, 5), sizes);
        var done = store.task(meta.getId());
        assertEquals(AnalysisModels.TaskStatus.COMPLETED, done.getStatus());
        assertEquals(45, done.getProcessed());
        var finalSummary = store.readFinal(meta.getId(), "precheck",
            AnalysisDtos.PrecheckFinal.class);
        assertEquals(45, finalSummary.getCompatible());
        var compatible = store.selection(done.getCompatibleSelectionId());
        assertTrue(compatible.isFinalized());
        assertEquals(45, compatible.getTotal());
    }

    @Test
    void previewScansTheWholeSelectionOnceAndMergesEachRecord() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var selection = selection(store, 45);
        var meta = task(store, selection, AnalysisModels.TaskType.PREVIEW);
        var preview = mock(PreviewService.class);
        var receivedNames = new java.util.concurrent.atomic.AtomicReference<List<String>>();
        when(preview.previewSelection(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
            .thenAnswer(invocation -> {
                org.reactivestreams.Publisher<String> names = invocation.getArgument(2);
                List<String> list = reactor.core.publisher.Flux.from(names)
                    .collectList().block();
                receivedNames.set(list);
                var field = new PreviewField("spec.content",
                    new ArrayList<>(list), list.size());
                var record = new PreviewRecord("content.halo.run", "v1alpha1", "Post",
                    "post-1", "Post", null, List.of(field));
                var response = new PreviewResponse();
                response.setRecords(List.of(record));
                response.setAttachments(list.stream()
                    .map(name -> new cn.litx.storagemigrator.web.dto.AttachmentImpact(
                        name, name + ".png", 1, List.of(), false))
                    .toList());
                response.setSameLineageLiveAttachments(List.of());
                response.setScanErrors(List.of());
                return Mono.just(response);
            });
        var worker = new AnalysisWorker(store, mock(PrecheckService.class), preview,
            new BackgroundTaskRegistry());

        drain(worker, meta.getId());

        verify(preview, times(1)).previewSelection(any(), any(), any(),
            org.mockito.ArgumentMatchers.anyBoolean());
        assertEquals(45, receivedNames.get().size());
        var done = store.task(meta.getId());
        assertEquals(1, done.getRecordCount());
        assertEquals(AnalysisModels.TaskStatus.COMPLETED, done.getStatus());
        var page = store.readRecordPage(meta.getId(), 0);
        assertEquals(1, page.size());
        var record = store.record(meta.getId(), page.get(0));
        assertEquals(1, record.getFields().size());
        assertEquals(1, record.getFields().get(0).getReplacementsByBatch().size());
        assertEquals(45, record.getFields().get(0).getAttachmentNames().size());
        var summary = store.readFinal(meta.getId(), "preview",
            AnalysisDtos.PreviewFinal.class);
        assertEquals(1, summary.getSummary().getAffectedRecordCount());
        assertEquals(45, summary.getSummary().getEstimatedReplacements());
        var impacts = store.readNamedPage(meta.getId(), "impacts", 0,
            AnalysisDtos.ImpactPage.class);
        assertEquals("att-0.png", impacts.getItems().get(0).getDisplayName());
    }

    @Test
    void previewOrdersRecordsByModelAndNameAndDedupesScanErrors() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var selection = selectionWithParts(store, "att-1");
        var meta = task(store, selection, AnalysisModels.TaskType.PREVIEW);
        var preview = mock(PreviewService.class);
        when(preview.previewSelection(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
            .thenAnswer(invocation -> {
                var field = new PreviewField("spec.content", List.of("att-1"), 1);
                var records = List.of(
                    new PreviewRecord("content.halo.run", "v1alpha1", "SinglePage", "page-b",
                        null, null, List.of(field)),
                    new PreviewRecord("content.halo.run", "v1alpha1", "Post", "post-z",
                        null, null, List.of(field)),
                    new PreviewRecord("content.halo.run", "v1alpha1", "Post", "post-a",
                        null, null, List.of(field)),
                    new PreviewRecord("content.halo.run", "v1alpha1", "SinglePage", "page-a",
                        null, null, List.of(field)));
                var error = new cn.litx.storagemigrator.web.dto.ScanErrorView(
                    "content.halo.run", "v1alpha1", "Post", "broken", "read_failed");
                var duplicate = new cn.litx.storagemigrator.web.dto.ScanErrorView(
                    "content.halo.run", "v1alpha1", "Post", "broken", "read_failed: again");
                var response = new PreviewResponse();
                response.setRecords(records);
                response.setAttachments(List.of(new cn.litx.storagemigrator.web.dto.AttachmentImpact(
                    "att-1", "cover.png", 4, List.of(), false)));
                response.setSameLineageLiveAttachments(List.of());
                response.setScanErrors(List.of(error, duplicate));
                return Mono.just(response);
            });
        var worker = new AnalysisWorker(store, mock(PrecheckService.class), preview,
            new BackgroundTaskRegistry());

        drain(worker, meta.getId());

        var page = store.readRecordPage(meta.getId(), 0);
        var names = page.stream().map(key -> store.record(meta.getId(), key).getName())
            .toList();
        assertEquals(List.of("post-a", "post-z", "page-a", "page-b"), names);
        var done = store.task(meta.getId());
        assertEquals(1, done.getErrorCount());
        assertEquals(1, done.getErrorPageCount());
        var errors = store.readNamedPage(meta.getId(), "errors", 0,
            AnalysisDtos.ErrorPage.class);
        assertEquals(1, errors.getItems().size());
        assertEquals("broken", errors.getItems().get(0).getName());
    }

    @Test
    void failedBatchKeepsCursorSoRetryDoesNotRepeatCompletedBatches() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var selection = selection(store, 25);
        var meta = task(store, selection, AnalysisModels.TaskType.PRECHECK);
        var precheck = mock(PrecheckService.class);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(precheck.precheck(any())).thenAnswer(invocation -> {
            if (attempts.getAndIncrement() == 1) {
                return Mono.error(new IllegalStateException("probe batch failed"));
            }
            PrecheckRequest request = invocation.getArgument(0);
            var response = new PrecheckResponse();
            response.setItems(request.getAttachmentNames().stream()
                .map(name -> new PrecheckItem(name, name, PrecheckResult.COMPATIBLE,
                    List.of())).toList());
            response.setSourceWarnings(List.of());
            return Mono.just(response);
        });
        var worker = new AnalysisWorker(store, precheck, mock(PreviewService.class),
            new BackgroundTaskRegistry());

        for (int i = 0; i < 3; i++) {
            worker.step().block(java.time.Duration.ofSeconds(5));
        }
        var failed = store.task(meta.getId());
        assertEquals(AnalysisModels.TaskStatus.FAILED, failed.getStatus());
        assertEquals(20, failed.getProcessed());

        store.updateTask(meta.getId(), current -> {
            current.setStatus(AnalysisModels.TaskStatus.PENDING);
            current.setError(null);
            return current;
        });
        drain(worker, meta.getId());

        var done = store.task(meta.getId());
        assertEquals(AnalysisModels.TaskStatus.COMPLETED, done.getStatus());
        assertEquals(25, done.getProcessed());
        verify(precheck, times(3)).precheck(any());
    }

    private static AnalysisModels.SelectionMeta selection(AnalysisStore store, int count) {
        var names = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            names.add("att-" + i);
        }
        return selectionWithParts(store, names.toArray(String[]::new));
    }

    private static AnalysisModels.SelectionMeta selectionWithParts(AnalysisStore store,
        String... names) {
        return selectionWithParts(store, List.of(names));
    }

    private static AnalysisModels.SelectionMeta selectionWithParts(AnalysisStore store,
        List<String>... parts) {
        var meta = new AnalysisModels.SelectionMeta();
        meta.setId("selection-test-" + System.nanoTime());
        meta.setSourcePolicyName("local");
        meta.setTargetPolicyName("cdn");
        meta.setCreatedAt("now");
        store.createSelection(meta);
        for (var part : parts) {
            meta = store.appendNames(meta.getId(), part);
        }
        return store.finalizeSelection(meta.getId(), true);
    }

    private static AnalysisModels.TaskMeta task(AnalysisStore store,
        AnalysisModels.SelectionMeta selection, AnalysisModels.TaskType type) {
        var meta = new AnalysisModels.TaskMeta();
        meta.setId("analysis-test-" + System.nanoTime());
        meta.setType(type);
        meta.setStatus(AnalysisModels.TaskStatus.PENDING);
        meta.setSelectionId(selection.getId());
        meta.setSourcePolicyName(selection.getSourcePolicyName());
        meta.setTargetPolicyName(selection.getTargetPolicyName());
        meta.setTotal(selection.getTotal());
        meta.setCreatedAt("now");
        if (type == AnalysisModels.TaskType.PRECHECK) {
            var compatible = new AnalysisModels.SelectionMeta();
            compatible.setId("selection-compatible-" + System.nanoTime());
            compatible.setSourcePolicyName("local");
            compatible.setTargetPolicyName("cdn");
            compatible.setCreatedAt("now");
            store.createSelection(compatible);
            meta.setCompatibleSelectionId(compatible.getId());
        }
        return store.createTask(meta);
    }

    private static void drain(AnalysisWorker worker, String taskId) {
        for (int i = 0; i < 100; i++) {
            worker.step().block(java.time.Duration.ofSeconds(5));
            var status = workerTask(worker, taskId);
            if (status == AnalysisModels.TaskStatus.COMPLETED) {
                return;
            }
            if (status == AnalysisModels.TaskStatus.FAILED) {
                throw new AssertionError("analysis failed");
            }
        }
        throw new AssertionError("analysis did not complete");
    }

    private static AnalysisModels.TaskStatus workerTask(AnalysisWorker worker, String id) {
        // Tests verify through the store stored in the worker's constructor; a
        // task that disappears would already fail the polling loop above.
        try {
            var field = AnalysisWorker.class.getDeclaredField("store");
            field.setAccessible(true);
            return ((AnalysisStore) field.get(worker)).task(id).getStatus();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
