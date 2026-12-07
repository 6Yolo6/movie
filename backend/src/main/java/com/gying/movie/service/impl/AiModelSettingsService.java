package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.utils.EncryptedAiState;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Instant;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AiModelSettingsService implements AutoCloseable {
    private static final Set<String> ROLES = Set.of("directory", "chat", "research", "embedding");
    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "host.docker.internal");
    private final ObjectMapper mapper;
    private final ResourceHubProperties properties;
    private final EncryptedAiState vault;
    private ObjectNode saved;
    private long appliedVersion;
    private Instant appliedAt;

    public AiModelSettingsService(ObjectMapper mapper, ResourceHubProperties properties,
            @Value("${APP_AI_STATE_FILE:}") String filename, @Value("${APP_AI_STATE_KEY_FILE:}") String keyFile) {
        this.mapper = mapper;
        this.properties = properties;
        vault = filename.isBlank() || keyFile.isBlank() ? null : new EncryptedAiState(mapper, filename + ".models", keyFile);
        saved = mapper.createObjectNode().put("kind", "ai-model-settings-v1").put("version", 0);
        saved.putObject("profiles");
        if (vault != null) {
            JsonNode document = vault.read();
            if (!document.isEmpty()) {
                if (!"ai-model-settings-v1".equals(document.path("kind").asText())
                        || !document.path("profiles").isObject() || document.path("version").asLong(-1) < 1) {
                    vault.close();
                    throw new IllegalStateException("Invalid model settings state");
                }
                saved = (ObjectNode) document;
            }
        }
    }

    private ObjectNode defaults(String role) {
        if ("directory".equals(role)) return mapper.valueToTree(properties.getQuark().getDirectoryAi());
        String model = switch (role) {
            case "chat" -> "qwen3:1.7b";
            case "research" -> "qwen3:4b-instruct-2507-q4_K_M";
            default -> "bge-m3";
        };
        return mapper.createObjectNode().put("enabled", true).put("provider", "OLLAMA")
                .put("baseUrl", "http://127.0.0.1:21434").put("model", model).put("apiKey", "")
                .put("apiKeyFile", "").put("structuredMode", "JSON_SCHEMA").put("revision", "");
    }

    private ObjectNode profile(String role) {
        JsonNode profile = saved.path("profiles").path(role);
        return profile.isObject() ? (ObjectNode) profile.deepCopy() : defaults(role);
    }

    public synchronized ResourceHubProperties.DirectoryAi directory() {
        ObjectNode directory = profile("directory");
        directory.remove("revision");
        return mapper.convertValue(directory, ResourceHubProperties.DirectoryAi.class);
    }

    public synchronized ObjectNode view() {
        ObjectNode result = mapper.createObjectNode().put("version", saved.path("version").asLong())
                .put("persistent", vault != null).put("agentAppliedVersion", appliedVersion)
                .put("agentSynchronized", appliedVersion == saved.path("version").asLong()
                        && appliedAt != null && appliedAt.isAfter(Instant.now().minusSeconds(30)));
        if (appliedAt != null) result.put("agentAppliedAt", appliedAt.toString());
        ObjectNode profiles = result.putObject("profiles");
        for (String role : ROLES) {
            ObjectNode profile = profile(role);
            profile.put("apiKeyConfigured", !profile.path("apiKey").asText().isBlank()
                    || !profile.path("apiKeyFile").asText().isBlank());
            profile.put("overridden", saved.path("profiles").has(role));
            profile.remove(Set.of("apiKey", "apiKeyFile"));
            profiles.set(role, profile);
        }
        return result;
    }

    public synchronized ObjectNode save(JsonNode request) {
        if (vault == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "私有加密配置存储未配置");
        if (!request.isObject() || request.toString().length() > 12000) throw invalid();
        String role = request.path("role").asText();
        if (!ROLES.contains(role)) throw invalid();
        if (!request.path("version").isIntegralNumber() || request.path("version").asLong() != saved.path("version").asLong())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "配置已更新，请刷新后重试");
        JsonNode input = request.path("profile");
        if (!input.isObject()) throw invalid();
        ObjectNode next = profile(role);
        for (String field : Set.of("provider", "baseUrl", "model", "structuredMode", "revision")) {
            if (input.has(field)) {
                if (!input.path(field).isTextual()) throw invalid();
                next.put(field, input.path(field).asText().trim());
            }
        }
        if (input.has("enabled")) {
            if (!input.path("enabled").isBoolean()) throw invalid();
            next.put("enabled", input.path("enabled").asBoolean());
        }
        if (input.path("clearApiKey").asBoolean()) { next.put("apiKey", ""); next.put("apiKeyFile", ""); }
        if (input.has("apiKey")) {
            if (!input.path("apiKey").isTextual()) throw invalid();
            String key = input.path("apiKey").asText();
            if (!key.isEmpty()) {
                if (key.length() > 4096 || key.chars().anyMatch(character -> character < 33 || character > 126)) throw invalid();
                next.put("apiKey", key); next.put("apiKeyFile", "");
            }
        }
        validate(next, role, request.path("externalConsent").asBoolean());
        ObjectNode updated = saved.deepCopy();
        ((ObjectNode) updated.path("profiles")).set(role, next);
        updated.put("version", saved.path("version").asLong() + 1);
        vault.write(updated);
        saved = updated;
        return view();
    }

    private void validate(ObjectNode profile, String role, boolean consent) {
        String provider = profile.path("provider").asText();
        if (!Set.of("OLLAMA", "OPENAI").contains(provider)
                || !profile.path("model").asText().matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,99}")
                || !Set.of("JSON_SCHEMA", "JSON_OBJECT").contains(profile.path("structuredMode").asText())) throw invalid();
        try {
            String value = profile.path("baseUrl").asText();
            URI base = URI.create(value);
            boolean local = base.getHost() != null && LOCAL.contains(base.getHost().toLowerCase(java.util.Locale.ROOT));
            if (value.length() > 200 || base.getHost() == null || base.getUserInfo() != null
                    || base.getRawQuery() != null || base.getRawFragment() != null || base.getPort() == 0
                    || base.getPort() > 65535 || !("https".equals(base.getScheme()) || "http".equals(base.getScheme()) && local)
                    || "OLLAMA".equals(provider) && (!local || !Set.of("", "/").contains(base.getPath()))
                    || !"directory".equals(role) && "host.docker.internal".equals(base.getHost())) throw invalid();
            if (!local && !consent) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "使用外部模型前须确认数据发送范围");
            if ("embedding".equals(role) && "OPENAI".equals(provider)
                    && !profile.path("revision").asText().matches("[A-Za-z0-9_.:/-]{1,160}")) throw invalid();
        } catch (IllegalArgumentException invalid) { throw invalid(); }
    }

    public synchronized ObjectNode bridge(JsonNode acknowledgement) {
        long version = saved.path("version").asLong();
        if (acknowledgement.path("appliedVersion").asLong(-1) == version) {
            appliedVersion = version; appliedAt = Instant.now();
        }
        ObjectNode result = mapper.createObjectNode().put("version", version);
        ObjectNode profiles = result.putObject("profiles");
        for (String role : Set.of("chat", "research", "embedding"))
            if (saved.path("profiles").has(role)) profiles.set(role, profile(role));
        return result;
    }

    private ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "模型配置无效，请检查协议、地址、名称和固定向量版本");
    }
    @PreDestroy public void close() { if (vault != null) vault.close(); }
}
