package cn.litx.storagemigrator.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.litx.storagemigrator.web.MigrationException;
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
}
