package cn.litx.storagemigrator.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FileInputStream;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnalysisStoreTest {

    @TempDir
    Path directory;

    @Test
    void stateWriteWaitsForABrieflyOpenTargetInsteadOfFailing() throws Exception {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var meta = new AnalysisModels.TaskMeta();
        meta.setId("analysis-write-race");
        meta.setStatus(AnalysisModels.TaskStatus.PENDING);
        store.createTask(meta);
        var file = directory.resolve("tasks").resolve(meta.getId()).resolve("task.json");

        var closed = new CountDownLatch(1);
        var reader = new FileInputStream(file.toFile());
        var closer = new Thread(() -> {
            try {
                Thread.sleep(50);
                reader.close();
            } catch (Exception ignored) {
                // The assertion below reports whether the write succeeded.
            } finally {
                closed.countDown();
            }
        });
        closer.start();
        try {
            store.updateTask(meta.getId(), current -> {
                current.setStatus(AnalysisModels.TaskStatus.RUNNING);
                return current;
            });
        } finally {
            closed.await();
            closer.join();
        }

        assertEquals(AnalysisModels.TaskStatus.RUNNING,
            store.task(meta.getId()).getStatus());
    }

    @Test
    void dirtyIndexIsRebuiltFromCommittedPartsBeforeNextAppend() throws Exception {
        var store = new AnalysisStore(new ObjectMapper(), directory);
        var meta = new AnalysisModels.SelectionMeta();
        meta.setId("selection-recover");
        meta.setCreatedAt("now");
        store.createSelection(meta);
        store.appendNames(meta.getId(), java.util.List.of("att-1"));

        var selectionDir = directory.resolve("selections").resolve(meta.getId());
        // Simulate a crash that left an uncommitted name in the seen index and
        // marked the index dirty.
        var seenFile = selectionDir.resolve("seen")
            .resolve(String.format("b-%03d.jsonl", Math.floorMod("ghost".hashCode(), 256)));
        java.nio.file.Files.writeString(seenFile, "\"ghost\"\n",
            java.nio.charset.StandardCharsets.UTF_8);
        var metaFile = selectionDir.resolve("selection.json").toFile();
        var mapper = new ObjectMapper();
        var node = (com.fasterxml.jackson.databind.node.ObjectNode)
            mapper.readTree(metaFile);
        node.put("indexDirty", true);
        mapper.writeValue(metaFile, node);

        store.appendNames(meta.getId(), java.util.List.of("att-1", "ghost"));

        var recovered = store.selection(meta.getId());
        assertEquals(2, recovered.getTotal());
        assertEquals(2, recovered.getPartCount());
        assertEquals(java.util.List.of("att-1", "ghost"),
            store.allSelectionNames(meta.getId()));
    }
}
