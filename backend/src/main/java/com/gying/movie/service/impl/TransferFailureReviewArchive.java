package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Durable inbox and daily JSONL. Complete history stays on disk and is streamed for queries. */
@Component
public class TransferFailureReviewArchive {
    private static final Logger log = LoggerFactory.getLogger(TransferFailureReviewArchive.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ObjectMapper mapper;
    private final Path root;
    private final Object inboxLock = new Object();
    private final Object eventsLock = new Object();
    private final Set<EventIdKey> archivedIds = ConcurrentHashMap.newKeySet();
    private volatile boolean initialized;
    private volatile int unreadableRecords;

    public TransferFailureReviewArchive(ObjectMapper mapper, @Value("${resource-failure-review.archive-dir:${RESOURCE_FAILURE_REVIEW_ARCHIVE_DIR:/app/data/transfer-failure-review}}") String archiveDir) {
        this.mapper = resolveMapper(mapper);
        this.root = Path.of(archiveDir).toAbsolutePath().normalize();
    }

    private static ObjectMapper resolveMapper(ObjectMapper mapper) {
        if (mapper != null
                && !mapper.isEnabled(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                && mapper.getRegisteredModuleIds().stream().anyMatch(id ->
                        "jackson-datatype-jsr310".equals(id)
                                || "com.fasterxml.jackson.datatype.jsr310.JavaTimeModule".equals(id))) {
            return mapper;
        }
        ObjectMapper base = mapper == null ? new ObjectMapper() : mapper.copy();
        return base.findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    ObjectMapper objectMapper() {
        return mapper;
    }

    public boolean capture(TransferFailureReviewEvent event) {
        if (!valid(event)) throw new IllegalArgumentException("Invalid failure review event");
        if (isArchivedInMemory(event.eventId())) return false;
        synchronized (inboxLock) {
            try {
                prepare();
                if (isArchivedInMemory(event.eventId()) || Files.exists(marker(event.eventId()))) {
                    rememberArchivedId(event.eventId());
                    return false;
                }
                Path target = root.resolve("pending").resolve(event.eventId() + ".json");
                if (Files.exists(target)) return false;
                atomicWrite(target, mapper.writeValueAsString(event), false);
                return true;
            } catch (IOException error) { throw new IllegalStateException("Failure review inbox unavailable", error); }
        }
    }

    /** Rebuild missing on-disk dedupe markers after a process restart, using bounded line buffers. */
    public synchronized void initialize() {
        initializeAndVisit(null);
    }

    synchronized String initializeAndVisit(Consumer<TransferFailureReviewEvent> consumer) {
        if (initialized) return null;
        try {
            prepare();
            for (Path file : eventFiles(false)) recoverLastLine(file);
            visit(false, event -> {
                try { markArchived(event.eventId()); }
                catch (IOException error) { throw new IllegalStateException("Failure review index unavailable", error); }
                if (consumer != null) consumer.accept(event);
            });
            initialized = true;
            return consumer == null ? null : computeArchiveFingerprint();
        } catch (IOException error) { throw new IllegalStateException("Failure review archive initialization failed", error); }
    }

    public synchronized int drain(int limit) {
        return drainWithDelta(limit).processed();
    }

    synchronized DrainResult drainWithDelta(int limit) {
        initialize();
        List<Path> pending;
        try (var files = Files.list(root.resolve("pending"))) {
            pending = files.filter(path -> path.getFileName().toString().matches("failure_[a-f0-9]{32}\\.json"))
                    .limit(Math.min(Math.max(limit, 1), 1000)).sorted().toList();
        } catch (IOException error) { throw new IllegalStateException("Failure review inbox listing failed", error); }
        if (pending.isEmpty()) {
            return new DrainResult(0, null, null, List.of());
        }
        String beforeFingerprint;
        try {
            beforeFingerprint = computeArchiveFingerprint();
        } catch (IOException error) {
            throw new IllegalStateException("Failure review archive fingerprint failed", error);
        }
        int processed = 0;
        List<TransferFailureReviewEvent> appended = new ArrayList<>();
        Map<LocalDate, List<PendingRecord>> byDate = new LinkedHashMap<>();
        for (Path path : pending) {
            TransferFailureReviewEvent event;
            try {
                if (Files.isSymbolicLink(path) || Files.size(path) > TransferFailureReviewReader.MAX_LINE_BYTES)
                    throw new IOException("Failure review record exceeds budget");
                event = mapper.readValue(path.toFile(), TransferFailureReviewEvent.class);
                if (!valid(event) || !(event.eventId() + ".json").equals(path.getFileName().toString()))
                    throw new IOException("Incomplete failure review event");
            } catch (IOException error) {
                try { quarantine(path); processed++; }
                catch (IOException unavailable) { throw new IllegalStateException("Failure review quarantine unavailable", unavailable); }
                log.warn("Failure review malformed inbox event preserved: type={}", error.getClass().getSimpleName());
                continue;
            }
            try {
                if (isArchivedInMemory(event.eventId()) || Files.exists(marker(event.eventId()))) {
                    rememberArchivedId(event.eventId());
                    Files.deleteIfExists(path);
                    processed++;
                    continue;
                }
                LocalDate date = event.occurredAt() == null ? event.observedAt().toLocalDate() : event.occurredAt().toLocalDate();
                byDate.computeIfAbsent(date, ignored -> new ArrayList<>()).add(new PendingRecord(path, event));
            } catch (IOException error) {
                initialized = false;
                throw new IllegalStateException("Failure review archive append failed", error);
            }
        }
        for (var entry : byDate.entrySet()) {
            try {
                synchronized (eventsLock) {
                    List<PendingRecord> toAppend = new ArrayList<>();
                    for (PendingRecord record : entry.getValue()) {
                        if (isArchivedInMemory(record.event().eventId()) || Files.exists(marker(record.event().eventId()))) {
                            rememberArchivedId(record.event().eventId());
                            Files.deleteIfExists(record.path());
                            processed++;
                        } else {
                            toAppend.add(record);
                        }
                    }
                    if (!toAppend.isEmpty()) {
                        appendBatch(entry.getKey(), toAppend);
                        // Create markers only after the JSONL batch has been forced to disk.
                        for (PendingRecord record : toAppend) {
                            markArchived(record.event().eventId());
                            Files.deleteIfExists(record.path());
                            appended.add(record.event());
                            processed++;
                        }
                    }
                }
            } catch (IOException error) {
                initialized = false;
                throw new IllegalStateException("Failure review archive append failed", error);
            }
        }
        String afterFingerprint;
        try {
            afterFingerprint = computeArchiveFingerprint();
        } catch (IOException error) {
            throw new IllegalStateException("Failure review archive fingerprint failed", error);
        }
        return new DrainResult(processed, beforeFingerprint, afterFingerprint, appended);
    }

    /** Day descending, then newest appended record first within that day; pinned file prefixes. */
    public void visitEvents(Consumer<TransferFailureReviewEvent> consumer) throws IOException {
        initialize();
        visit(true, null, null, event -> {
            consumer.accept(event);
            return true;
        });
    }

    /** Date-pruned, early-stop streaming visitor; never materializes the full archive. */
    public void visitEventsWhile(LocalDate from, LocalDate to, Predicate<TransferFailureReviewEvent> visitor) throws IOException {
        initialize();
        visit(true, from, to, visitor);
    }

    /** Lightweight fingerprint of archived JSONL file sizes and quarantine count. */
    public String archiveFingerprint() throws IOException {
        initialize();
        return computeArchiveFingerprint();
    }

    private String computeArchiveFingerprint() throws IOException {
        StringBuilder fingerprint = new StringBuilder();
        synchronized (eventsLock) {
            for (Path path : eventFiles(true)) {
                fingerprint.append(path.getFileName()).append(':').append(Files.size(path)).append(';');
            }
        }
        fingerprint.append("q=").append(quarantineCount());
        return fingerprint.toString();
    }

    /** Small fixture helper. Production pagination never materializes the whole history. */
    public List<TransferFailureReviewEvent> readEvents() throws IOException {
        List<TransferFailureReviewEvent> values = new ArrayList<>();
        visitEvents(values::add);
        return values;
    }

    private void visit(boolean reverse, Consumer<TransferFailureReviewEvent> consumer) throws IOException {
        visit(reverse, null, null, event -> {
            consumer.accept(event);
            return true;
        });
    }

    private void visit(boolean reverse, LocalDate from, LocalDate to, Predicate<TransferFailureReviewEvent> visitor) throws IOException {
        List<FilePrefix> prefixes = new ArrayList<>();
        synchronized (eventsLock) {
            for (Path path : eventFiles(reverse)) {
                if (!fileDateInRange(path, from, to)) continue;
                prefixes.add(new FilePrefix(path, Files.size(path)));
            }
        }
        int[] bad = {0};
        boolean completedAll = true;
        for (FilePrefix prefix : prefixes) {
            boolean keepGoing = TransferFailureReviewReader.readWhile(prefix.path(), prefix.length(), reverse, line -> {
                TransferFailureReviewEvent event;
                try {
                    if (line == null) throw new IOException("Failure review archive line exceeds budget");
                    event = mapper.readValue(line, TransferFailureReviewEvent.class);
                    if (!valid(event)) throw new IOException("Incomplete archived failure event");
                } catch (IOException malformed) { bad[0]++; return true; }
                return visitor.test(event);
            });
            if (!keepGoing) {
                completedAll = false;
                break;
            }
        }
        if (completedAll && from == null && to == null) {
            unreadableRecords = bad[0] + quarantineCount();
        }
    }

    private static boolean fileDateInRange(Path path, LocalDate from, LocalDate to) {
        if (from == null && to == null) return true;
        String name = path.getFileName().toString();
        if (name.length() < 17) return true;
        try {
            LocalDate fileDate = LocalDate.parse(name.substring(7, 17));
            return (from == null || !fileDate.isBefore(from)) && (to == null || !fileDate.isAfter(to));
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    public synchronized void writeState(Object summary, Map<String, Object> cursor) {
        try {
            prepare();
            atomicWrite(root.resolve("summary.json"), mapper.writeValueAsString(summary), true);
            atomicWrite(root.resolve("summaries").resolve("summary-" + LocalDate.now(ZONE) + ".json"),
                    mapper.writeValueAsString(summary), true);
            atomicWrite(root.resolve("cursor.json"), mapper.writeValueAsString(cursor), true);
        } catch (IOException error) { throw new IllegalStateException("Failure review summary persistence failed", error); }
    }

    public String startedAt() { return metadataText("metadata.json", "archiveStartedAt"); }
    public String persistedRefreshAt() { return metadataText("cursor.json", "lastRefreshAt"); }
    public String persistedFullScanAt() { return metadataText("cursor.json", "lastFullScanAt"); }
    public String persistedWatermarkAt() { return metadataText("cursor.json", "lastWatermarkAt"); }
    public int unreadableRecords() { return unreadableRecords; }

    public Map<String, Long> persistedCursors() {
        Map<String, Long> result = new LinkedHashMap<>();
        try {
            Path file = root.resolve("cursor.json");
            if (!Files.exists(file) || Files.size(file) > 65_536) return result;
            var values = mapper.readTree(file.toFile()).path("nextRecordIds");
            for (String kind : TransferFailureReviewRepository.KINDS) {
                var value = values.path(kind);
                if (value.canConvertToLong() && value.asLong(-1) >= 0) result.put(kind, value.asLong());
            }
        } catch (IOException malformed) { log.warn("Failure review cursor unavailable: type={}", malformed.getClass().getSimpleName()); }
        return result;
    }

    private String metadataText(String name, String key) {
        try {
            Path file = root.resolve(name);
            if (!Files.exists(file) || Files.size(file) > 65_536) return null;
            return mapper.readTree(file.toFile()).path(key).asText(null);
        } catch (IOException unavailable) { return null; }
    }

    private List<Path> eventFiles(boolean reverse) throws IOException {
        prepare();
        try (var files = Files.list(root.resolve("events"))) {
            Comparator<Path> order = Comparator.comparing(path -> path.getFileName().toString());
            if (reverse) order = order.reversed();
            return files.filter(path -> path.getFileName().toString().matches("events-[0-9]{4}-[0-9]{2}-[0-9]{2}\\.jsonl")
                    && !Files.isSymbolicLink(path)).sorted(order).toList();
        }
    }

    private void prepare() throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("Failure review archive path is a symbolic link");
        for (String name : List.of("pending", "events", "index", "summaries", "quarantine")) {
            Path directory = root.resolve(name);
            if (Files.isSymbolicLink(directory)) throw new IOException("Failure review directory is a symbolic link");
            Files.createDirectories(directory);
        }
        Path metadata = root.resolve("metadata.json");
        if (!Files.exists(metadata)) {
            try { atomicWrite(metadata, mapper.writeValueAsString(Map.of("version", 1,
                    "archiveStartedAt", LocalDateTime.now(ZONE).toString())), false); }
            catch (FileAlreadyExistsException concurrent) { /* concurrent first capture */ }
        }
    }

    private Path marker(String id) { return root.resolve("index").resolve(id.substring(8, 10)).resolve(id); }
    private void markArchived(String id) throws IOException {
        Path target = marker(id);
        Files.createDirectories(target.getParent());
        if (!Files.exists(target)) {
            try { atomicWrite(target, "1\n", false); }
            catch (FileAlreadyExistsException concurrent) { /* same immutable event */ }
        }
        rememberArchivedId(id);
    }

    private boolean isArchivedInMemory(String id) {
        return archivedIds.contains(EventIdKey.from(id));
    }

    private void rememberArchivedId(String id) {
        archivedIds.add(EventIdKey.from(id));
    }

    private void quarantine(Path source) throws IOException {
        Path target = root.resolve("quarantine").resolve(source.getFileName() + "." + UUID.randomUUID() + ".bad");
        Files.move(source, target);
        unreadableRecords++;
    }

    private int quarantineCount() throws IOException {
        try (var files = Files.list(root.resolve("quarantine"))) { return (int) Math.min(Integer.MAX_VALUE, files.count()); }
    }

    private void append(TransferFailureReviewEvent event) throws IOException {
        LocalDate date = event.occurredAt() == null ? event.observedAt().toLocalDate() : event.occurredAt().toLocalDate();
        Path target = root.resolve("events").resolve("events-" + date + ".jsonl");
        if (Files.exists(target)) recoverLastLine(target);
        byte[] bytes = (mapper.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private void appendBatch(LocalDate date, List<PendingRecord> records) throws IOException {
        Path target = root.resolve("events").resolve("events-" + date + ".jsonl");
        if (Files.exists(target)) recoverLastLine(target);
        StringBuilder joined = new StringBuilder(records.size() * 512);
        for (PendingRecord record : records) {
            joined.append(mapper.writeValueAsString(record.event())).append('\n');
        }
        byte[] bytes = joined.toString().getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    /** Preserve an interrupted tail separately, then restore the JSONL append boundary. */
    void recoverLastLine(Path path) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            long size = file.length();
            if (size == 0) return;
            file.seek(size - 1);
            if (file.read() == '\n') return;
            long start = size - 1;
            int length = 0;
            while (start >= 0 && length <= TransferFailureReviewReader.MAX_LINE_BYTES) {
                file.seek(start);
                if (file.read() == '\n') break;
                start--; length++;
            }
            if (length > TransferFailureReviewReader.MAX_LINE_BYTES) throw new IOException("Interrupted archive tail exceeds budget");
            long lastStart = start + 1;
            byte[] tail = new byte[(int) (size - lastStart)];
            file.seek(lastStart); file.readFully(tail);
            try {
                if (!valid(mapper.readValue(tail, TransferFailureReviewEvent.class))) throw new IOException("Incomplete archive tail");
                file.seek(size); file.write('\n');
            } catch (IOException incomplete) {
                Files.write(root.resolve("quarantine").resolve("tail-" + UUID.randomUUID() + ".bad"), tail, StandardOpenOption.CREATE_NEW);
                file.setLength(lastStart);
                unreadableRecords++;
            }
            file.getChannel().force(true);
        }
    }

    private static boolean valid(TransferFailureReviewEvent event) {
        return event != null && event.eventId() != null && event.eventId().matches("failure_[a-f0-9]{32}")
                && event.recordId() != null && event.recordId() > 0 && event.observedAt() != null
                && TransferFailureReviewRepository.KINDS.contains(event.kind()) && event.category() != null
                && event.provider() != null && event.failureReason() != null;
    }

    private void atomicWrite(Path target, String value, boolean replace) throws IOException {
        if (Files.isSymbolicLink(target)) throw new IOException("Failure review file is a symbolic link");
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                if (replace) Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                else Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                if (replace) Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                else Files.move(temporary, target);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private record FilePrefix(Path path, long length) { }
    private record PendingRecord(Path path, TransferFailureReviewEvent event) { }
    record DrainResult(int processed, String beforeFingerprint, String afterFingerprint,
            List<TransferFailureReviewEvent> appended) { }
    private record EventIdKey(long high, long low) {
        static EventIdKey from(String id) {
            return new EventIdKey(
                    Long.parseUnsignedLong(id, 8, 24, 16),
                    Long.parseUnsignedLong(id, 24, 40, 16));
        }
    }
}
