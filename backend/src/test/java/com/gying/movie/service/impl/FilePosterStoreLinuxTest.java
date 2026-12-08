package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.Map;
import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "POSTER_FILE_FIXTURE", matches = "owned-linux-volume")
class FilePosterStoreLinuxTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private Path root() {
        assertEquals("Linux", System.getProperty("os.name"));
        assertEquals("/poster-fixture", System.getenv("POSTER_FILE_FIXTURE_ROOT"));
        Path parent = Path.of("/poster-fixture");
        assertTrue(Files.isDirectory(parent));
        return parent.resolve(UUID.randomUUID().toString());
    }

    @Test
    void usesRealDirectoryFsyncAndPrivateMetadataOnNativeVolume() throws Exception {
        Path root = root();
        assertNotEquals("9p", Files.getFileStore(root.getParent()).type());
        var store = new FilePosterStore(root.toString(), mapper);
        var metadata = store.put("mv/fixture/poster.jpg", new byte[]{1, 2, 3}, "image/jpeg");
        Path manifest = root.resolve("metadata").resolve(FilePosterStore.keyHash(metadata.key()) + ".json");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(manifest)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("metadata"))));
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("blobs").resolve(store.blobLocation(metadata)))));
        try (var image = store.open(metadata.key())) { image.verify(); }
    }

    @Test
    void independentInstanceReadsTheCommittedRepresentation() throws Exception {
        Path root = root();
        var before = new FilePosterStore(root.toString(), mapper);
        var metadata = before.put("tmdb/movie/2/poster.jpg", new ByteArrayInputStream(new byte[]{9, 8, 7}), 3,
                "image/jpeg", "opaque-source-etag", 1700000000123L);
        var after = new FilePosterStore(root.toString(), mapper);
        try (var image = after.open(metadata.key())) {
            image.verify();
            assertEquals(metadata, image.metadata());
        }
    }

    @Test
    void openedReaderSurvivesAtomicReplacementAndOldBlobUnlink() throws Exception {
        Path root = root();
        var store = new FilePosterStore(root.toString(), mapper);
        var previous = store.put("mv/fixture/poster.jpg", new byte[]{1, 2, 3}, "image/jpeg");
        Path oldBlob = root.resolve("blobs").resolve(store.blobLocation(previous));
        try (var reader = store.open(previous.key())) {
            store.put(previous.key(), new byte[]{4, 5, 6}, "image/jpeg");
            assertFalse(Files.exists(oldBlob));
            reader.verify();
            ByteBuffer bytes = ByteBuffer.allocate(3);
            assertEquals(3, reader.channel().read(bytes, 0));
            assertArrayEquals(new byte[]{1, 2, 3}, bytes.array());
        }
    }

    @Test
    void symlinkedMetadataAndMissingLockFailClosed() throws Exception {
        Path root = root();
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/fixture/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        Path metadata = root.resolve("metadata").resolve(FilePosterStore.keyHash(key) + ".json");
        Path saved = root.resolve("saved.json");
        Files.move(metadata, saved);
        Files.createSymbolicLink(metadata, saved);
        assertThrows(java.io.IOException.class, () -> store.open(key));
        Files.delete(metadata);
        Files.move(saved, metadata);
        int stripe = Integer.parseInt(FilePosterStore.keyHash(key).substring(62), 16) & 63;
        Files.delete(root.resolve("locks").resolve(stripe + ".lock"));
        assertThrows(java.io.IOException.class, () -> store.open(key));
    }

    @Test
    void replacedBlobDirectoryCannotRedirectReadsOrWrites() throws Exception {
        Path root = root();
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/fixture/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        Path blobs = root.resolve("blobs");
        Path saved = root.resolve("saved-blobs");
        Files.move(blobs, saved);
        Files.createSymbolicLink(blobs, saved);
        assertThrows(java.io.IOException.class, () -> store.open(key));
        assertThrows(java.io.IOException.class, () -> store.put(key, new byte[]{4, 5, 6}, "image/jpeg"));
    }

    @Test
    void anotherProcessLockSerializesPublication() throws Exception {
        Path root = root();
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/fixture/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        int stripe = Integer.parseInt(FilePosterStore.keyHash(key).substring(62), 16) & 63;
        Path acquired = root.resolve("acquired.signal");
        Path release = root.resolve("release.signal");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process child = new ProcessBuilder(java.toString(), "-Xms16m", "-Xmx32m", "-XX:ActiveProcessorCount=1",
                "-cp", System.getProperty("java.class.path"), LockHolder.class.getName(),
                root.resolve("locks").resolve(stripe + ".lock").toString(), acquired.toString(), release.toString()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(acquired) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(Files.exists(acquired), "Child did not acquire the fixture lock");
            var publish = CompletableFuture.runAsync(() -> {
                try { store.put(key, new byte[]{4, 5, 6}, "image/jpeg"); }
                catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
            });
            Thread.sleep(100);
            assertFalse(publish.isDone());
            Files.writeString(release, "release");
            publish.get(5, TimeUnit.SECONDS);
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            try (var image = store.open(key)) { image.verify(); }
        } finally {
            if (child.isAlive()) {
                Files.writeString(release, "release");
                if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor();
            }
        }
    }

    @Test
    void processTerminationLeavesACompleteOldOrCommittedRepresentation() throws Exception {
        for (var phase : FilePosterStore.Phase.values()) {
            Path root = root();
            var store = new FilePosterStore(root.toString(), mapper);
            String key = "mv/crash/poster.jpg";
            store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
            Path java = Path.of(System.getProperty("java.home"), "bin", "java");
            Process child = new ProcessBuilder(java.toString(), "-Xms16m", "-Xmx64m", "-XX:ActiveProcessorCount=1",
                    "-cp", System.getProperty("java.class.path"), CrashWriter.class.getName(), root.toString(), phase.name()).start();
            try {
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertEquals(37, child.exitValue());
                var reopened = new FilePosterStore(root.toString(), mapper);
                try (var image = reopened.open(key)) {
                    image.verify();
                    ByteBuffer bytes = ByteBuffer.allocate(3);
                    assertEquals(3, image.channel().read(bytes, 0));
                    assertArrayEquals(phase == FilePosterStore.Phase.BLOB_DURABLE ? new byte[]{1, 2, 3} : new byte[]{4, 5, 6}, bytes.array());
                }
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
    }

    public static class LockHolder {
        public static void main(String[] arguments) throws Exception {
            try (FileChannel channel = FileChannel.open(Path.of(arguments[0]), StandardOpenOption.WRITE);
                 var lock = channel.lock()) {
                Files.writeString(Path.of(arguments[1]), "acquired");
                while (!Files.exists(Path.of(arguments[2]))) Thread.sleep(10);
            }
        }
    }

    public static class CrashWriter {
        public static void main(String[] arguments) throws Exception {
            var store = new FilePosterStore(Path.of(arguments[0]), new ObjectMapper(), Clock.systemUTC(), path -> {
                try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
            }, phase -> {
                if (phase.name().equals(arguments[1])) Runtime.getRuntime().halt(37);
            });
            store.put("mv/crash/poster.jpg", new byte[]{4, 5, 6}, "image/jpeg");
        }
    }

    @Test
    void processTerminationAfterOriginWriteBlocksFileReadsUntilReconciled() throws Exception {
        Path root = root();
        var store = new FilePosterStore(root.toString(), mapper);
        String key = "mv/crash-mirror/poster.jpg";
        store.put(key, new byte[]{1, 2, 3}, "image/jpeg");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process child = new ProcessBuilder(java.toString(), "-Xms16m", "-Xmx64m", "-XX:ActiveProcessorCount=1",
                "-cp", System.getProperty("java.class.path"), MirrorCrashWriter.class.getName(), root.toString()).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertEquals(37, child.exitValue());
            var reopened = new FilePosterStore(root.toString(), mapper);
            assertThrows(java.io.IOException.class, () -> reopened.open(key));
            byte[] currentOrigin = Files.readAllBytes(root.resolve("fixture-origin"));
            reopened.importFrom(key, () -> new FilePosterStore.Source(new ByteArrayInputStream(currentOrigin), currentOrigin.length,
                    new FilePosterStore.Representation("image/jpeg", "current-origin", 1700000000000L, Map.of())));
            try (var image = reopened.open(key)) {
                image.verify();
                assertEquals("current-origin", image.metadata().etag());
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    public static class MirrorCrashWriter {
        public static void main(String[] arguments) throws Exception {
            Path root = Path.of(arguments[0]);
            var store = new FilePosterStore(root.toString(), new ObjectMapper());
            store.putMirrored("mv/crash-mirror/poster.jpg", new ByteArrayInputStream(new byte[]{4, 5, 6}), 3, "image/jpeg", (blob, metadata) -> {
                try (var source = java.nio.channels.FileChannel.open(blob, StandardOpenOption.READ);
                     var target = java.nio.channels.FileChannel.open(root.resolve("fixture-origin"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    assertEquals(3, source.transferTo(0, 3, target));
                    target.force(true);
                }
                Runtime.getRuntime().halt(37);
                return null;
            });
        }
    }
}
