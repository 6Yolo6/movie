package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "POSTER_PYTHON_FIXTURE", matches = "owned-mailbox")
class PosterFileInteropTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path parent = Path.of("/poster-fixture");
    private final Path mailbox = parent.resolve("interop");

    private Path send(ObjectNode request) throws Exception {
        assertEquals("owned-linux-volume", System.getenv("POSTER_FILE_FIXTURE"));
        assertEquals("/poster-fixture", System.getenv("POSTER_FILE_FIXTURE_ROOT"));
        assertTrue(Files.exists(mailbox.resolve("ready")));
        String id = UUID.randomUUID().toString();
        Path temporary = mailbox.resolve("requests").resolve(id + ".tmp");
        Path published = temporary.resolveSibling(id + ".json");
        Files.writeString(temporary, mapper.writeValueAsString(request));
        Files.move(temporary, published, StandardCopyOption.ATOMIC_MOVE);
        return mailbox.resolve("responses").resolve(id + ".json");
    }

    private ObjectNode response(Path response) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(response) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(Files.exists(response), "Python fixture did not return a response");
        ObjectNode result = (ObjectNode) mapper.readTree(Files.readString(response));
        assertTrue(result.path("ok").asBoolean(), () -> "Python fixture failed: " + result.path("failureType").asText());
        return result;
    }

    @Test
    void javaAndPythonReadEachOthersOriginalBytesAndMetadata() throws Exception {
        Path root = parent.resolve(UUID.randomUUID().toString());
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/跨语言/poster.jpg";
        byte[] original = new byte[]{1, 2, 3, 4};
        var written = store.put(key, original, "image/jpeg");
        var read = mapper.createObjectNode().put("root", root.toString()).put("action", "read").put("key", key);
        var received = response(send(read));
        assertArrayEquals(original, Base64.getDecoder().decode(received.path("body").asText()));
        assertEquals(written, mapper.treeToValue(received.path("metadata"), FilePosterStore.Metadata.class));
        var replace = mapper.createObjectNode().put("root", root.toString()).put("action", "put").put("key", key)
                .put("body", Base64.getEncoder().encodeToString(new byte[]{5, 6, 7, 8})).put("contentType", "image/custom")
                .put("etag", "python-etag").put("modifiedMillis", 1700000000123L);
        replace.putObject("headers").put("Content-Language", "zh");
        response(send(replace));
        try (var image = store.open(key)) {
            image.verify();
            assertEquals("python-etag", image.metadata().etag());
            assertEquals(1700000000123L, image.metadata().modifiedMillis());
            assertEquals("image/custom", image.metadata().contentType());
            assertEquals("zh", image.metadata().headers().get("Content-Language"));
            ByteBuffer bytes = ByteBuffer.allocate(4);
            assertEquals(4, image.channel().read(bytes, 0));
            assertArrayEquals(new byte[]{5, 6, 7, 8}, bytes.array());
        }
    }

    @Test
    void pythonWriteWaitsForTheJavaRecordLock() throws Exception {
        Path root = parent.resolve(UUID.randomUUID().toString());
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/locked/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        response(send(mapper.createObjectNode().put("root", root.toString()).put("action", "read").put("key", key)));
        int stripe = Integer.parseInt(FilePosterStore.keyHash(key).substring(62), 16) & 63;
        Path received;
        try (FileChannel channel = FileChannel.open(root.resolve("locks").resolve(stripe + ".lock"), StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            received = send(mapper.createObjectNode().put("root", root.toString()).put("action", "put").put("key", key)
                    .put("body", Base64.getEncoder().encodeToString(new byte[]{4, 5, 6})).put("contentType", "image/jpeg")
                    .put("modifiedMillis", 1700000000000L));
            Thread.sleep(150);
            assertFalse(Files.exists(received), "Python publication bypassed the Java record lock");
        }
        response(received);
        try (var image = store.open(key)) { image.verify(); }
    }

    @Test
    void pendingMirrorMarkerIsHonoredAndClearedAcrossLanguages() throws Exception {
        Path root = parent.resolve(UUID.randomUUID().toString());
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/pending/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        response(send(mapper.createObjectNode().put("root", root.toString()).put("action", "mirror-failure").put("key", key)));
        assertThrows(java.io.IOException.class, () -> store.open(key));
        store.importFrom(key, () -> new FilePosterStore.Source(new java.io.ByteArrayInputStream(new byte[]{4, 5, 6}), 3,
                new FilePosterStore.Representation("image/jpeg", "reconciled", 1700000000000L, java.util.Map.of())));
        var selected = response(send(mapper.createObjectNode().put("root", root.toString()).put("action", "read").put("key", key)));
        assertEquals("reconciled", selected.path("metadata").path("etag").asText());
    }
}
