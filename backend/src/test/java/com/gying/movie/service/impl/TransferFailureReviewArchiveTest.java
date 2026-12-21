package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransferFailureReviewArchiveTest {
    @TempDir Path temp;

    @Test
    void aFailedMarkerWriteAfterAppendDoesNotDuplicateTheEventWhenStorageRecovers() throws Exception {
        var archive = archive(); archive.initialize();
        var event = event(1, "failure");
        Path blockedPrefix = temp.resolve("index").resolve(event.eventId().substring(8, 10));
        Files.writeString(blockedPrefix, "temporary index obstruction", StandardCharsets.UTF_8);
        archive.capture(event);
        assertThrows(IllegalStateException.class, () -> archive.drain(10));
        assertEquals(1, Files.readAllLines(events(), StandardCharsets.UTF_8).size());
        Files.delete(blockedPrefix);
        assertEquals(1, archive.drain(10));
        assertEquals(1, archive.readEvents().size());
    }

    @Test
    void capturedEventSurvivesRestartAndRepeatedScanningDoesNotDuplicateIt() throws Exception {
        var archive = archive();
        var event = event(1, "failure");
        assertTrue(archive.capture(event));
        assertFalse(archive.capture(event));
        assertEquals(1, archive.drain(10));
        var restarted = archive();
        assertFalse(restarted.capture(event));
        assertEquals(1, restarted.readEvents().size());
        assertEquals(0, restarted.drain(10));
    }

    @Test
    void incompleteTailIsPreservedAndLaterValidWritesRemainReadable() throws Exception {
        var archive = archive();
        archive.capture(event(1, "first")); archive.drain(10);
        Path file = events();
        Files.writeString(file, "{\"eventId\":\"failure_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\"",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        var restarted = archive();
        assertEquals(1, restarted.readEvents().size());
        restarted.capture(event(2, "second")); restarted.drain(10);
        assertEquals(2, restarted.readEvents().size());
        try (var files = Files.list(temp.resolve("quarantine"))) { assertEquals(1, files.count()); }
    }

    @Test
    void aMissingDedupeMarkerIsRebuiltFromTheForcedJsonlBeforeThePendingEventIsDrained() throws Exception {
        var archive = archive();
        var event = event(1, "failure"); archive.capture(event); archive.drain(10);
        Files.delete(temp.resolve("index").resolve(event.eventId().substring(8, 10)).resolve(event.eventId()));
        var restarted = archive();
        assertTrue(restarted.capture(event));
        restarted.drain(10);
        assertEquals(1, restarted.readEvents().size());
    }

    @Test
    void aFullBatchOfCorruptPendingRecordsCannotBlockValidRecordsBehindIt() throws Exception {
        var archive = archive(); archive.initialize();
        for (int index = 0; index < 1001; index++) {
            Path pending = temp.resolve("pending").resolve("failure_" + String.format("%032x", index) + ".json");
            Files.writeString(pending, "{", StandardCharsets.UTF_8);
        }
        archive.capture(event(1002, "valid event"));
        int processed = archive.drain(1000) + archive.drain(1000);
        assertEquals(1002, processed);
        assertEquals(0, archive.drain(1000));
        assertEquals(1, archive.readEvents().size());
        try (var files = Files.list(temp.resolve("quarantine"))) { assertEquals(1001, files.count()); }
    }

    @Test
    void newestFirstStreamingPreservesUnicodeAcrossReaderBlockBoundaries() throws Exception {
        var archive = archive();
        String reason = "中文证据".repeat(2500);
        archive.capture(event(1, reason)); archive.drain(10);
        archive.capture(event(2, "newest")); archive.drain(10);
        var values = archive.readEvents();
        assertEquals(2, values.size());
        assertEquals("newest", values.get(0).failureReason());
        assertEquals(reason, values.get(1).failureReason());
    }

    @Test
    void anOversizedMalformedLineDoesNotGrowTheReaderBufferOrHideFollowingRecords() throws Exception {
        var archive = archive();
        archive.capture(event(1, "first")); archive.drain(10);
        Files.writeString(events(), "x".repeat(70_000) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        archive.capture(event(2, "second")); archive.drain(10);
        assertEquals(2, archive.readEvents().size());
        assertEquals(1, archive.unreadableRecords());
        assertEquals(2, archive.readEvents().size());
        assertEquals(1, archive.unreadableRecords());
    }

    @Test
    void aPinnedFilePrefixExcludesAnAppendBeyondTheQuerySnapshot() throws Exception {
        Path file = temp.resolve("reader.jsonl");
        String first = "第一条\n";
        Files.writeString(file, first + "第二条\n", StandardCharsets.UTF_8);
        var lines = new ArrayList<String>();
        TransferFailureReviewReader.read(file, first.getBytes(StandardCharsets.UTF_8).length, true, lines::add);
        assertEquals(java.util.List.of("第一条"), lines);
    }

    @Test
    void reusesPreconfiguredObjectMapperAndHandlesHighBitEventIds() throws Exception {
        ObjectMapper configured = new ObjectMapper()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var archive = new TransferFailureReviewArchive(configured, temp.toString());
        assertSame(configured, archive.objectMapper());
        var highBit = new TransferFailureReviewEvent("failure_ffffffffffffffffffffffffffffffff", "QUARK_TASK", 99L,
                "movie_1", "片名", "QUARK", "GYING", "abc", "QQ_BOT", "SOURCE_SCOPE", "DIRECTORY", "SCOPE_IDENTITY", "high bit",
                LocalDateTime.of(2026, 12, 20, 1, 2), LocalDateTime.of(2026, 12, 20, 1, 3), "FAILED", null, null,
                Map.of("type", "REVIEW_ONLY", "path", "/admin/resource-hub"));
        assertTrue(archive.capture(highBit));
        assertEquals(1, archive.drain(10));
        assertFalse(archive.capture(highBit));
        assertEquals(1, archive.readEvents().size());
    }

    private TransferFailureReviewArchive archive() { return new TransferFailureReviewArchive(new ObjectMapper(), temp.toString()); }
    private Path events() { return temp.resolve("events/events-2026-12-20.jsonl"); }
    private TransferFailureReviewEvent event(int id, String reason) {
        return new TransferFailureReviewEvent("failure_" + String.format("%032x", id), "QUARK_TASK", (long) id,
                "movie_1", "片名", "QUARK", "GYING", "abc", "QQ_BOT", "SOURCE_SCOPE", "DIRECTORY", "SCOPE_IDENTITY", reason,
                LocalDateTime.of(2026, 12, 20, 1, 2), LocalDateTime.of(2026, 12, 20, 1, 3), "FAILED", null, null,
                Map.of("type", "REVIEW_ONLY", "path", "/admin/resource-hub"));
    }
}
