package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
@ConditionalOnProperty(name = "app.poster-files.enabled", havingValue = "true")
public class FilePosterStore {
    private static final Logger log = LoggerFactory.getLogger(FilePosterStore.class);
    private static final int STRIPES = 64;
    private static final int MAX_METADATA_BYTES = 16384;
    private final Path root;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final DirectorySync directorySync;
    private final PublishHook hook;
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];

    public record Metadata(String key, String blob, long bytes, String sha256, String contentType,
                           String etag, long modifiedMillis, Map<String, String> headers) {
        public Metadata { headers = headers == null ? Map.of() : Map.copyOf(headers); }
    }

    enum Phase { BLOB_DURABLE, METADATA_DURABLE }

    @FunctionalInterface
    interface DirectorySync { void sync(Path directory) throws IOException; }

    @FunctionalInterface
    interface PublishHook { void reached(Phase phase) throws IOException; }

    public record Representation(String contentType, String etag, long modifiedMillis, Map<String, String> headers) {
        public Representation { headers = headers == null ? Map.of() : Map.copyOf(headers); }
    }

    public record Source(InputStream input, long bytes, Representation representation) implements AutoCloseable {
        @Override
        public void close() throws IOException { input.close(); }
    }

    @FunctionalInterface
    public interface OriginWriter { Representation write(Path blob, Metadata proposed) throws IOException; }

    @FunctionalInterface
    public interface OriginReader { Source open() throws IOException; }

    @FunctionalInterface
    private interface LockedOperation<Result> { Result run(String hash) throws IOException; }

    public static final class Image implements AutoCloseable {
        private final Metadata metadata;
        private final FileChannel channel;

        private Image(Metadata metadata, FileChannel channel) {
            this.metadata = metadata;
            this.channel = channel;
        }

        public Metadata metadata() { return metadata; }
        public FileChannel channel() { return channel; }

        public void verify() throws IOException {
            MessageDigest digest = digest("SHA-256");
            ByteBuffer buffer = ByteBuffer.allocate(65536);
            long position = 0;
            int count;
            while ((count = channel.read(buffer, position)) > 0) {
                position += count;
                buffer.flip();
                digest.update(buffer);
                buffer.clear();
            }
            if (position != metadata.bytes() || !HexFormat.of().formatHex(digest.digest()).equals(metadata.sha256())) {
                throw new IOException("Poster content integrity check failed");
            }
        }

        @Override
        public void close() throws IOException { channel.close(); }
    }

    @Autowired
    public FilePosterStore(@Value("${app.poster-files.directory:}") String directory, ObjectMapper mapper) throws IOException {
        this(configuredRoot(directory), mapper, Clock.systemUTC(), FilePosterStore::syncDirectory, phase -> { });
    }

    FilePosterStore(Path root, ObjectMapper mapper, Clock clock, DirectorySync directorySync, PublishHook hook) throws IOException {
        if (!root.isAbsolute() || root.normalize().getParent() == null) throw new IllegalArgumentException("Dedicated absolute poster directory is required");
        this.root = root.toAbsolutePath().normalize();
        this.mapper = mapper;
        this.clock = clock;
        this.directorySync = directorySync;
        this.hook = hook;
        initializeRoot(this.root);
        createDirectory(this.root.resolve("metadata"), false);
        createDirectory(this.root.resolve("pending"), false);
        createDirectory(this.root.resolve("locks"), false);
        createDirectory(this.root.resolve("blobs"), true);
        for (int stripe = 0; stripe < STRIPES; stripe++) {
            locks[stripe] = new ReentrantLock();
            Path path = lockPath(stripe);
            try (FileChannel ignored = privateChannel(path, false)) { }
        }
        directorySync.sync(this.root.resolve("metadata"));
        directorySync.sync(this.root.resolve("pending"));
        directorySync.sync(this.root.resolve("locks"));
        directorySync.sync(this.root.resolve("blobs"));
        directorySync.sync(this.root);
        directorySync.sync(this.root.getParent());
    }

    private static Path configuredRoot(String directory) {
        if (directory == null || directory.isBlank()) throw new IllegalArgumentException("File poster directory is required");
        return Path.of(directory);
    }

    public Metadata put(String key, byte[] bytes, String contentType) throws IOException {
        return put(key, new ByteArrayInputStream(bytes), bytes.length, contentType, null, clock.millis());
    }

    public Metadata put(String key, InputStream input, long expectedBytes, String contentType,
                        String etag, long modifiedMillis) throws IOException {
        return put(key, input, expectedBytes, contentType, etag, modifiedMillis, Map.of());
    }

    public Metadata put(String key, InputStream input, long expectedBytes, String contentType,
                        String etag, long modifiedMillis, Map<String, String> headers) throws IOException {
        Map<String, String> selectedHeaders = Map.copyOf(headers);
        return locked(key, hash -> putLocked(key, hash, input, expectedBytes, contentType, etag, modifiedMillis, selectedHeaders, null));
    }

    public Metadata putMirrored(String key, InputStream input, long expectedBytes, String contentType, OriginWriter origin) throws IOException {
        Objects.requireNonNull(origin, "Mirror origin is required");
        return locked(key, hash -> putLocked(key, hash, input, expectedBytes, contentType, null, clock.millis(), Map.of(), origin));
    }

    public Metadata importFrom(String key, OriginReader reader) throws IOException {
        return locked(key, hash -> {
            try (Source source = reader.open()) {
                Representation representation = source.representation();
                if (representation.etag() == null || representation.etag().isBlank()) throw new IOException("Poster origin omitted its ETag");
                return putLocked(key, hash, source.input(), source.bytes(), representation.contentType(), representation.etag(),
                        representation.modifiedMillis(), representation.headers(), null, true);
            }
        });
    }

    private <Result> Result locked(String key, LockedOperation<Result> operation) throws IOException {
        String hash = keyHash(key);
        int stripe = stripe(hash);
        locks[stripe].lock();
        try (FileChannel lockChannel = checkedLockChannel(stripe);
             FileLock ignored = lockChannel.lock()) {
            return operation.run(hash);
        } finally {
            locks[stripe].unlock();
        }
    }

    private Metadata putLocked(String key, String hash, InputStream input, long expectedBytes, String contentType,
                               String etag, long modifiedMillis, Map<String, String> headers, OriginWriter origin) throws IOException {
        return putLocked(key, hash, input, expectedBytes, contentType, etag, modifiedMillis, headers, origin, false);
    }

    private Metadata putLocked(String key, String hash, InputStream input, long expectedBytes, String contentType,
                               String etag, long modifiedMillis, Map<String, String> headers, OriginWriter origin, boolean reconciliation) throws IOException {
        validateHeaders(contentType, etag);
        validateObjectHeaders(headers);
        if (expectedBytes < 0 || modifiedMillis < 0) throw new IllegalArgumentException("Invalid poster metadata");
        Path pending = pendingPath(hash);
        if (origin == null && !reconciliation && Files.exists(pending, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Poster mirror requires reconciliation before file writes");
        Path directory = root.resolve("blobs").resolve(hash);
        boolean created = !Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
        createDirectory(directory, true);
        if (created) directorySync.sync(root.resolve("blobs"));
        Path metadataPath = metadataPath(hash);
        Metadata previous = readMetadataIfPresent(metadataPath, key);
        String blob = UUID.randomUUID().toString().replace("-", "") + ".blob";
        Path destination = directory.resolve(blob);
        Path temporary = directory.resolve("." + blob + ".tmp");
        boolean metadataAttempted = false;
        try {
            MessageDigest sha256 = digest("SHA-256");
            MessageDigest md5 = digest("MD5");
            long count = 0;
            byte[] buffer = new byte[65536];
            try (FileChannel output = privateChannel(temporary, true)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (read == 0) continue;
                    count = Math.addExact(count, read);
                    if (count > expectedBytes) throw new IOException("Poster length exceeds declared size");
                    sha256.update(buffer, 0, read);
                    md5.update(buffer, 0, read);
                    ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, read);
                    while (chunk.hasRemaining()) output.write(chunk);
                }
                if (count != expectedBytes) throw new IOException("Poster length differs from declared size");
                output.force(true);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            publicFile(destination);
            Files.setLastModifiedTime(destination, FileTime.fromMillis(modifiedMillis));
            try (FileChannel data = FileChannel.open(destination, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                data.force(true);
            }
            directorySync.sync(directory);
            hook.reached(Phase.BLOB_DURABLE);
            String selectedEtag = etag == null ? HexFormat.of().formatHex(md5.digest()) : etag;
            Metadata metadata = new Metadata(key, blob, count, HexFormat.of().formatHex(sha256.digest()),
                    contentType, selectedEtag, modifiedMillis, headers);
            if (origin != null) {
                publishMetadata(pending, metadata);
                Representation representation = origin.write(destination, metadata);
                metadata = new Metadata(key, blob, count, metadata.sha256(), representation.contentType(), representation.etag(),
                        representation.modifiedMillis(), representation.headers());
                validateMetadata(metadata, key);
                Files.setLastModifiedTime(destination, FileTime.fromMillis(metadata.modifiedMillis()));
                try (FileChannel data = FileChannel.open(destination, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { data.force(true); }
                directorySync.sync(directory);
            }
            metadataAttempted = true;
            publishMetadata(metadataPath, metadata);
            hook.reached(Phase.METADATA_DURABLE);
            if (origin != null || reconciliation) {
                Files.deleteIfExists(pending);
                directorySync.sync(pending.getParent());
            }
            if (previous != null && !previous.blob().equals(blob)) {
                try { Files.deleteIfExists(directory.resolve(previous.blob())); }
                catch (IOException deferredCleanup) {
                    log.warn("Poster previous blob cleanup deferred: type={}", deferredCleanup.getClass().getSimpleName());
                }
            }
            return metadata;
        } finally {
            Files.deleteIfExists(temporary);
            if (!metadataAttempted) Files.deleteIfExists(destination);
        }
    }

    public Image open(String key) throws IOException {
        return locked(key, hash -> {
            if (Files.exists(pendingPath(hash), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Poster mirror requires reconciliation before file reads");
            Path metadataPath = metadataPath(hash);
            if (!Files.exists(metadataPath, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("Poster not found");
            try {
                Metadata metadata = readMetadata(metadataPath, key);
                Path directory = root.resolve("blobs").resolve(hash);
                requireDirectory(directory);
                Path blob = directory.resolve(metadata.blob());
                FileChannel channel = FileChannel.open(blob, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                if (channel.size() != metadata.bytes()) {
                    channel.close();
                    throw new IOException("Poster content length is invalid");
                }
                return new Image(metadata, channel);
            } catch (NoSuchFileException corruptedStore) {
                throw new IOException("Poster store files are unavailable", corruptedStore);
            }
        });
    }

    public boolean exists(String key) throws IOException {
        try (Image image = open(key)) { return true; }
        catch (NoSuchFileException absent) { return false; }
    }

    public String blobLocation(Metadata metadata) {
        validateMetadata(metadata, metadata.key());
        return keyHash(metadata.key()) + "/" + metadata.blob();
    }

    private Metadata readMetadataIfPresent(Path path, String key) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        return readMetadata(path, key);
    }

    private Metadata readMetadata(Path path, String key) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Poster metadata must not be a symbolic link");
        byte[] data;
        try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            data = input.readNBytes(MAX_METADATA_BYTES + 1);
        }
        if (data.length > MAX_METADATA_BYTES) throw new IOException("Poster metadata exceeds size limit");
        Metadata metadata = mapper.readValue(data, Metadata.class);
        try { validateMetadata(metadata, key); }
        catch (IllegalArgumentException invalid) { throw new IOException("Poster metadata is invalid", invalid); }
        return metadata;
    }

    private void publishMetadata(Path path, Metadata metadata) throws IOException {
        byte[] content = mapper.writeValueAsBytes(metadata);
        if (content.length > MAX_METADATA_BYTES) throw new IOException("Poster metadata exceeds size limit");
        Path temporary = path.resolveSibling("." + path.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel output = privateChannel(temporary, true)) {
                ByteBuffer bytes = ByteBuffer.wrap(content);
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            directorySync.sync(path.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void validateMetadata(Metadata metadata, String key) {
        if (metadata == null || !Objects.equals(metadata.key(), key) || metadata.bytes() < 0 || metadata.modifiedMillis() < 0
                || metadata.blob() == null || !metadata.blob().matches("[0-9a-f]{32}\\.blob")
                || metadata.sha256() == null || !metadata.sha256().matches("[0-9a-f]{64}")
                || metadata.etag() == null || metadata.etag().isBlank()) {
            throw new IllegalArgumentException("Invalid poster metadata");
        }
        validateHeaders(metadata.contentType(), metadata.etag());
        validateObjectHeaders(metadata.headers());
    }

    private static void validateHeaders(String contentType, String etag) {
        if (contentType == null || contentType.isBlank() || contentType.length() > 255 || contentType.indexOf('\r') >= 0 || contentType.indexOf('\n') >= 0
                || etag != null && (etag.isBlank() || etag.length() > 255 || etag.chars().anyMatch(value -> value < 32 || value == 127 || value == '"'))) {
            throw new IllegalArgumentException("Invalid poster response headers");
        }
    }

    private static void validateObjectHeaders(Map<String, String> headers) {
        if (headers == null) throw new IllegalArgumentException("Poster object headers must be provided");
        for (var entry : headers.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().matches("(?i)(cache-control|content-disposition|content-encoding|content-language|expires|x-amz-meta-[!#$%&'*+.^_`|~0-9a-z-]+)")
                    || entry.getKey().length() > 128 || entry.getValue() == null || entry.getValue().length() > 8192
                    || entry.getValue().indexOf('\r') >= 0 || entry.getValue().indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Invalid poster object header");
            }
        }
    }

    private Path metadataPath(String hash) { return root.resolve("metadata").resolve(hash + ".json"); }
    private Path pendingPath(String hash) { return root.resolve("pending").resolve(hash + ".json"); }
    private Path lockPath(int stripe) { return root.resolve("locks").resolve(Integer.toString(stripe) + ".lock"); }
    private static int stripe(String hash) { return Integer.parseInt(hash.substring(62), 16) & (STRIPES - 1); }

    static String keyHash(String key) {
        if (key == null || key.isEmpty() || key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1024)
            throw new IllegalArgumentException("Invalid poster object key");
        return HexFormat.of().formatHex(digest("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }

    private static FileChannel privateChannel(Path path, boolean fresh) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Poster files must not be symbolic links");
        var options = fresh ? java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                : java.util.Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        if (Files.getFileAttributeView(path.getParent(), PosixFileAttributeView.class) != null) {
            return FileChannel.open(path, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        return FileChannel.open(path, options);
    }

    private FileChannel checkedLockChannel(int stripe) throws IOException {
        requireDirectory(root);
        requireDirectory(root.resolve("metadata"));
        requireDirectory(root.resolve("pending"));
        requireDirectory(root.resolve("blobs"));
        requireDirectory(root.resolve("locks"));
        try { return FileChannel.open(lockPath(stripe), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missingLock) { throw new IOException("Poster lock file is unavailable", missingLock); }
    }

    private static void requireDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Poster directory is unavailable or unsafe");
    }

    private static void createDirectory(Path path, boolean publicRead) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Poster directories must not be symbolic links");
        Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid poster directory");
        if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null)
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(publicRead ? "rwxr-xr-x" : "rwx------"));
    }

    private static void initializeRoot(Path root) throws IOException {
        if (!Files.isDirectory(root.getParent(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Poster root parent must already exist");
        for (Path component = root; component != null; component = component.getParent()) {
            if (Files.isSymbolicLink(component)) throw new IOException("Poster root must not traverse symbolic links");
        }
        Path marker = root.resolve(".gying-poster-files-v1");
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid poster root");
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                try (var entries = Files.list(root)) {
                    if (entries.findAny().isPresent()) throw new IOException("Poster root is not an empty dedicated directory");
                }
            } else if (Files.isSymbolicLink(marker) || Files.size(marker) != 3 || !Files.readString(marker).equals("v1\n")) {
                throw new IOException("Poster root ownership marker is invalid");
            }
        }
        createDirectory(root, false);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            try (FileChannel channel = privateChannel(marker, true)) {
                ByteBuffer bytes = ByteBuffer.wrap(new byte[]{'v', '1', '\n'});
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
        }
    }

    private static void publicFile(Path path) throws IOException {
        if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null)
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
    }
}
