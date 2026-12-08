package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

class FilePosterStoreTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC);

    private FilePosterStore store() throws IOException {
        return new FilePosterStore(directory.resolve("poster-files"), mapper, clock, path -> { }, phase -> { });
    }

    private String body(FilePosterStore.Image image) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate((int) image.metadata().bytes());
        int offset = 0;
        while (buffer.hasRemaining()) {
            int read = image.channel().read(buffer, offset);
            if (read < 0) throw new IOException("Unexpected fixture end of image");
            offset += read;
        }
        return new String(buffer.array(), StandardCharsets.UTF_8);
    }

    @Test
    void writesOriginalBytesMimeValidatorsAndTimestamp() throws Exception {
        var store = store();
        byte[] bytes = "original-image".getBytes(StandardCharsets.UTF_8);
        var metadata = store.put("tmdb/movie/1/poster.jpg", new ByteArrayInputStream(bytes), bytes.length,
                "image/custom", "source-multipart-2", 1700000000000L, Map.of("X-Amz-Meta-Fixture", "kept", "Content-Language", "zh"));
        try (var image = store.open(metadata.key())) {
            image.verify();
            assertEquals("original-image", body(image));
            assertEquals(metadata, image.metadata());
            assertEquals("image/custom", metadata.contentType());
            assertEquals("source-multipart-2", metadata.etag());
            assertEquals(1700000000000L, metadata.modifiedMillis());
            assertEquals("kept", metadata.headers().get("X-Amz-Meta-Fixture"));
            assertThrows(UnsupportedOperationException.class, () -> metadata.headers().put("Content-Language", "en"));
            assertTrue(store.blobLocation(metadata).matches("[0-9a-f]{64}/[0-9a-f]{32}\\.blob"));
        }
    }

    @Test
    void defaultBeanIsAbsentAndUnsafeDirectoriesAreRejected() throws Exception {
        new ApplicationContextRunner().withBean(ObjectMapper.class, () -> mapper)
                .withUserConfiguration(FilePosterStore.class).run(context -> assertTrue(context.getBeansOfType(FilePosterStore.class).isEmpty()));
        assertThrows(IllegalArgumentException.class, () -> new FilePosterStore("", mapper));
        assertThrows(IllegalArgumentException.class, () -> new FilePosterStore(Path.of("relative"), mapper, clock, path -> { }, phase -> { }));
        Path occupied = directory.resolve("unrelated");
        Files.createDirectory(occupied);
        Files.writeString(occupied.resolve("keep.txt"), "untouched");
        assertThrows(IOException.class, () -> new FilePosterStore(occupied, mapper, clock, path -> { }, phase -> { }));
        assertEquals("untouched", Files.readString(occupied.resolve("keep.txt")));
    }

    @Test
    void opaqueKeysCannotEscapeTheStoreAndMissingReadsDoNotCreateMetadata() throws Exception {
        var store = store();
        String key = "../private/../../photo.png";
        store.put(key, new byte[]{1, 2, 3}, "image/png");
        try (var image = store.open(key)) { image.verify(); }
        assertFalse(Files.exists(directory.resolve("photo.png")));
        long before;
        try (var entries = Files.list(directory.resolve("poster-files/metadata"))) { before = entries.count(); }
        assertFalse(store.exists("mv/missing/poster.jpg"));
        try (var entries = Files.list(directory.resolve("poster-files/metadata"))) { assertEquals(before, entries.count()); }
    }

    @Test
    void overwriteKeepsAnOpenedGenerationConsistent() throws Exception {
        var store = store();
        String key = "mv/fixture/poster.jpg";
        store.put(key, "old-content".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        try (var before = store.open(key)) {
            store.put(key, "new-content".getBytes(StandardCharsets.UTF_8), "image/webp");
            before.verify();
            assertEquals("old-content", body(before));
            try (var after = store.open(key)) {
                after.verify();
                assertEquals("new-content", body(after));
                assertNotEquals(before.metadata().etag(), after.metadata().etag());
                assertEquals("image/webp", after.metadata().contentType());
            }
        }
    }

    @Test
    void failureBeforeMetadataPublicationRetainsThePreviousImage() throws Exception {
        var fail = new AtomicBoolean(false);
        var store = new FilePosterStore(directory.resolve("poster-files"), mapper, clock, path -> { }, phase -> {
            if (fail.get() && phase == FilePosterStore.Phase.BLOB_DURABLE) throw new IOException("fixture publication failure");
        });
        store.put("mv/fixture/poster.jpg", "old".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        fail.set(true);
        assertThrows(IOException.class, () -> store.put("mv/fixture/poster.jpg", "new".getBytes(StandardCharsets.UTF_8), "image/jpeg"));
        try (var image = store.open("mv/fixture/poster.jpg")) { image.verify(); assertEquals("old", body(image)); }
    }

    @Test
    void uncertainDirectorySyncCannotLeaveMetadataPointingToDeletedBytes() throws Exception {
        var fail = new AtomicBoolean(false);
        var store = new FilePosterStore(directory.resolve("poster-files"), mapper, clock, path -> {
            if (fail.get() && path.getFileName().toString().equals("metadata")) throw new IOException("fixture sync failure");
        }, phase -> { });
        store.put("mv/fixture/poster.jpg", "old".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        fail.set(true);
        assertThrows(IOException.class, () -> store.put("mv/fixture/poster.jpg", "new".getBytes(StandardCharsets.UTF_8), "image/jpeg"));
        try (var image = store.open("mv/fixture/poster.jpg")) { image.verify(); assertTrue(List.of("old", "new").contains(body(image))); }
    }

    @Test
    void declaredLengthAndIntegrityFailuresRemainVisible() throws Exception {
        var store = store();
        assertThrows(IOException.class, () -> store.put("mv/short.jpg", new ByteArrayInputStream(new byte[]{1, 2}), 3, "image/jpeg", null, 1));
        assertFalse(store.exists("mv/short.jpg"));
        var metadata = store.put("mv/fixture/poster.jpg", "valid".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        Path path = directory.resolve("poster-files/blobs").resolve(store.blobLocation(metadata));
        Files.writeString(path, "wrong");
        try (var image = store.open(metadata.key())) { assertThrows(IOException.class, image::verify); }
    }

    @Test
    void invalidMetadataCannotSelectAnUnrelatedFile() throws Exception {
        var store = store();
        String key = "mv/fixture/poster.jpg";
        store.put(key, "valid".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        Path metadata = directory.resolve("poster-files/metadata").resolve(FilePosterStore.keyHash(key) + ".json");
        var document = mapper.readTree(Files.readString(metadata));
        ((com.fasterxml.jackson.databind.node.ObjectNode) document).put("blob", "../../unrelated");
        Files.writeString(metadata, mapper.writeValueAsString(document));
        assertThrows(IOException.class, () -> store.open(key));
        assertThrows(IllegalArgumentException.class, () -> store.put("mv/bad.jpg", new byte[]{1}, "image/jpeg\r\nUnsafe: value"));
        assertThrows(IllegalArgumentException.class, () -> store.put("mv/bad.jpg", new ByteArrayInputStream(new byte[]{1}), 1,
                "image/jpeg", "etag", 1, Map.of("Set-Cookie", "untrusted")));
    }

    @Test
    void concurrentWritersPublishOnlyCompleteImages() throws Exception {
        var store = store();
        var executor = Executors.newFixedThreadPool(4);
        try {
            var requests = new java.util.ArrayList<CompletableFuture<Void>>();
            for (int index = 0; index < 20; index++) {
                String content = "image-" + index;
                requests.add(CompletableFuture.runAsync(() -> {
                    try {
                        store.put("mv/concurrent/poster.jpg", content.getBytes(StandardCharsets.UTF_8), "image/jpeg");
                        try (var image = store.open("mv/concurrent/poster.jpg")) { image.verify(); }
                    } catch (IOException failure) { throw new IllegalStateException(failure); }
                }, executor));
            }
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).join();
            try (var image = store.open("mv/concurrent/poster.jpg")) { image.verify(); assertTrue(body(image).startsWith("image-")); }
        } finally { executor.shutdownNow(); }
    }

    @Test
    void failedOriginWriteKeepsThePreviousFileWhileSuccessfulMirrorKeepsSourceMetadata() throws Exception {
        var store = store();
        String key = "mv/mirror/poster.jpg";
        store.put(key, "old".getBytes(StandardCharsets.UTF_8), "image/jpeg");
        assertThrows(IOException.class, () -> store.putMirrored(key, new ByteArrayInputStream(new byte[]{1, 2, 3}), 3, "image/png",
                (path, metadata) -> { throw new IOException("fixture mirror outage"); }));
        assertThrows(IOException.class, () -> store.open(key));
        assertThrows(IOException.class, () -> store.put(key, new byte[]{1}, "image/jpeg"));
        store.importFrom(key, () -> new FilePosterStore.Source(new ByteArrayInputStream("old".getBytes(StandardCharsets.UTF_8)), 3,
                new FilePosterStore.Representation("image/jpeg", "old-origin-etag", 1700000000000L, Map.of())));
        try (var image = store.open(key)) { image.verify(); assertEquals("old", body(image)); }
        store.putMirrored(key, new ByteArrayInputStream("new".getBytes(StandardCharsets.UTF_8)), 3, "image/png", (path, metadata) -> {
            assertEquals("new", Files.readString(path));
            return new FilePosterStore.Representation("image/custom", "origin-etag", 1700000000123L, Map.of("Content-Language", "zh"));
        });
        try (var image = store.open(key)) {
            image.verify();
            assertEquals("origin-etag", image.metadata().etag());
            assertEquals("image/custom", image.metadata().contentType());
            assertEquals(1700000000123L, image.metadata().modifiedMillis());
        }
    }

    @Test
    void importReadsUnderTheKeyLockAndClosesTheSource() throws Exception {
        var store = store();
        var closed = new AtomicBoolean(false);
        var source = new ByteArrayInputStream("source".getBytes(StandardCharsets.UTF_8)) {
            @Override public void close() { closed.set(true); }
        };
        store.importFrom("mv/import/poster.jpg", () -> new FilePosterStore.Source(source, 6,
                new FilePosterStore.Representation("image/jpeg", "import-etag", 1700000000000L, Map.of())));
        assertTrue(closed.get());
        try (var image = store.open("mv/import/poster.jpg")) { image.verify(); assertEquals("source", body(image)); }
    }
}
