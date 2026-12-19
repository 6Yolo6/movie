package com.gying.movie.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.util.PrivateFileWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** One isolated encrypted session. Same-account refresh never changes client/device binding. */
@Component
public class GuangyaSessionVault {
    private static final int MAX_BYTES = 128 * 1024;
    private static final byte[] AAD = "gying-guangya-session/v1".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> ACCOUNT_HEADERS = Set.of("x-client-id", "x-device-id", "x-device-sign",
            "x-sdk-version", "x-protocol-version", "x-client-version");
    private final GuangyaProperties properties;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();

    public GuangyaSessionVault(GuangyaProperties properties, ObjectMapper mapper) {
        this.properties = properties; this.mapper = mapper;
    }

    public record Session(String uid, String clientId, String deviceId, String accessToken,
            String refreshToken, long expiresAt, long importedAt, Map<String, String> accountHeaders) {
        public Session { accountHeaders = accountHeaders == null ? Map.of() : Map.copyOf(accountHeaders); }
        @Override public String toString() { return "GuangyaSession[redacted]"; }
    }
    public record Metadata(boolean configured, boolean refreshAvailable, long expiresAt, long importedAt) { }
    private record Envelope(int version, String nonce, String ciphertext) {
        @Override public String toString() { return "GuangyaEncryptedEnvelope[redacted]"; }
    }

    public synchronized Session read() {
        try {
            Path state = statePath(); Path key = keyPath();
            BaiduSessionVault.checkPaths(state, key);
            if (!Files.exists(state, LinkOption.NOFOLLOW_LINKS)) return null;
            if (!Files.exists(key, LinkOption.NOFOLLOW_LINKS)) throw storageError();
            if (Files.size(state) > MAX_BYTES) throw storageError();
            byte[] raw = BaiduSessionVault.boundedRead(state);
            if (raw.length > MAX_BYTES) throw storageError();
            Envelope envelope = mapper.readValue(raw, Envelope.class);
            if (envelope.version() != 1) throw storageError();
            byte[] nonce = Base64.getDecoder().decode(envelope.nonce());
            byte[] encrypted = Base64.getDecoder().decode(envelope.ciphertext());
            if (nonce.length != 12 || encrypted.length < 16 || encrypted.length > MAX_BYTES) throw storageError();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(BaiduSessionVault.readKey(key), "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD(AAD);
            return validate(mapper.readValue(cipher.doFinal(encrypted), Session.class));
        } catch (Exception ignored) { throw storageError(); }
    }

    public synchronized Metadata metadata() {
        Session session = read();
        return session == null ? new Metadata(false, false, 0, 0)
                : new Metadata(true, session.refreshToken() != null, session.expiresAt(), session.importedAt());
    }

    public synchronized void save(Session proposed) {
        Session session = validate(proposed);
        Session old = read();
        if (old != null && (!old.uid().equals(session.uid()) || !old.clientId().equals(session.clientId())
                || !old.deviceId().equals(session.deviceId()))) {
            throw new IllegalStateException("Guangya account, client or device replacement is not allowed");
        }
        try {
            Path state = statePath(); Path key = keyPath();
            BaiduSessionVault.checkPaths(state, key);
            BaiduSessionVault.privateDirectory(state.getParent());
            BaiduSessionVault.checkPaths(state, key);
            byte[] bytes;
            if (Files.exists(key, LinkOption.NOFOLLOW_LINKS)) bytes = BaiduSessionVault.readKey(key);
            else {
                if (Files.exists(state, LinkOption.NOFOLLOW_LINKS)) throw storageError();
                bytes = new byte[32]; random.nextBytes(bytes);
                PrivateFileWriter.writeUtf8(key, Base64.getEncoder().encodeToString(bytes));
            }
            byte[] nonce = new byte[12]; random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(bytes, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(AAD);
            byte[] encrypted = cipher.doFinal(mapper.writeValueAsBytes(session));
            String encoded = mapper.writeValueAsString(new Envelope(1,
                    Base64.getEncoder().encodeToString(nonce), Base64.getEncoder().encodeToString(encrypted)));
            if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw storageError();
            BaiduSessionVault.checkPaths(state, key);
            PrivateFileWriter.writeUtf8(state, encoded);
        } catch (Exception ignored) { throw storageError(); }
    }

    private Session validate(Session value) {
        if (value == null || !identity(value.uid()) || !identity(value.clientId())
                || !opaque(value.deviceId(), 1024) || !opaque(value.accessToken(), 32768)
                || value.refreshToken() != null && !opaque(value.refreshToken(), 32768)
                || value.expiresAt() <= 0 || value.importedAt() <= 0
                || value.importedAt() > Instant.now().getEpochSecond() + 60) throw storageError();
        String expected = properties.getExpectedAccountId();
        if (expected != null && !expected.isBlank() && !expected.equals(value.uid())) throw storageError();
        Map<String, String> headers = new LinkedHashMap<>();
        if (value.accountHeaders().size() > ACCOUNT_HEADERS.size()) throw storageError();
        for (Map.Entry<String, String> entry : value.accountHeaders().entrySet()) {
            if (!ACCOUNT_HEADERS.contains(entry.getKey()) || !opaque(entry.getValue(), 2048)) throw storageError();
            headers.put(entry.getKey(), entry.getValue());
        }
        if (headers.containsKey("x-client-id") && !headers.get("x-client-id").equals(value.clientId())) throw storageError();
        return new Session(value.uid(), value.clientId(), value.deviceId(), value.accessToken(),
                value.refreshToken(), value.expiresAt(), value.importedAt(), headers);
    }

    private static boolean identity(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,200}"); }
    private static boolean opaque(String value, int max) {
        return value != null && !value.isEmpty() && value.length() <= max
                && value.chars().noneMatch(c -> c <= 32 || c >= 127);
    }
    private Path statePath() { return Path.of(properties.getSessionStatePath()).toAbsolutePath().normalize(); }
    private Path keyPath() { return Path.of(properties.getSessionKeyPath()).toAbsolutePath().normalize(); }
    private static IllegalStateException storageError() {
        return new IllegalStateException("Guangya session storage is unavailable or invalid");
    }
}
