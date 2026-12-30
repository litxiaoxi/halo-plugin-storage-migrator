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
}
