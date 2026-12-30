package cn.litx.storagemigrator.analysis;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * File-backed storage for the batched precheck/preview workflow.
 *
 * <p>Only small metadata records are rewritten atomically. Attachment names,
 * result pages and merged preview records are append-only or written once, so
 * memory use does not depend on how many attachments a selection contains.
 */
@Slf4j
@Component
public class AnalysisStore {

    private static final String TASK_FILE = "task.json";
    private static final String SELECTION_FILE = "selection.json";
    private static final int LOCK_STRIPES = 64;

    /** How long completed analyses and unreferenced selections are kept. */
    public static final Duration RETENTION = Duration.ofHours(24);

    private final ObjectMapper mapper;
    private final Path root;
    private final Object[] locks = new Object[LOCK_STRIPES];

    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisStore(@Value("${halo.work-dir:./data}") String workDir) {
        this(cn.litx.storagemigrator.support.HaloJson.mapper(),
            Path.of(workDir, "storage-migrator", "analyses"));
    }

    AnalysisStore(ObjectMapper mapper, Path root) {
        this.mapper = mapper;
        this.root = root;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    // ------------------------------------------------------------- selections

    public AnalysisModels.SelectionMeta createSelection(
        AnalysisModels.SelectionMeta meta) {
        synchronized (lock("selection:" + meta.getId())) {
            writeJson(selectionFile(meta.getId()), meta);
            return meta;
        }
    }

    public AnalysisModels.SelectionMeta selection(String id) {
        try {
            return readJson(selectionFile(id), AnalysisModels.SelectionMeta.class);
        } catch (IllegalStateException error) {
            throw notFoundOrSame("Selection", id, error);
        }
    }

    /**
     * Appends one bounded request's names. Duplicates already in the snapshot
     * are ignored, so a retried page cannot change the selection.
     *
     * <p>Committed part files are the source of truth; the seen buckets are an
     * index. The dirty marker is persisted before touching buckets and cleared
     * only after the new part is committed in {@code selection.json}, so a
     * failure between those writes rebuilds the index from committed parts on
     * the next append instead of silently dropping names.
     */
    public AnalysisModels.SelectionMeta appendNames(String id, List<String> names) {
        synchronized (lock("selection:" + id)) {
            var meta = selection(id);
            if (meta.isFinalized()) {
                throw new SelectionFinalizedException("Selection is finalized");
            }
            if (meta.isIndexDirty()) {
                rebuildSeenIndex(id, meta);
                meta.setIndexDirty(false);
                writeJson(selectionFile(id), meta);
            }
            var buckets = new java.util.HashMap<Integer, Set<String>>();
            var fresh = new ArrayList<String>();
            var freshByBucket = new java.util.LinkedHashMap<Integer, List<String>>();
            for (var name : names) {
                if (name == null) {
                    continue;
                }
                int bucket = bucketOf(name);
                var known = buckets.computeIfAbsent(bucket,
                    ignored -> loadSeenBucket(id, bucket));
                if (known.add(name)) {
                    fresh.add(name);
                    freshByBucket.computeIfAbsent(bucket, ignored -> new ArrayList<>())
                        .add(name);
                }
            }
            if (!fresh.isEmpty()) {
                var part = meta.getPartCount() + 1;
                writeNames(partFile(id, part), fresh);
                meta.setIndexDirty(true);
                writeJson(selectionFile(id), meta);
                for (var entry : freshByBucket.entrySet()) {
                    appendSeenBucket(id, entry.getKey(), entry.getValue());
                }
                meta.setPartCount(part);
                meta.setTotal(meta.getTotal() + fresh.size());
                meta.setIndexDirty(false);
                writeJson(selectionFile(id), meta);
            }
            return meta;
        }
    }

    public AnalysisModels.SelectionMeta finalizeSelection(String id, boolean allowEmpty) {
        synchronized (lock("selection:" + id)) {
            var meta = selection(id);
            if (!allowEmpty && meta.getTotal() == 0) {
                throw new SelectionEmptyException("Selection is empty");
            }
            meta.setFinalized(true);
            writeJson(selectionFile(id), meta);
            return meta;
        }
    }

    public List<String> selectionBatch(String id, int part, int offset, int limit) {
        var file = partFile(id, part);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        var result = new ArrayList<String>(Math.min(Math.max(limit, 0), 256));
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int line = 0;
            String raw;
            while ((raw = reader.readLine()) != null && result.size() < limit) {
                if (line++ < offset) {
                    continue;
                }
                if (!raw.isBlank()) {
                    result.add(mapper.readValue(raw, String.class));
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Failed to read selection batch", error);
        }
        return result;
    }

    public int selectionPartSize(String id, int part) {
        var file = partFile(id, part);
        if (!Files.isRegularFile(file)) {
            return 0;
        }
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int count = 0;
            while (reader.readLine() != null) {
                count++;
            }
            return count;
        } catch (IOException error) {
            throw new IllegalStateException("Failed to count selection part", error);
        }
    }

    /**
     * Streams names part by part; the whole selection is never materialized.
     * Parts are bounded by the append request size.
     */
    public Flux<String> selectionNameStream(String id) {
        return Flux.defer(() -> {
            var meta = selection(id);
            return Flux.range(1, meta.getPartCount())
                .concatMap(part -> Flux.defer(() ->
                    Flux.fromIterable(selectionBatch(id, part, 0, Integer.MAX_VALUE))));
        });
    }

    /** Streams names part by part; the whole selection is never materialized. */
    public void forEachSelectionName(String id, Consumer<String> consumer) {
        var meta = selection(id);
        for (int part = 1; part <= meta.getPartCount(); part++) {
            for (var name : selectionBatch(id, part, 0, Integer.MAX_VALUE)) {
                consumer.accept(name);
            }
        }
    }

    private Path partFile(String id, int part) {
        return selectionDir(id).resolve("parts")
            .resolve(String.format("p-%06d.jsonl", part));
    }

    private Set<String> loadSeenBucket(String id, int bucket) {
        var file = seenBucket(id, bucket);
        var names = new HashSet<String>();
        if (!Files.isRegularFile(file)) {
            return names;
        }
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String raw;
            while ((raw = reader.readLine()) != null) {
                if (!raw.isBlank()) {
                    names.add(mapper.readValue(raw, String.class));
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Failed to read selection index", error);
        }
        return names;
    }

    private void appendSeenBucket(String id, int bucket, List<String> names) {
        var file = seenBucket(id, bucket);
        try {
            Files.createDirectories(file.getParent());
            var text = new StringBuilder();
            for (var name : names) {
                text.append(mapper.writeValueAsString(name)).append('\n');
            }
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) {
            throw new IllegalStateException("Failed to update selection index", error);
        }
    }

    private Path seenBucket(String id, int bucket) {
        return selectionDir(id).resolve("seen")
            .resolve(String.format("b-%03d.jsonl", bucket));
    }

    private static int bucketOf(String name) {
        return (name.hashCode() & 0x7fffffff) % 256;
    }

    private void writeNames(Path file, List<String> names) {
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            var text = new StringBuilder();
            for (var name : names) {
                text.append(mapper.writeValueAsString(name)).append('\n');
            }
            tmp = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
            Files.writeString(tmp, text.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            replaceWithRetry(tmp, file);
            tmp = null;
        } catch (IOException error) {
            throw new IllegalStateException("Failed to write selection part", error);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of an unfinished temporary file.
                }
            }
        }
    }

    /**
     * Rebuilds the seen index from the committed part files. Parts are
     * immutable once committed, so rebuilding is idempotent and safe to retry.
     */
    private void rebuildSeenIndex(String id, AnalysisModels.SelectionMeta meta) {
        var seenDir = selectionDir(id).resolve("seen");
        var tempDir = selectionDir(id).resolve("seen-rebuild-" + UUID.randomUUID());
        try {
            Files.createDirectories(tempDir);
            var buckets = new java.util.LinkedHashMap<Integer,
                java.util.LinkedHashSet<String>>();
            for (int part = 1; part <= meta.getPartCount(); part++) {
                for (var name : selectionBatch(id, part, 0, Integer.MAX_VALUE)) {
                    buckets.computeIfAbsent(bucketOf(name),
                        ignored -> new java.util.LinkedHashSet<>()).add(name);
                }
            }
            for (var entry : buckets.entrySet()) {
                var text = new StringBuilder();
                for (var name : entry.getValue()) {
                    text.append(mapper.writeValueAsString(name)).append('\n');
                }
                Files.writeString(tempDir.resolve(String.format("b-%03d.jsonl",
                        entry.getKey())), text.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
            deleteRecursively(seenDir);
            Files.move(tempDir, seenDir);
        } catch (IOException error) {
            throw new IllegalStateException("Failed to rebuild selection index", error);
        } finally {
            try {
                if (Files.exists(tempDir)) {
                    deleteRecursively(tempDir);
                }
            } catch (IOException ignored) {
                // Best-effort cleanup of an unfinished rebuild directory.
            }
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (var stream = Files.list(path)) {
                for (var child : stream.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    // ------------------------------------------------------------------ tasks

    public AnalysisModels.TaskMeta createTask(AnalysisModels.TaskMeta meta) {
        synchronized (lock("task:" + meta.getId())) {
            writeJson(taskFile(meta.getId()), meta);
            return meta;
        }
    }

    public AnalysisModels.TaskMeta task(String id) {
        try {
            return readJson(taskFile(id), AnalysisModels.TaskMeta.class);
        } catch (IllegalStateException error) {
            throw notFoundOrSame("Analysis", id, error);
        }
    }

    public AnalysisModels.TaskMeta updateTask(String id,
        UnaryOperator<AnalysisModels.TaskMeta> change) {
        return mutateTask(id, meta -> {
            change.apply(meta);
            return meta;
        });
    }

    /**
     * Runs a state transition and any result-file writes under the same lock.
     * The worker re-checks cancellation in this callback before committing.
     */
    public <T> T mutateTask(String id, java.util.function.Function<
        AnalysisModels.TaskMeta, T> change) {
        synchronized (lock("task:" + id)) {
            var meta = task(id);
            var result = change.apply(meta);
            meta.setUpdatedAt(Instant.now().toString());
            writeJson(taskFile(id), meta);
            return result;
        }
    }

    public List<AnalysisModels.TaskMeta> activeTasks() {
        if (!Files.isDirectory(tasksDir())) {
            return List.of();
        }
        var tasks = new ArrayList<AnalysisModels.TaskMeta>();
        try (var stream = Files.list(tasksDir())) {
            stream.filter(Files::isDirectory).forEach(dir -> {
                var file = dir.resolve(TASK_FILE);
                if (Files.isRegularFile(file)) {
                    var task = readJson(file, AnalysisModels.TaskMeta.class);
                    if (task.getStatus() == AnalysisModels.TaskStatus.PENDING
                        || task.getStatus() == AnalysisModels.TaskStatus.RUNNING
                        || task.getStatus() == AnalysisModels.TaskStatus.FINALIZING) {
                        tasks.add(task);
                    }
                }
            });
        } catch (IOException error) {
            throw new IllegalStateException("Failed to list analyses", error);
        }
        tasks.sort(java.util.Comparator.comparing(AnalysisModels.TaskMeta::getCreatedAt));
        return tasks;
    }

    // ------------------------------------------------------- task result pages

    public void writeResultPage(String taskId, int page, Object value) {
        writeJson(resultPage(taskId, page), value);
    }

    public <T> T readResultPage(String taskId, int page, Class<T> type) {
        return readJson(resultPage(taskId, page), type);
    }

    private Path resultPage(String taskId, int page) {
        return taskDir(taskId).resolve(String.format("result-%06d.json", page));
    }

    public void writeFinal(String taskId, String name, Object value) {
        writeJson(taskDir(taskId).resolve("final").resolve(name + ".json"), value);
    }

    public <T> T readFinal(String taskId, String name, Class<T> type) {
        return readJson(taskDir(taskId).resolve("final").resolve(name + ".json"), type);
    }

    public void writeNamedPage(String taskId, String prefix, int page, Object value) {
        writeJson(taskDir(taskId).resolve(prefix)
            .resolve(String.format("page-%06d.json", page)), value);
    }

    public <T> T readNamedPage(String taskId, String prefix, int page, Class<T> type) {
        return readJson(taskDir(taskId).resolve(prefix)
            .resolve(String.format("page-%06d.json", page)), type);
    }

    /**
     * Removes every result file of a task so a (re)started analysis does not
     * see stale records or pages from a previous failed or cancelled run.
     */
    public void resetResults(String taskId) {
        var dir = taskDir(taskId);
        try {
            deleteRecursively(dir.resolve("records"));
            deleteRecursively(dir.resolve("record-pages"));
            deleteRecursively(dir.resolve("errors"));
            deleteRecursively(dir.resolve("impacts"));
            deleteRecursively(dir.resolve("final"));
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    for (var path : stream.toList()) {
                        if (path.getFileName().toString().startsWith("result-")) {
                            deleteRecursively(path);
                        }
                    }
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Failed to reset analysis results", error);
        }
    }

    /**
     * Removes terminal analyses and unreferenced selections older than the
     * retention window so disk usage stays bounded over the plugin lifetime.
     *
     * @return number of removed task/selection directories
     */
    public int pruneExpired(Duration retention) {
        var cutoff = Instant.now().minus(retention == null ? RETENTION : retention);
        var referenced = new HashSet<String>();
        var expiredTasks = new ArrayList<String>();
        if (Files.isDirectory(tasksDir())) {
            try (var stream = Files.list(tasksDir())) {
                for (var dir : stream.filter(Files::isDirectory).toList()) {
                    var file = dir.resolve(TASK_FILE);
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    AnalysisModels.TaskMeta meta;
                    try {
                        meta = readJson(file, AnalysisModels.TaskMeta.class);
                    } catch (RuntimeException error) {
                        continue;
                    }
                    if (isTerminal(meta.getStatus())
                        && isOlderThan(meta.getUpdatedAt(), file, cutoff)) {
                        expiredTasks.add(dir.getFileName().toString());
                    } else {
                        rememberSelectionIds(referenced, meta);
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("Failed to list analyses for cleanup", error);
            }
        }
        int removed = 0;
        for (var taskId : expiredTasks) {
            synchronized (lock("task:" + taskId)) {
                var dir = taskDir(taskId);
                try {
                    var file = dir.resolve(TASK_FILE);
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    var meta = readJson(file, AnalysisModels.TaskMeta.class);
                    if (isTerminal(meta.getStatus())
                        && isOlderThan(meta.getUpdatedAt(), file, cutoff)) {
                        deleteRecursively(dir);
                        removed++;
                    } else {
                        rememberSelectionIds(referenced, meta);
                    }
                } catch (IOException error) {
                    log.warn("Failed to remove expired analysis {}: {}", taskId,
                        error.getClass().getSimpleName());
                } catch (RuntimeException error) {
                    log.warn("Failed to inspect analysis {} during cleanup: {}", taskId,
                        error.getClass().getSimpleName());
                }
            }
        }
        var selectionsDir = root.resolve("selections");
        if (Files.isDirectory(selectionsDir)) {
            try (var stream = Files.list(selectionsDir)) {
                for (var dir : stream.filter(Files::isDirectory).toList()) {
                    var selectionId = dir.getFileName().toString();
                    if (referenced.contains(selectionId)) {
                        continue;
                    }
                    var file = dir.resolve(SELECTION_FILE);
                    if (!Files.isRegularFile(file)) {
                        if (isOlderThan(null, dir, cutoff) && deleteQuietly(dir)) {
                            removed++;
                        }
                        continue;
                    }
                    if (!isOlderThan(null, file, cutoff)) {
                        continue;
                    }
                    synchronized (lock("selection:" + selectionId)) {
                        if (Files.isRegularFile(file)
                            && isOlderThan(null, file, cutoff)
                            && deleteQuietly(dir)) {
                            removed++;
                        }
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("Failed to list selections for cleanup", error);
            }
        }
        return removed;
    }

    private static boolean isTerminal(AnalysisModels.TaskStatus status) {
        return status == AnalysisModels.TaskStatus.COMPLETED
            || status == AnalysisModels.TaskStatus.CANCELLED
            || status == AnalysisModels.TaskStatus.FAILED;
    }

    private static void rememberSelectionIds(Set<String> referenced,
        AnalysisModels.TaskMeta meta) {
        if (meta.getSelectionId() != null) {
            referenced.add(meta.getSelectionId());
        }
        if (meta.getCompatibleSelectionId() != null) {
            referenced.add(meta.getCompatibleSelectionId());
        }
    }

    private static boolean isOlderThan(String timestamp, Path path, Instant cutoff) {
        Instant at = parseInstant(timestamp);
        if (at == null) {
            try {
                at = Files.getLastModifiedTime(path).toInstant();
            } catch (IOException error) {
                at = Instant.EPOCH;
            }
        }
        return at.isBefore(cutoff);
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException error) {
            return null;
        }
    }

    private boolean deleteQuietly(Path path) {
        try {
            deleteRecursively(path);
            return true;
        } catch (IOException error) {
            log.warn("Failed to remove expired analysis data {}: {}", path.getFileName(),
                error.getClass().getSimpleName());
            return false;
        }
    }

    // ----------------------------------------------- merged preview records

    public void writeRecordPage(String taskId, int page, List<String> keys) {
        writeJson(recordPage(taskId, page), new AnalysisModels.ResultFile<String>() {{
            setItems(new ArrayList<>(keys));
        }});
    }

    public List<String> readRecordPage(String taskId, int page) {
        var file = recordPage(taskId, page);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            var parsed = mapper.readValue(Files.readAllBytes(file),
                new TypeReference<AnalysisModels.ResultFile<String>>() {
                });
            return parsed.getItems() == null ? List.of() : parsed.getItems();
        } catch (IOException error) {
            throw new IllegalStateException("Failed to read record page", error);
        }
    }

    public AnalysisModels.StoredRecord record(String taskId, String key) {
        var file = recordFile(taskId, key);
        return Files.isRegularFile(file)
            ? readJson(file, AnalysisModels.StoredRecord.class) : null;
    }

    public void writeRecord(String taskId, String key,
        AnalysisModels.StoredRecord record) {
        writeJson(recordFile(taskId, key), record);
    }

    public List<String> recordKeys(String taskId) {
        var dir = taskDir(taskId).resolve("records");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            return stream.map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".json"))
                .map(name -> name.substring(0, name.length() - ".json".length()))
                .sorted()
                .toList();
        } catch (IOException error) {
            throw new IllegalStateException("Failed to list result records", error);
        }
    }

    public static String recordKey(AnalysisModels.StoredRecord record) {
        var raw = value(record.getGroup()) + "\u0000" + value(record.getVersion())
            + "\u0000" + value(record.getKind()) + "\u0000" + value(record.getName());
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (var b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private Path recordPage(String taskId, int page) {
        return taskDir(taskId).resolve("record-pages")
            .resolve(String.format("page-%06d.json", page));
    }

    private Path recordFile(String taskId, String key) {
        return taskDir(taskId).resolve("records").resolve(key + ".json");
    }

    // ------------------------------------------------------------------ paths

    private Path selectionFile(String id) {
        return selectionDir(id).resolve(SELECTION_FILE);
    }

    private Path selectionDir(String id) {
        return root.resolve("selections").resolve(safe(id));
    }

    private Path taskFile(String id) {
        return taskDir(id).resolve(TASK_FILE);
    }

    private Path taskDir(String id) {
        return tasksDir().resolve(safe(id));
    }

    private Path tasksDir() {
        return root.resolve("tasks");
    }

    private Object lock(String key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    // --------------------------------------------------------------- JSON I/O

    private <T> T readJson(Path file, Class<T> type) {
        try {
            // NIO opens files with delete sharing on Windows, so a concurrent
            // poll cannot block the worker's atomic replace of this file.
            return mapper.readValue(Files.readAllBytes(file), type);
        } catch (IOException error) {
            throw new IllegalStateException("Failed to read " + file.getFileName(), error);
        }
    }

    private void writeJson(Path file, Object value) {
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            tmp = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), value);
            replaceWithRetry(tmp, file);
            tmp = null;
        } catch (IOException error) {
            throw new IllegalStateException(
                "Failed to write state file " + file.getFileName(), error);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of an unfinished temporary file.
                }
            }
        }
    }

    private static void replaceWithRetry(Path tmp, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (FileSystemException error) {
                if (attempt >= 8) {
                    throw error;
                }
                try {
                    Thread.sleep(10L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
            }
        }
    }

    private static String safe(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]+")) {
            throw new InvalidIdException("Unsafe storage id");
        }
        return id;
    }

    private static RuntimeException notFoundOrSame(String resource, String id,
        IllegalStateException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NoSuchFileException) {
                return new NotFoundException(resource + " not found: " + id);
            }
        }
        return error;
    }

    /** Thrown when a selection or analysis id does not exist on disk. */
    public static class NotFoundException extends RuntimeException {

        public NotFoundException(String message) {
            super(message);
        }
    }

    /** Thrown when a resource id cannot safely map to a storage path. */
    public static class InvalidIdException extends IllegalArgumentException {

        public InvalidIdException(String message) {
            super(message);
        }
    }

    /** Thrown when names are appended to an already finalized selection. */
    public static class SelectionFinalizedException extends IllegalStateException {

        public SelectionFinalizedException(String message) {
            super(message);
        }
    }

    /** Thrown when a non-empty selection is required but no names were added. */
    public static class SelectionEmptyException extends IllegalStateException {

        public SelectionEmptyException(String message) {
            super(message);
        }
    }

    private static String value(String value) {
        return value == null ? "" : value;
    }
}
