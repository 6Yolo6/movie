package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class AiModelProbeClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private java.util.concurrent.ExecutorService executor;
    private final List<JsonNode> requests = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private String authorization;
    private String userAgent;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(); server.setExecutor(executor); server.start();
    }
    @AfterEach void stop() { server.stop(0); executor.shutdownNow(); }

    private ObjectNode configuration(String role, String format) {
        return mapper.createObjectNode().put("role", role).put("siteId", "backup").put("label", "备用")
                .put("version", 18).put("provider", "OPENAI").put("baseUrl", base() + "/custom/v1")
                .put("apiFormat", format).put("model", "backup/model").put("apiKey", "fixture-backup-key")
                .put("structuredMode", "JSON_SCHEMA");
    }
    private String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    private AiModelProbeClient client() { return new AiModelProbeClient(mapper, "127.0.0.1", Duration.ofSeconds(3)); }
    private void capture(HttpExchange exchange) throws IOException {
        requests.add(mapper.readTree(exchange.getRequestBody())); paths.add(exchange.getRequestURI().getPath());
        authorization = exchange.getRequestHeaders().getFirst("Authorization");
        userAgent = exchange.getRequestHeaders().getFirst("User-Agent");
    }
    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
    private ObjectNode chat(String answer) {
        var body = mapper.createObjectNode().putNull("error");
        body.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                .put("role", "assistant").put("content", answer);
        return body;
    }
    private ObjectNode responses(String answer) {
        var body = mapper.createObjectNode().put("status", "completed").putNull("error");
        var output = body.putArray("output"); output.addObject().put("type", "reasoning");
        output.addObject().put("type", "message").put("role", "assistant").putArray("content")
                .addObject().put("type", "output_text").put("text", answer);
        return body;
    }

    @Test void chatUsesSelectedIndependentModelKeyAndSafeVerifiedOutput() {
        server.createContext("/", exchange -> { capture(exchange); respond(exchange, 200, chat("323").toString()); });
        var result = client().test(configuration("chat", "CHAT_COMPLETIONS"));
        assertTrue(result.path("ok").asBoolean()); assertEquals(200, result.path("httpStatus").asInt());
        assertEquals("323", result.path("answer").asText()); assertEquals("backup", result.path("siteId").asText());
        assertEquals(List.of("/custom/v1/chat/completions"), paths);
        assertEquals("backup/model", requests.get(0).path("model").asText());
        assertEquals("Bearer fixture-backup-key", authorization); assertEquals("GYing-Movie/1.0", userAgent);
        assertFalse(result.toString().contains("fixture-backup-key")); assertFalse(result.has("apiKey"));
    }

    @Test void responsesSupportPlainAndStrictStructuredTestsWithoutStorage() {
        server.createContext("/", exchange -> {
            capture(exchange);
            respond(exchange, 200, responses(requests.get(requests.size() - 1).has("text") ? "{\"answer\":323}" : "323").toString());
        });
        assertTrue(client().test(configuration("chat", "RESPONSES")).path("ok").asBoolean());
        assertFalse(requests.get(0).has("text")); assertFalse(requests.get(0).path("store").asBoolean(true));
        for (String role : List.of("directory", "research")) {
            assertTrue(client().test(configuration(role, "RESPONSES")).path("ok").asBoolean());
            var format = requests.get(requests.size() - 1).path("text").path("format");
            assertEquals("json_schema", format.path("type").asText()); assertTrue(format.path("strict").asBoolean());
        }
        assertTrue(client().test(configuration("directory", "RESPONSES").put("structuredMode", "JSON_OBJECT")).path("ok").asBoolean());
        assertEquals("json_object", requests.get(3).path("text").path("format").path("type").asText());
        assertTrue(paths.stream().allMatch(path -> path.equals("/custom/v1/responses")));
    }

    @Test void autoOnlyRetriesTheExplicitProtocolErrorOnTheSameSite() {
        server.createContext("/", exchange -> {
            capture(exchange);
            if (exchange.getRequestURI().getPath().endsWith("chat/completions"))
                respond(exchange, 400, "{\"error\":{\"message\":\"Only use /responses, not /chat/completions\"}}");
            else respond(exchange, 200, responses("323").toString());
        });
        var result = client().test(configuration("chat", "AUTO"));
        assertTrue(result.path("ok").asBoolean()); assertEquals("RESPONSES", result.path("apiFormat").asText());
        assertEquals(List.of("/custom/v1/chat/completions", "/custom/v1/responses"), paths);
        assertTrue(requests.stream().allMatch(request -> request.path("model").asText().equals("backup/model")));
    }

    @Test void httpFailuresDoNotFallbackOrExposeProviderBodies() {
        var code = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            capture(exchange); exchange.getResponseHeaders().set("Location", base() + "/redirected");
            respond(exchange, code.get(), "{\"error\":\"fixture-sensitive-provider-body\"}");
        });
        for (int status : List.of(400, 401, 403, 302, 429, 503)) {
            code.set(status);
            var result = client().test(configuration("chat", "AUTO"));
            assertFalse(result.path("ok").asBoolean()); assertEquals(status, result.path("httpStatus").asInt());
            assertEquals("MODEL_HTTP_ERROR", result.path("errorCode").asText());
            assertFalse(result.toString().contains("fixture-sensitive-provider-body"));
        }
        assertEquals(6, requests.size());
    }

    @Test void invalidJsonWrongAnswersErrorsRefusalsAndIncompleteMessagesFailClosed() {
        var output = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/", exchange -> { capture(exchange); respond(exchange, 200, output.get()); });
        var error = chat("323"); error.putObject("error").put("message", "fixture-sensitive-error");
        for (String body : List.of("not json", "{\"choices\":[],\"choices\":[]}", chat("323") + "{}",
                error.toString(),
                chat("322").toString(), chat("fixture-sensitive-output").toString(),
                chat("323").withArray("choices").get(0).deepCopy().toString())) {
            output.set(body); var result = client().test(configuration("chat", "CHAT_COMPLETIONS"));
            assertFalse(result.path("ok").asBoolean()); assertFalse(result.has("answer"));
            assertFalse(result.toString().contains("fixture-sensitive"));
        }
        for (String answer : List.of("{\"answer\":323,\"extra\":true}", "{\"answer\":4294967619}",
                "{\"answer\":323}{}", "{\"answer\":323,\"answer\":323}")) {
            output.set(chat(answer).toString());
            assertEquals("MODEL_TEST_MISMATCH", client().test(configuration("research", "CHAT_COMPLETIONS")).path("errorCode").asText());
        }
        var incomplete = responses("323").put("status", "incomplete"); output.set(incomplete.toString());
        assertFalse(client().test(configuration("chat", "RESPONSES")).path("ok").asBoolean());
        var refusal = responses("323"); ((ObjectNode) refusal.path("output").get(1).path("content").get(0)).put("type", "refusal");
        output.set(refusal.toString()); assertFalse(client().test(configuration("chat", "RESPONSES")).path("ok").asBoolean());
    }

    @Test void ollamaAndExternalEmbeddingTestsOnlyGenerateSyntheticVectors() {
        server.createContext("/", exchange -> {
            capture(exchange); var body = mapper.createObjectNode();
            if (exchange.getRequestURI().getPath().endsWith("/api/chat")) {
                body.put("done", true).putObject("message").put("role", "assistant").put("content", "323");
            } else {
                var vector = exchange.getRequestURI().getPath().endsWith("/api/embed")
                        ? body.putArray("embeddings").addArray()
                        : body.putArray("data").addObject().put("index", 0).putArray("embedding");
                for (int index = 0; index < 1024; index++) vector.add(0.25);
            }
            respond(exchange, 200, body.toString());
        });
        var local = configuration("chat", "AUTO").put("provider", "OLLAMA").put("baseUrl", base()).put("apiKey", "");
        assertTrue(client().test(local).path("ok").asBoolean());
        var result = client().test(local.put("role", "embedding"));
        assertTrue(result.path("ok").asBoolean()); assertEquals(1024, result.path("dimensions").asInt());
        assertEquals(0, requests.get(1).path("options").path("num_gpu").asInt(-1));
        assertEquals(0, requests.get(1).path("keep_alive").asInt(-1));
        assertEquals("科幻电影测试", requests.get(1).path("input").get(0).asText());
        assertTrue(client().test(configuration("embedding", "AUTO")).path("ok").asBoolean());
        assertEquals(List.of("/api/chat", "/api/embed", "/custom/v1/embeddings"), paths);
    }

    @Test void malformedEmbeddingContainersFailWithoutThrowingOrLeaking() {
        server.createContext("/", exchange -> { capture(exchange); respond(exchange, 200, "{\"data\":{\"hidden\":[1]}}"); });
        assertEquals("EMBEDDING_RESPONSE_INVALID", client().test(configuration("embedding", "AUTO")).path("errorCode").asText());
    }

    @Test void oversizedBodiesAreRejectedBeforeUnboundedBuffering() {
        server.createContext("/", exchange -> { capture(exchange); respond(exchange, 200, "x".repeat(1024 * 1024 + 1)); });
        var result = client().test(configuration("chat", "AUTO"));
        assertFalse(result.path("ok").asBoolean()); assertEquals("MODEL_RESPONSE_INVALID", result.path("errorCode").asText());
    }

    @Test void deadlineIncludesSlowBodyAndReleasesTheConcurrencyGate() throws Exception {
        var headersSent = new CountDownLatch(1); var release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            capture(exchange); exchange.sendResponseHeaders(200, 0);
            try (var stream = exchange.getResponseBody()) {
                stream.write(' '); stream.flush(); headersSent.countDown();
                try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                stream.write(chat("323").toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        var client = new AiModelProbeClient(mapper, "127.0.0.1", Duration.ofMillis(700));
        var pending = CompletableFuture.supplyAsync(() -> client.test(configuration("chat", "AUTO")));
        assertTrue(headersSent.await(2, TimeUnit.SECONDS));
        assertEquals(429, assertThrows(ResponseStatusException.class, () -> client.test(configuration("chat", "AUTO"))).getStatusCode().value());
        var timedOut = pending.get(2, TimeUnit.SECONDS); release.countDown();
        assertEquals("TIMEOUT", timedOut.path("errorCode").asText()); assertEquals(200, timedOut.path("httpStatus").asInt());
        assertTrue(timedOut.path("elapsedMs").asLong() < 2000);
        assertTrue(client.test(configuration("chat", "AUTO")).path("ok").asBoolean());
    }
}
