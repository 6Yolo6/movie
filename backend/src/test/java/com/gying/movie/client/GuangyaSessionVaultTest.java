package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.GuangyaProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuangyaSessionVaultTest {
    @TempDir Path temporary;
    final ObjectMapper mapper = new ObjectMapper();
    GuangyaProperties properties() {
        var p = new GuangyaProperties();
        p.setSessionStatePath(temporary.resolve("private/session.enc").toString());
        p.setSessionKeyPath(temporary.resolve("private/session.key").toString());
        p.setExpectedAccountId("mock-account"); return p;
    }
    GuangyaSessionVault.Session session(String access) {
        long now = Instant.now().getEpochSecond();
        return new GuangyaSessionVault.Session("mock-account", "mock-client", "mock-device", access,
                "mock-refresh", now + 3600, now, Map.of("x-client-id", "mock-client", "x-device-sign", "mock-sign"));
    }
    @Test void absentReadDoesNotCreateCredentialState() {
        var vault = new GuangyaSessionVault(properties(), mapper);
        assertNull(vault.read()); assertFalse(vault.metadata().configured());
        assertFalse(Files.exists(temporary.resolve("private")));
    }
    @Test void encryptedRoundTripNeverStoresOrPrintsPlainTokens() throws Exception {
        var p = properties(); var vault = new GuangyaSessionVault(p, mapper); vault.save(session("mock-access"));
        assertEquals("mock-access", vault.read().accessToken());
        assertEquals("mock-device", vault.read().deviceId());
        String persisted = Files.readString(Path.of(p.getSessionStatePath()));
        assertFalse(persisted.contains("mock-access")); assertFalse(persisted.contains("mock-refresh"));
        assertFalse(persisted.contains("mock-sign")); assertFalse(vault.read().toString().contains("mock-access"));
        assertTrue(vault.metadata().refreshAvailable());
    }
    @Test void sameBindingRefreshPersistsNewTokenAtomically() {
        var vault = new GuangyaSessionVault(properties(), mapper); vault.save(session("mock-access"));
        vault.save(session("mock-access-updated")); assertEquals("mock-access-updated", vault.read().accessToken());
    }
    @Test void accountClientAndDeviceReplacementPreserveCurrentCiphertext() throws Exception {
        var p = properties(); var vault = new GuangyaSessionVault(p, mapper); var first = session("mock-access"); vault.save(first);
        byte[] original = Files.readAllBytes(Path.of(p.getSessionStatePath()));
        for (var changed : new GuangyaSessionVault.Session[]{
                new GuangyaSessionVault.Session("another-account", first.clientId(), first.deviceId(), "mock-other", first.refreshToken(), first.expiresAt(), first.importedAt(), Map.of()),
                new GuangyaSessionVault.Session(first.uid(), "another-client", first.deviceId(), "mock-other", first.refreshToken(), first.expiresAt(), first.importedAt(), Map.of()),
                new GuangyaSessionVault.Session(first.uid(), first.clientId(), "another-device", "mock-other", first.refreshToken(), first.expiresAt(), first.importedAt(), Map.of())}) {
            assertThrows(IllegalStateException.class, () -> vault.save(changed));
            assertArrayEquals(original, Files.readAllBytes(Path.of(p.getSessionStatePath())));
        }
    }
    @Test void corruptCiphertextHasNoCredentialBearingCause() throws Exception {
        var p = properties(); var vault = new GuangyaSessionVault(p, mapper); vault.save(session("mock-access"));
        ObjectNode envelope = (ObjectNode)mapper.readTree(Files.readString(Path.of(p.getSessionStatePath())));
        envelope.put("ciphertext", "mock-invalid-ciphertext"); Files.writeString(Path.of(p.getSessionStatePath()), envelope.toString());
        var error = assertThrows(IllegalStateException.class, vault::read);
        assertEquals("Guangya session storage is unavailable or invalid", error.getMessage()); assertNull(error.getCause());
    }
    @Test void missingKeyNeverRekeysExistingCredentialState() throws Exception {
        var p = properties(); var vault = new GuangyaSessionVault(p, mapper); vault.save(session("mock-access"));
        Files.delete(Path.of(p.getSessionKeyPath()));
        assertThrows(IllegalStateException.class, () -> vault.save(session("mock-new")));
        assertFalse(Files.exists(Path.of(p.getSessionKeyPath())));
    }
    @Test void credentialHeadersAndTokensRejectInjectionOrUnapprovedHeaders() {
        var vault = new GuangyaSessionVault(properties(), mapper); var first = session("mock-access");
        for (var headers : java.util.List.of(Map.of("Cookie", "mock-cookie"), Map.of("Authorization", "mock-auth"),
                Map.of("x-client-id", "wrong-client"), Map.of("x-device-sign", "mock\r\nHeader"))) {
            var bad = new GuangyaSessionVault.Session(first.uid(), first.clientId(), first.deviceId(), first.accessToken(),
                    first.refreshToken(), first.expiresAt(), first.importedAt(), headers);
            assertThrows(IllegalStateException.class, () -> vault.save(bad));
        }
        var badToken = new GuangyaSessionVault.Session(first.uid(), first.clientId(), first.deviceId(), "mock\r\nToken",
                first.refreshToken(), first.expiresAt(), first.importedAt(), Map.of());
        assertThrows(IllegalStateException.class, () -> vault.save(badToken));
        assertFalse(Files.exists(temporary.resolve("private")));
    }
    @Test void mismatchedParentsFailBeforeStorageCreation() {
        var p = properties(); p.setSessionKeyPath(temporary.resolve("another/session.key").toString());
        var vault = new GuangyaSessionVault(p, mapper);
        assertThrows(IllegalStateException.class, () -> vault.save(session("mock-access")));
        assertFalse(Files.exists(temporary.resolve("private")));
    }
}
