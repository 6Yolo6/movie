package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class DirectoryResponsesProtocol {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static ObjectNode request(ObjectNode chat) {
        var result = MAPPER.createObjectNode().put("model", chat.path("model").asText()).put("stream", false)
                .put("store", false).put("max_output_tokens", chat.path("max_tokens").asInt(256));
        result.set("input", chat.path("messages"));
        var original = chat.path("response_format");
        if ("json_schema".equals(original.path("type").asText())) {
            var format = (ObjectNode) original.path("json_schema").deepCopy();
            format.put("type", "json_schema"); result.putObject("text").set("format", format);
        } else if ("json_object".equals(original.path("type").asText()))
            result.putObject("text").putObject("format").put("type", "json_object");
        return result;
    }

    static JsonNode response(JsonNode response) {
        if (!"completed".equals(response.path("status").asText()) || !response.path("output").isArray()) return null;
        String content = null;
        for (var item : response.path("output")) {
            if ("reasoning".equals(item.path("type").asText())) continue;
            if (content != null || !"message".equals(item.path("type").asText())
                    || !"assistant".equals(item.path("role").asText()) || !item.path("content").isArray()
                    || item.path("content").size() != 1) return null;
            var part = item.path("content").get(0);
            if (!"output_text".equals(part.path("type").asText()) || !part.path("text").isTextual()) return null;
            content = part.path("text").asText();
        }
        if (content == null) return null;
        var result = MAPPER.createObjectNode();
        result.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                .put("role", "assistant").put("content", content);
        return result;
    }

    static boolean required(JsonNode error) {
        String message = (error.path("error").path("message").asText() + error.path("message").asText()
                + error.path("error").asText()).toLowerCase(java.util.Locale.ROOT);
        return message.contains("/responses") && message.contains("chat/completions")
                && (message.contains("only") || message.contains("use") || message.contains("请") || message.contains("仅"));
    }
}
