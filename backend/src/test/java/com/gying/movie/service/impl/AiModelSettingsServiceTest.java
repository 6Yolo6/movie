package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class AiModelSettingsServiceTest {
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();
    private AiModelSettingsService service() throws Exception {
        Path key = temp.resolve("key");
        if (!Files.exists(key)) Files.write(key, new byte[32]);
        return new AiModelSettingsService(mapper, new ResourceHubProperties(), temp.resolve("state").toString(), key.toString());
    }
    private com.fasterxml.jackson.databind.node.ObjectNode request(String role, long version, String provider, String base) {
        var request = mapper.createObjectNode().put("role", role).put("version", version);
        request.putObject("profile").put("provider", provider).put("baseUrl", base).put("model", "fixture-model")
                .put("structuredMode", "JSON_SCHEMA");
        return request;
    }
    @Test void encryptedPersistenceDoesNotExposeKeysAndBlankRetainsThem() throws Exception {
        try (var service = service()) {
            var request = request("directory", 0, "OPENAI", "https://api.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) request.path("profile")).put("apiKey", "fixture-private-key");
            assertFalse(service.save(request).toString().contains("fixture-private-key"));
            assertEquals("fixture-private-key", service.directory().getApiKey());
            assertFalse(new String(Files.readAllBytes(temp.resolve("state.models")), java.nio.charset.StandardCharsets.ISO_8859_1).contains("fixture-private-key"));
            var blank = request("directory", 1, "OPENAI", "https://api.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) blank.path("profile")).put("apiKey", "");
            service.save(blank);
            assertEquals("fixture-private-key", service.directory().getApiKey());
        }
        var restored = service();
        try {
            assertEquals(2, restored.view().path("version").asInt());
            assertEquals("fixture-private-key", restored.directory().getApiKey());
            var clear = request("directory", 2, "OLLAMA", "http://host.docker.internal:21434");
            ((com.fasterxml.jackson.databind.node.ObjectNode) clear.path("profile")).put("clearApiKey", true);
            restored.save(clear);
            assertFalse(restored.view().path("profiles").path("directory").path("apiKeyConfigured").asBoolean());
        } finally { restored.close(); }
    }
    @Test void externalConsentRevisionAndOptimisticVersionAreRequired() throws Exception {
        var service = service();
        try {
            assertThrows(ResponseStatusException.class, () -> service.save(request("chat", 0, "OPENAI", "https://api.example/v1")));
            assertThrows(ResponseStatusException.class, () -> service.save(request("chat", 0, "OPENAI", "http://api.example/v1").put("externalConsent", true)));
            assertThrows(ResponseStatusException.class, () -> service.save(request("chat", 0, "OPENAI", "https://user@api.example/v1").put("externalConsent", true)));
            assertThrows(ResponseStatusException.class, () -> service.save(request("embedding", 0, "OPENAI", "https://api.example/v1").put("externalConsent", true)));
            service.save(request("chat", 0, "OLLAMA", "http://127.0.0.1:21434"));
            assertFalse(service.view().path("agentSynchronized").asBoolean());
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.save(request("research", 0, "OLLAMA", "http://127.0.0.1:21434"))).getStatusCode().value());
            assertFalse(service.bridge(mapper.createObjectNode()).path("profiles").has("embedding"));
            service.bridge(mapper.createObjectNode().put("appliedVersion", 1));
            assertEquals(1, service.view().path("agentAppliedVersion").asInt());
            assertTrue(service.view().path("agentSynchronized").asBoolean());
        } finally { service.close(); }
    }
    @Test void missingPrivateStorageCannotSaveAndKeepsLocalDefaults() {
        var service = new AiModelSettingsService(mapper, new ResourceHubProperties(), "", "");
        assertEquals("OLLAMA", service.directory().getProvider());
        assertThrows(ResponseStatusException.class, () -> service.save(request("chat", 0, "OLLAMA", "http://127.0.0.1:21434")));
    }
}
