package cn.litx.storagemigrator.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.litx.storagemigrator.model.PrecheckResult;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.PrecheckItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

class AnalysisServiceTest {

    @TempDir
    Path directory;

    @Test
    void unknownIdsMapToNotFoundAndMalformedIdsToInvalidRequest() {
        var service = new AnalysisService(new AnalysisStore(new ObjectMapper(), directory));

        var missingSelection = assertThrows(MigrationException.class,
            () -> service.selection("selection-missing"));
        assertEquals(HttpStatus.NOT_FOUND, missingSelection.status());

        var malformedSelection = assertThrows(MigrationException.class,
            () -> service.selection("bad.id"));
        assertEquals(HttpStatus.BAD_REQUEST, malformedSelection.status());

        var missingTask = assertThrows(MigrationException.class,
            () -> service.task("analysis-missing"));
        assertEquals(HttpStatus.NOT_FOUND, missingTask.status());

        var malformedTask = assertThrows(MigrationException.class,
            () -> service.task("bad.id"));
        assertEquals(HttpStatus.BAD_REQUEST, malformedTask.status());
    }

    @Test
    void finalizedSelectionAppendIsReportedAsStateErrorNotMissing() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var service = new AnalysisService(store);
        var meta = new AnalysisModels.SelectionMeta();
        meta.setId("selection-service");
        meta.setCreatedAt("now");
        store.createSelection(meta);
        store.appendNames(meta.getId(), List.of("att-1"));
        store.finalizeSelection(meta.getId(), false);

        var request = new AnalysisDtos.SelectionNamesRequest();
        request.setNames(List.of("att-2"));
        var finalized = assertThrows(MigrationException.class,
            () -> service.appendNames(meta.getId(), request));
        assertEquals(HttpStatus.BAD_REQUEST, finalized.status());
        assertEquals("already_finalized", finalized.details().get("reason"));

        var missing = assertThrows(MigrationException.class,
            () -> service.appendNames("selection-missing", request));
        assertEquals(HttpStatus.NOT_FOUND, missing.status());
    }

    @Test
    void resultPageNumbersAreOneBasedAndClampedToLastPage() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var service = new AnalysisService(store);

        var precheckMeta = new AnalysisModels.TaskMeta();
        precheckMeta.setId("analysis-precheck-pages");
        precheckMeta.setType(AnalysisModels.TaskType.PRECHECK);
        precheckMeta.setStatus(AnalysisModels.TaskStatus.COMPLETED);
        precheckMeta.setTotal(2);
        precheckMeta.setResultPageCount(2);
        store.createTask(precheckMeta);
        for (int page = 0; page < 2; page++) {
            var batch = new AnalysisDtos.PrecheckBatchPage();
            batch.getItems().add(new PrecheckItem("att-" + page, "att-" + page,
                PrecheckResult.COMPATIBLE, List.of()));
            store.writeResultPage(precheckMeta.getId(), page, batch);
        }
        var finalSummary = new AnalysisDtos.PrecheckFinal();
        finalSummary.setCompatible(2);
        store.writeFinal(precheckMeta.getId(), "precheck", finalSummary);

        assertEquals(1, service.precheckPage(precheckMeta.getId(), 1, 20).getPage());
        assertEquals(2, service.precheckPage(precheckMeta.getId(), 2, 20).getPage());
        var clampedPrecheck = service.precheckPage(precheckMeta.getId(), 99, 20);
        assertEquals(2, clampedPrecheck.getPage());
        assertEquals(1, clampedPrecheck.getItems().size());
        assertEquals("att-1", clampedPrecheck.getItems().get(0).getAttachmentName());

        var previewMeta = new AnalysisModels.TaskMeta();
        previewMeta.setId("analysis-preview-pages");
        previewMeta.setType(AnalysisModels.TaskType.PREVIEW);
        previewMeta.setStatus(AnalysisModels.TaskStatus.COMPLETED);
        previewMeta.setTotal(1);
        previewMeta.setProcessed(1);
        previewMeta.setRecordCount(1);
        previewMeta.setRecordPageCount(1);
        store.createTask(previewMeta);
        var stored = new AnalysisModels.StoredRecord();
        stored.setGroup("content.halo.run");
        stored.setVersion("v1alpha1");
        stored.setKind("Post");
        stored.setName("post-1");
        var key = AnalysisStore.recordKey(stored);
        store.writeRecord(previewMeta.getId(), key, stored);
        store.writeRecordPage(previewMeta.getId(), 0, List.of(key));

        assertEquals(1, service.previewPage(previewMeta.getId(), 1, 50).getPage());
        var clampedPreview = service.previewPage(previewMeta.getId(), 99, 50);
        assertEquals(1, clampedPreview.getPage());
        assertEquals(1, clampedPreview.getRecords().size());
        assertEquals("post-1", clampedPreview.getRecords().get(0).getName());
    }

    @Test
    void emptyImpactPageReturnsOneBasedPageNumber() {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var service = new AnalysisService(store);
        var meta = new AnalysisModels.TaskMeta();
        meta.setId("analysis-impact-empty");
        meta.setType(AnalysisModels.TaskType.PREVIEW);
        meta.setStatus(AnalysisModels.TaskStatus.COMPLETED);
        meta.setImpactPageCount(0);
        store.createTask(meta);

        var page = service.impactPage(meta.getId(), 1, 50);

        assertEquals(1, page.getPage());
        assertEquals(0, page.getPageCount());
    }
}
