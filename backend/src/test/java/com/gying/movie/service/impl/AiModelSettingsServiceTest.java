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

    @Test void fallbackSecretsAreIndependentEncryptedAndPreservedByStableIdentity() throws Exception {
        try (var service = service()) {
            var input = request("directory", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            var sites = ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks");
            sites.addObject().put("id", "backup-one").put("label", "备用一").put("baseUrl", "https://backup.example/v1")
                    .put("enabled", true).put("apiKey", "backup-secret");
            var view = service.save(input);
            assertFalse(view.toString().contains("backup-secret"));
            assertTrue(view.path("profiles").path("directory").path("fallbacks").get(0).path("apiKeyConfigured").asBoolean());
            assertEquals("backup-secret", service.directory().getFallbacks().get(0).getApiKey());
            ((com.fasterxml.jackson.databind.node.ObjectNode) sites.get(0)).put("apiKey", "");
            input.put("version", 1);
            service.save(input);
            assertEquals("backup-secret", service.directory().getFallbacks().get(0).getApiKey());
            ((com.fasterxml.jackson.databind.node.ObjectNode) sites.get(0)).put("baseUrl", "https://replacement.example/v1");
            input.put("version", 2);
            service.save(input);
            assertEquals("", service.directory().getFallbacks().get(0).getApiKey());
            assertFalse(new String(Files.readAllBytes(temp.resolve("state.models")), java.nio.charset.StandardCharsets.ISO_8859_1).contains("backup-secret"));
        }
        try (var restored = service()) {
            assertEquals("https://replacement.example/v1", restored.directory().getFallbacks().get(0).getBaseUrl());
        }
    }

    @Test void routesRemainSeparateFromLegacyProfilesAndReachAuthenticatedBridge() throws Exception {
        try (var service = service()) {
            var input = request("chat", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).put("apiFormat", "RESPONSES");
            ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks")
                    .addObject().put("id", "backup").put("label", "备用").put("enabled", true)
                    .put("baseUrl", "https://backup.example/v1").put("apiKey", "bridge-only-key");
            service.save(input);
            var bridge = service.bridge(mapper.createObjectNode());
            assertEquals("bridge-only-key", bridge.path("profiles").path("chat").path("fallbacks").get(0).path("apiKey").asText());
            assertFalse(service.view().toString().contains("bridge-only-key"));
            service.save(request("chat", 1, "OPENAI", "https://primary.example/v1").put("externalConsent", true));
            assertEquals(1, service.view().path("profiles").path("chat").path("fallbacks").size());
        }
        try (var vault = new com.gying.movie.utils.EncryptedAiState(mapper, temp.resolve("state.models").toString(), temp.resolve("key").toString())) {
            var saved = vault.read();
            assertFalse(saved.path("profiles").path("chat").has("fallbacks"));
            assertFalse(saved.path("profiles").path("chat").has("apiFormat"));
            assertEquals("RESPONSES", saved.path("apiFormats").path("chat").asText());
            assertEquals("ai-model-settings-v1", saved.path("kind").asText());
        }
    }

    @Test void rejectsTooManyDuplicateInsecureAndEmbeddingFallbacks() throws Exception {
        try (var service = service()) {
            for (String address : java.util.List.of("http://remote.example/v1", "https://primary.example/v1", "https://user@backup.example/v1")) {
                var input = request("chat", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
                ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks").addObject()
                        .put("id", "backup").put("label", "备用").put("enabled", true).put("baseUrl", address);
                assertThrows(ResponseStatusException.class, () -> service.save(input));
            }
            var embedding = request("embedding", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) embedding.path("profile")).put("revision", "pinned-v1")
                    .putArray("fallbacks").addObject().put("id", "backup").put("label", "备用").put("enabled", true)
                    .put("baseUrl", "https://backup.example/v1");
            assertThrows(ResponseStatusException.class, () -> service.save(embedding));
            var excessive = request("chat", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            var sites = ((com.fasterxml.jackson.databind.node.ObjectNode) excessive.path("profile")).putArray("fallbacks");
            for (int index = 0; index < 4; index++) sites.addObject().put("id", "backup-" + index).put("label", "备用")
                    .put("enabled", true).put("baseUrl", "https://backup" + index + ".example/v1");
            assertThrows(ResponseStatusException.class, () -> service.save(excessive));
            assertEquals(0, service.view().path("version").asInt());
        }
    }

    @Test void changingPrimaryAddressNeverCarriesOldSecretToTheNewSite() throws Exception {
        try (var service = service()) {
            var first = request("directory", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) first.path("profile")).put("apiKey", "primary-secret");
            service.save(first);
            service.save(request("directory", 1, "OPENAI", "https://replacement.example/v1").put("externalConsent", true));
            assertEquals("", service.directory().getApiKey());
        }
    }

    @Test void independentFallbackModelsPersistWithoutChangingLegacyRouteStructure() throws Exception {
        try (var service = service()) {
            var input = request("directory", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            var sites = ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks");
            sites.addObject().put("id", "backup-one").put("label", "备用一").put("enabled", true)
                    .put("baseUrl", "https://backup.example/v1").put("model", "vendor/backup-model").put("apiKey", "backup-secret");
            sites.addObject().put("id", "backup-two").put("label", "备用二").put("enabled", true)
                    .put("baseUrl", "https://other.example/v1");
            assertEquals("vendor/backup-model", service.save(input).path("profiles").path("directory").path("fallbacks").get(0).path("model").asText());
            assertEquals("", service.directory().getFallbacks().get(1).getModel());
            ((com.fasterxml.jackson.databind.node.ObjectNode) sites.get(0)).remove("model");
            input.put("version", 1);
            service.save(input);
            assertEquals("vendor/backup-model", service.directory().getFallbacks().get(0).getModel());
            var first = sites.remove(0);
            sites.add(first);
            input.put("version", 2);
            service.save(input);
            assertEquals("vendor/backup-model", service.directory().getFallbacks().get(1).getModel());
            assertEquals("backup-secret", service.directory().getFallbacks().get(1).getApiKey());
        }
        try (var vault = new com.gying.movie.utils.EncryptedAiState(mapper, temp.resolve("state.models").toString(), temp.resolve("key").toString())) {
            var saved = vault.read();
            assertFalse(saved.path("routes").path("directory").get(1).has("model"));
            assertEquals("vendor/backup-model", saved.path("routeModels").path("directory").path("backup-one").asText());
        }
        try (var restored = service()) {
            assertEquals("vendor/backup-model", restored.directory().getFallbacks().get(1).getModel());
            var input = request("directory", 3, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks").addObject()
                    .put("id", "backup-one").put("label", "备用一").put("enabled", true)
                    .put("baseUrl", "https://backup.example/v1").put("model", "");
            restored.save(input);
            assertEquals("", restored.directory().getFallbacks().get(0).getModel());
        }
    }

    @Test void bridgeIncludesIndependentModelAndInvalidModelCannotChangeVersion() throws Exception {
        try (var service = service()) {
            var input = request("chat", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            var site = ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile")).putArray("fallbacks").addObject()
                    .put("id", "backup").put("label", "备用").put("enabled", true)
                    .put("baseUrl", "https://backup.example/v1").put("model", "backup-model");
            service.save(input);
            assertEquals("backup-model", service.bridge(mapper.createObjectNode()).path("profiles").path("chat").path("fallbacks").get(0).path("model").asText());
            input.put("version", 1);
            for (var model : java.util.List.of(mapper.getNodeFactory().textNode("invalid model"), mapper.getNodeFactory().numberNode(12))) {
                site.set("model", model);
                assertThrows(ResponseStatusException.class, () -> service.save(input));
                assertEquals(1, service.view().path("version").asInt());
            }
        }
    }

    @Test void testSelectsOnlySavedSitesWithTheirOwnKeysModelsAndFormatWithoutPersisting() throws Exception {
        try (var service = service()) {
            var input = request("research", 0, "OPENAI", "https://primary.example/v1").put("externalConsent", true);
            var profile = (com.fasterxml.jackson.databind.node.ObjectNode) input.path("profile");
            profile.put("apiKey", "primary-secret").put("apiFormat", "CHAT_COMPLETIONS");
            var sites = profile.putArray("fallbacks");
            sites.addObject().put("id", "backup-one").put("label", "备用一").put("enabled", false)
                    .put("baseUrl", "https://backup.example/v1").put("model", "backup/model")
                    .put("apiFormat", "RESPONSES").put("apiKey", "backup-secret");
            sites.addObject().put("id", "backup-two").put("label", "备用二").put("enabled", true)
                    .put("baseUrl", "https://other.example/v1");
            var view = service.save(input); byte[] before = Files.readAllBytes(temp.resolve("state.models"));
            var test = mapper.createObjectNode().put("role", "research").put("version", 1).put("externalConsent", true);
            var primary = service.testConfiguration(test);
            assertEquals("primary-secret", primary.path("apiKey").asText());
            assertEquals("CHAT_COMPLETIONS", primary.path("apiFormat").asText());
            var backup = service.testConfiguration(test.put("siteId", "backup-one"));
            assertEquals("backup-secret", backup.path("apiKey").asText()); assertEquals("backup/model", backup.path("model").asText());
            assertEquals("RESPONSES", backup.path("apiFormat").asText()); assertEquals("", backup.path("apiKeyFile").asText());
            assertEquals("fixture-model", service.testConfiguration(test.put("siteId", "backup-two")).path("model").asText());
            assertEquals(view, service.view()); assertArrayEquals(before, Files.readAllBytes(temp.resolve("state.models")));
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.testConfiguration(test.put("version", 0))).getStatusCode().value());
            test.put("version", 1).put("siteId", "unknown"); assertThrows(ResponseStatusException.class, () -> service.testConfiguration(test));
            test.put("siteId", "backup-one").put("externalConsent", false); assertThrows(ResponseStatusException.class, () -> service.testConfiguration(test));
            test.put("externalConsent", true).put("baseUrl", "https://injected.example"); assertThrows(ResponseStatusException.class, () -> service.testConfiguration(test));
            assertArrayEquals(before, Files.readAllBytes(temp.resolve("state.models")));
        }
    }

    @Test void testsRejectUnknownFieldsWrongTypesAndEmbeddingFallbacks() throws Exception {
        try (var service = service()) {
            var input = mapper.createObjectNode().put("role", "embedding").put("version", 0).put("siteId", "backup");
            assertThrows(ResponseStatusException.class, () -> service.testConfiguration(input));
            input.remove("siteId"); input.put("prompt", "arbitrary external content");
            assertThrows(ResponseStatusException.class, () -> service.testConfiguration(input));
            input.remove("prompt"); input.put("version", "0"); assertThrows(ResponseStatusException.class, () -> service.testConfiguration(input));
            input.set("version", mapper.getNodeFactory().numberNode(new java.math.BigInteger("18446744073709551616")));
            assertThrows(ResponseStatusException.class, () -> service.testConfiguration(input));
            input.put("version", 0).put("externalConsent", "true"); assertThrows(ResponseStatusException.class, () -> service.testConfiguration(input));
            assertThrows(ResponseStatusException.class, () -> service.testConfiguration(null));
        }
    }
}
