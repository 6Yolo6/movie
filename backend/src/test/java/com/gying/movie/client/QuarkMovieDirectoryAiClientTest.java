package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class QuarkMovieDirectoryAiClientTest {
    @Test
    void supportsConfiguredHttpsApiWithBoundedSchemaAndPrivateKey() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var settings = properties.getQuark().getDirectoryAi();
        settings.setProvider("OPENAI"); settings.setBaseUrl("https://model-api.example/proxy/v1");
        settings.setModel("vendor/model"); settings.setApiKey("test-api-key");
        var envelope = mapper.createObjectNode();
        envelope.putArray("choices").addObject().put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", output("MATCH", "d0", TITLE, 2026, 2));
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(envelope.toString().getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(response));
        var client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        assertEquals("d0", select(client));
        var capture = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(capture.capture(), any());
        var request = capture.getValue();
        assertEquals("https://model-api.example/proxy/v1/chat/completions", request.uri().toString());
        assertEquals("Bearer test-api-key", request.headers().firstValue("Authorization").orElseThrow());
        assertEquals("GYing-Movie/1.0", request.headers().firstValue("User-Agent").orElseThrow());
        var payload = mapper.readTree(body(request));
        assertEquals("vendor/model", payload.path("model").asText());
        assertEquals("json_schema", payload.path("response_format").path("type").asText());
        assertTrue(payload.path("response_format").path("json_schema").path("strict").asBoolean());
        assertFalse(payload.has("options"));
        assertFalse(payload.toString().contains("test-api-key"));
    }

    @Test
    void refusesInsecureRemoteApiAndInvalidProviderBeforeSendingEvidence() {
        for (String base : List.of("http://model-api.example/v1", "https://user@model-api.example/v1",
                "https://model-api.example/v1?api_key=secret", "https://model-api.example/v1#fragment")) {
            HttpClient http = mock(HttpClient.class);
            var properties = new ResourceHubProperties();
            properties.getQuark().getDirectoryAi().setProvider("OPENAI");
            properties.getQuark().getDirectoryAi().setBaseUrl(base);
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, properties, http)));
            verifyNoInteractions(http);
        }
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        properties.getQuark().getDirectoryAi().setProvider("unknown");
        assertNull(select(new QuarkMovieDirectoryAiClient(mapper, properties, http)));
        verifyNoInteractions(http);
    }

    private final ObjectMapper mapper = new ObjectMapper();

    @Test void switchesUnavailableApiWithIndependentKeyAndKeepsScopeValidation() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var settings = properties.getQuark().getDirectoryAi();
        settings.setProvider("OPENAI"); settings.setBaseUrl("https://primary.example/v1"); settings.setApiKey("primary-key");
        var fallback = new ResourceHubProperties.ApiFallback();
        fallback.setBaseUrl("https://backup.example/v1"); fallback.setApiKey("backup-key"); settings.setFallbacks(List.of(fallback));
        HttpResponse<byte[]> unavailable = mock(HttpResponse.class);
        when(unavailable.statusCode()).thenReturn(503);
        HttpResponse<byte[]> success = mock(HttpResponse.class);
        when(success.statusCode()).thenReturn(200);
        var envelope = mapper.createObjectNode();
        envelope.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                .put("role", "assistant").put("content", output("MATCH", "d0", TITLE, 2026, 2));
        when(success.body()).thenReturn(envelope.toString().getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(
                java.util.concurrent.CompletableFuture.completedFuture(unavailable),
                java.util.concurrent.CompletableFuture.completedFuture(success));
        var client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        assertEquals("d0", select(client));
        assertEquals("d0", select(client));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(3)).sendAsync(requests.capture(), any());
        assertEquals("primary.example", requests.getAllValues().get(0).uri().getHost());
        for (var request : requests.getAllValues().subList(1, 3)) {
            assertEquals("backup.example", request.uri().getHost());
            assertEquals("Bearer backup-key", request.headers().firstValue("Authorization").orElseThrow());
            assertTrue(body(request).contains("directoryId"));
            assertEquals(settings.getModel(), mapper.readTree(body(request)).path("model").asText());
            assertFalse(body(request).contains("primary-key"));
        }
    }

    @Test void backupUsesIndependentModelForBothApiFormatsAndKeepsPrimaryUnchanged() throws Exception {
        for (String format : List.of("CHAT_COMPLETIONS", "RESPONSES")) {
            HttpClient http = mock(HttpClient.class);
            var properties = new ResourceHubProperties();
            var settings = properties.getQuark().getDirectoryAi();
            settings.setProvider("OPENAI"); settings.setBaseUrl("https://primary.example/v1"); settings.setModel("primary-model");
            var fallback = new ResourceHubProperties.ApiFallback();
            fallback.setBaseUrl("https://backup.example/v1"); fallback.setModel("vendor/backup-model"); fallback.setApiFormat(format);
            settings.setFallbacks(List.of(fallback));
            HttpResponse<byte[]> unavailable = mock(HttpResponse.class);
            when(unavailable.statusCode()).thenReturn(503);
            HttpResponse<byte[]> success = mock(HttpResponse.class);
            when(success.statusCode()).thenReturn(200);
            var envelope = mapper.createObjectNode();
            if ("RESPONSES".equals(format)) {
                envelope.put("status", "completed").putArray("output").addObject().put("type", "message")
                        .put("role", "assistant").putArray("content").addObject().put("type", "output_text")
                        .put("text", output("MATCH", "d0", TITLE, 2026, 2));
            } else envelope.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                    .put("role", "assistant").put("content", output("MATCH", "d0", TITLE, 2026, 2));
            when(success.body()).thenReturn(envelope.toString().getBytes(StandardCharsets.UTF_8));
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(
                    java.util.concurrent.CompletableFuture.completedFuture(unavailable), java.util.concurrent.CompletableFuture.completedFuture(success));
            assertEquals("d0", select(new QuarkMovieDirectoryAiClient(mapper, properties, http)));
            var requests = ArgumentCaptor.forClass(HttpRequest.class);
            verify(http, times(2)).sendAsync(requests.capture(), any());
            assertEquals("primary-model", mapper.readTree(body(requests.getAllValues().get(0))).path("model").asText());
            assertEquals("vendor/backup-model", mapper.readTree(body(requests.getAllValues().get(1))).path("model").asText());
            assertEquals("primary-model", settings.getModel());
        }
    }

    @Test void authenticationErrorsAndInvalidModelAnswersDoNotSwitch() throws Exception {
        for (int status : List.of(401, 403, 302, 200)) {
            HttpClient http = mock(HttpClient.class);
            var properties = new ResourceHubProperties();
            var settings = properties.getQuark().getDirectoryAi();
            settings.setProvider("OPENAI"); settings.setBaseUrl("https://primary.example/v1");
            var fallback = new ResourceHubProperties.ApiFallback(); fallback.setBaseUrl("https://backup.example/v1");
            settings.setFallbacks(List.of(fallback));
            HttpResponse<byte[]> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(status);
            when(response.body()).thenReturn("{}".getBytes(StandardCharsets.UTF_8));
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(response));
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, properties, http)));
            verify(http, times(1)).sendAsync(any(), any());
        }
    }

    @Test void adaptsExplicitResponsesOnlyApiWithoutChangingDirectoryScope() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var settings = properties.getQuark().getDirectoryAi();
        settings.setProvider("OPENAI"); settings.setBaseUrl("https://primary.example/v1");
        HttpResponse<byte[]> required = mock(HttpResponse.class);
        when(required.statusCode()).thenReturn(400);
        when(required.body()).thenReturn("{\"message\":\"Only /v1/responses supported; not /v1/chat/completions\"}".getBytes(StandardCharsets.UTF_8));
        var envelope = mapper.createObjectNode().put("status", "completed");
        envelope.putArray("output").addObject().put("type", "message").put("role", "assistant").putArray("content")
                .addObject().put("type", "output_text").put("text", output("MATCH", "d0", TITLE, 2026, 2));
        HttpResponse<byte[]> success = mock(HttpResponse.class);
        when(success.statusCode()).thenReturn(200);
        when(success.body()).thenReturn(envelope.toString().getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(
                java.util.concurrent.CompletableFuture.completedFuture(required), java.util.concurrent.CompletableFuture.completedFuture(success));
        var client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        assertEquals("d0", select(client)); assertEquals("d0", select(client));
        var capture = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(3)).sendAsync(capture.capture(), any());
        for (var request : capture.getAllValues().subList(1, 3)) {
            assertTrue(request.uri().toString().endsWith("/responses"));
            var payload = mapper.readTree(body(request));
            assertFalse(payload.path("store").asBoolean(true));
            assertEquals("json_schema", payload.path("text").path("format").path("type").asText());
            assertTrue(payload.path("input").isArray());
        }
        assertNull(DirectoryResponsesProtocol.response(mapper.createObjectNode().put("status", "incomplete")));
    }
    private static final String TITLE = "穿普拉达的女王2";
    private static final String ENGLISH = "The Devil Wears Prada 2";
    private static final List<QuarkMovieDirectoryAiClient.Candidate> CANDIDATES = List.of(
            new QuarkMovieDirectoryAiClient.Candidate("d0", "/全集/【普.拉.DA.2 (2026)】4K REMUX",
                    List.of("2026.2160p.UHD.BluRay.REMUX.mkv")));

    @Test
    void acceptsOnlyAnObservedDirectoryWithTheTargetIdentity() throws Exception {
        HttpClient http = mock(HttpClient.class);
        ResourceHubProperties properties = new ResourceHubProperties();
        QuarkMovieDirectoryAiClient client = fixture(http, properties, output("MATCH", "d0", TITLE, 2026, 2));
        assertEquals("d0", select(client));
        ArgumentCaptor<HttpRequest> requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(1)).sendAsync(requests.capture(), any());
        HttpRequest request = requests.getValue();
        assertEquals("http://host.docker.internal:21434/api/chat", request.uri().toString());
        assertEquals(20, request.timeout().orElseThrow().toSeconds());
        assertEquals("POST", request.method());
        assertEquals(List.of("application/json"), request.headers().allValues("Content-Type"));
        assertFalse(request.headers().firstValue("Authorization").isPresent());
        String payload = body(request);
        JsonNode json = mapper.readTree(payload);
        assertEquals("qwen3:4b-instruct-2507-q4_K_M", json.path("model").asText());
        assertFalse(json.path("stream").asBoolean(true));
        assertFalse(json.path("think").asBoolean(true));
        assertEquals(4096, json.path("options").path("num_ctx").asInt());
        assertEquals(256, json.path("options").path("num_predict").asInt());
        assertEquals(0, json.path("options").path("temperature").asDouble());
        assertFalse(json.path("format").path("additionalProperties").asBoolean(true));
        assertEquals(List.of("", "d0"), mapper.convertValue(json.path("format").path("properties")
                .path("directoryId").path("enum"), List.class));
        assertTrue(payload.contains("不可信数据"));
        assertTrue(payload.contains("UNKNOWN"));
        assertFalse(payload.contains("pan.quark.cn"));
    }

    @Test
    void rejectsInventedDirectoriesAndIncorrectIdentityFields() throws Exception {
        for (String content : List.of(
                output("MATCH", "not-observed", TITLE, 2026, 2),
                output("MATCH", "d0", "穿普拉达的女王", 2026, 2),
                output("MATCH", "d0", TITLE, 2006, 2),
                output("MATCH", "d0", TITLE, 2026, 1),
                output("UNKNOWN", "d0", TITLE, 2026, 2),
                output("MATCH", "", TITLE, 2026, 2),
                output("MATCH", "d0", TITLE, 2026, 2).replace("2026", "\"2026\""),
                output("MATCH", "d0", TITLE, 2026, 2).replace("2026", "2026.0"),
                output("MATCH", "d0", TITLE, 2026, 2).replace("2}", "2,\"url\":\"https://unobserved.example/\"}"),
                output("MATCH", "d0", TITLE, 2026, 2) + " {}",
                output("MATCH", "d0", TITLE, 2026, 2).replace("{", "{\"year\":2026,"),
                "```json\n" + output("MATCH", "d0", TITLE, 2026, 2) + "\n```")) {
            HttpClient http = mock(HttpClient.class);
            assertNull(select(fixture(http, new ResourceHubProperties(), content)), content);
            verify(http, times(1)).sendAsync(any(), any());
        }
    }

    @Test
    void acceptsTheExactEnglishTitleWithoutAddingAliasesToTheAllowedIdentity() throws Exception {
        HttpClient http = mock(HttpClient.class);
        assertEquals("d0", select(fixture(http, new ResourceHubProperties(), output("MATCH", "d0", ENGLISH, 2026, 2))));
    }

    @Test
    void doesNotFollowRedirectsOrAcceptUnfinishedResponses() throws Exception {
        for (int status : List.of(302, 400, 500)) {
            HttpClient http = mock(HttpClient.class);
            HttpResponse<byte[]> response = response(status, wrapper(output("MATCH", "d0", TITLE, 2026, 2)));
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(response));
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http)));
            verify(http, times(1)).sendAsync(any(), any());
        }
        for (String body : List.of(
                wrapper(output("MATCH", "d0", TITLE, 2026, 2)).replace("\"done\":true", "\"done\":false"),
                wrapper(output("MATCH", "d0", TITLE, 2026, 2)).replace("\"stop\"", "\"length\""),
                wrapper(output("MATCH", "d0", TITLE, 2026, 2)).replace("\"assistant\"", "\"user\""),
                wrapper(output("MATCH", "d0", TITLE, 2026, 2)) + " {}",
                "not-json", " ", "{\"done\":true}")) {
            HttpClient http = mock(HttpClient.class);
            var reply = java.util.concurrent.CompletableFuture.completedFuture(response(200, body));
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(reply);
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http)));
        }
    }

    @Test
    void enforcesResponseAndContentBounds() throws Exception {
        for (String body : List.of(" ".repeat(16 * 1024 + 1), wrapper(" ".repeat(4097)))) {
            HttpClient http = mock(HttpClient.class);
            var reply = java.util.concurrent.CompletableFuture.completedFuture(response(200, body));
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(reply);
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http)));
        }
        QuarkMovieDirectoryAiClient.LimitedBodySubscriber subscriber = new QuarkMovieDirectoryAiClient.LimitedBodySubscriber(4);
        Flow.Subscription subscription = mock(Flow.Subscription.class);
        subscriber.onSubscribe(subscription);
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3})));
        assertFalse(subscriber.getBody().toCompletableFuture().isDone());
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[] {4, 5})));
        assertTrue(subscriber.getBody().toCompletableFuture().isCompletedExceptionally());
        verify(subscription).cancel();
    }

    @Test
    void bodySubscriberPreservesBytesAtTheExactBound() throws Exception {
        QuarkMovieDirectoryAiClient.LimitedBodySubscriber subscriber = new QuarkMovieDirectoryAiClient.LimitedBodySubscriber(4);
        subscriber.onSubscribe(mock(Flow.Subscription.class));
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2}), ByteBuffer.wrap(new byte[] {3, 4})));
        subscriber.onComplete();
        assertArrayEquals(new byte[] {1, 2, 3, 4}, subscriber.getBody().toCompletableFuture().get());
    }

    @Test
    void failsClosedOnTimeoutAndCanHandleTheNextIndependentSelection() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var pending = new java.util.concurrent.CompletableFuture<HttpResponse<byte[]>>();
        var success = java.util.concurrent.CompletableFuture.completedFuture(response(200, wrapper(output("MATCH", "d0", TITLE, 2026, 2))));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(pending).thenReturn(success);
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().getDirectoryAi().setTimeoutSeconds(1);
        QuarkMovieDirectoryAiClient client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        long started = System.nanoTime();
        assertNull(select(client));
        assertTrue(pending.isCancelled());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000);
        assertEquals("d0", select(client));
        verify(http, times(2)).sendAsync(any(), any());
    }

    @Test
    void acceptsOnlyLocalHttpEndpointsWithoutCredentialsPathsOrParameters() throws Exception {
        for (String base : List.of("https://127.0.0.1:21434", "http://remote.example:21434", "http://127.0.0.1.evil:21434",
                "http://127.0.0.2:21434", "http://user:password@127.0.0.1:21434", "http://127.0.0.1:21434/?token=hidden",
                "http://127.0.0.1:21434/#fragment", "http://127.0.0.1:21434/other", "http://127.0.0.1:0", "http://127.0.0.1:99999")) {
            HttpClient http = mock(HttpClient.class);
            ResourceHubProperties properties = new ResourceHubProperties();
            properties.getQuark().getDirectoryAi().setBaseUrl(base);
            assertNull(select(new QuarkMovieDirectoryAiClient(mapper, properties, http)), base);
            verifyNoInteractions(http);
        }
        for (String base : List.of("http://localhost:21434", "http://127.0.0.1:21434/", "http://[::1]:21434")) {
            HttpClient http = mock(HttpClient.class);
            ResourceHubProperties properties = new ResourceHubProperties();
            properties.getQuark().getDirectoryAi().setBaseUrl(base);
            assertEquals("d0", select(fixture(http, properties, output("MATCH", "d0", TITLE, 2026, 2))));
        }
    }

    @Test
    void rejectsDisabledOversizedDuplicateAndEmptyInputWithoutCallingTheModel() throws Exception {
        HttpClient http = mock(HttpClient.class);
        ResourceHubProperties properties = new ResourceHubProperties();
        QuarkMovieDirectoryAiClient client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        properties.getQuark().getDirectoryAi().setEnabled(false);
        assertNull(select(client));
        properties.getQuark().getDirectoryAi().setEnabled(true);
        assertNull(client.select(null, null, null, 2026, 2, CANDIDATES));
        assertNull(client.select(TITLE, ENGLISH, null, null, 2, CANDIDATES));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 0, CANDIDATES));
        assertNull(client.select(TITLE, ENGLISH, "x".repeat(2001), 2026, 2, CANDIDATES));
        assertNull(client.select(TITLE, ENGLISH, "别".repeat(1500), 2026, 2, CANDIDATES));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2, List.of()));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2, List.of(CANDIDATES.get(0), CANDIDATES.get(0))));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2,
                List.of(new QuarkMovieDirectoryAiClient.Candidate("d0", "p".repeat(601), List.of("video.mkv")))));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2,
                List.of(new QuarkMovieDirectoryAiClient.Candidate("d0", "path", List.of("x".repeat(221))))));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2,
                java.util.Collections.nCopies(9, CANDIDATES.get(0))));
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2,
                List.of(new QuarkMovieDirectoryAiClient.Candidate("d0", "path", java.util.Collections.nCopies(9, "video.mkv")))));
        List<QuarkMovieDirectoryAiClient.Candidate> large = java.util.stream.IntStream.range(0, 8).mapToObj(i ->
                new QuarkMovieDirectoryAiClient.Candidate("d" + i, "p".repeat(600) + i,
                        List.of("v".repeat(220), "w".repeat(220), "x".repeat(220)))).toList();
        assertNull(client.select(TITLE, ENGLISH, null, 2026, 2, large));
        verifyNoInteractions(http);
    }

    @Test
    void avoidsASecondInferenceWhileOneSelectionIsInFlight() throws Exception {
        HttpClient http = mock(HttpClient.class);
        CountDownLatch entered = new CountDownLatch(1);
        var pending = new java.util.concurrent.CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            entered.countDown();
            return pending;
        });
        QuarkMovieDirectoryAiClient client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> select(client));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertNull(select(client));
            verify(http, times(1)).sendAsync(any(), any());
        } finally { pending.complete(response(200, wrapper(output("MATCH", "d0", TITLE, 2026, 2)))); }
        assertEquals("d0", first.get(3, TimeUnit.SECONDS));
    }

    private static final String ANNUAL_TITLE = "牧神记";
    private static final String ANNUAL_ENGLISH = "Tales of Qin Mu";
    private static final List<QuarkMovieDirectoryAiClient.SeasonCandidate> ANNUAL_CANDIDATES = List.of(
            new QuarkMovieDirectoryAiClient.SeasonCandidate("a0", "/M牧神J 全集",
                    List.of("001-4K-高码率.mp4", "105-4K-高码率.mp4", "112-4K-高码率.mp4")));

    @Test
    void annualAnimeUsesTheActualEpisodeRangeAndOnlyAsksForTheSeriesName() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var client = fixture(http, new ResourceHubProperties(), seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3));
        assertEquals("a0", selectAnnual(client));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(requests.capture(), any());
        HttpRequest request = requests.getValue();
        assertEquals("http://host.docker.internal:21434/api/chat", request.uri().toString());
        assertEquals(20, request.timeout().orElseThrow().toSeconds());
        JsonNode payload = mapper.readTree(body(request));
        String system = payload.path("messages").get(0).path("content").asText();
        assertTrue(system.contains("程序已核验候选视频的绝对集号及目标元数据集号区间"));
        assertTrue(system.contains("旧集"));
        assertTrue(system.contains("主片名"));
        assertTrue(system.contains("谐音"));
        assertFalse(system.contains("Sxx"));
        assertFalse(system.contains("SxxEyy"));
        JsonNode evidence = mapper.readTree(payload.path("messages").get(1).path("content").asText());
        assertEquals(2026, evidence.path("target").path("year").asInt());
        assertEquals(3, evidence.path("target").path("season").asInt());
        assertEquals(105, evidence.path("target").path("episodeRange").path("firstEpisode").asInt());
        assertEquals(156, evidence.path("target").path("episodeRange").path("lastEpisode").asInt());
        assertEquals("001-4K-高码率.mp4", evidence.path("candidates").get(0).path("videoNames").get(0).asText());
        assertEquals(4096, payload.path("options").path("num_ctx").asInt());
        assertEquals(256, payload.path("options").path("num_predict").asInt());
        assertEquals(List.of("decision", "directoryId", "expandedTitle", "season"),
                mapper.convertValue(payload.path("format").path("required"), List.class));
        assertEquals(4, payload.path("format").path("properties").size());
        assertFalse(payload.path("format").path("additionalProperties").asBoolean(true));
    }

    @Test
    void annualAnimeAcceptsOnlyTheGivenEnglishTitleOrAlias() throws Exception {
        for (String expanded : List.of(ANNUAL_ENGLISH, "秦牧传奇")) {
            HttpClient http = mock(HttpClient.class);
            var client = fixture(http, new ResourceHubProperties(), seasonOutput("MATCH", "a0", expanded, 3));
            assertEquals("a0", client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, "秦牧传奇",
                    2026, 3, 105, 156, ANNUAL_CANDIDATES));
            verify(http).sendAsync(any(), any());
        }
    }

    @Test
    void annualAnimeRejectsUnknownInventedOrIncorrectModelIdentity() throws Exception {
        for (String content : List.of(
                seasonOutput("UNKNOWN", "", "", 3),
                seasonOutput("MATCH", "not-observed", ANNUAL_TITLE, 3),
                seasonOutput("MATCH", "a0", "牧神记续作", 3),
                seasonOutput("MATCH", "a0", ANNUAL_TITLE, 1),
                seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3).replace("\"season\":3", "\"season\":\"3\""),
                seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3).replace("\"season\":3", "\"season\":3.0"),
                seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3).replace("}", ",\"year\":2026}"),
                seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3) + " {}",
                "```json\n" + seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3) + "\n```")) {
            HttpClient http = mock(HttpClient.class);
            assertNull(selectAnnual(fixture(http, new ResourceHubProperties(), content)), content);
            verify(http).sendAsync(any(), any());
        }
    }

    @Test
    void annualAnimeRejectsInvalidMetadataAndEpisodeRangesBeforeHttp() {
        HttpClient http = mock(HttpClient.class);
        var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        for (int[] range : List.of(new int[] {0, 156}, new int[] {-1, 156}, new int[] {157, 156},
                new int[] {1, 201}, new int[] {1, 10000}, new int[] {10000, 10000})) {
            assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3,
                    range[0], range[1], ANNUAL_CANDIDATES));
        }
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, null, 3, 105, 156, ANNUAL_CANDIDATES));
        for (int year : List.of(1799, 2101)) {
            assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, year, 3, 105, 156, ANNUAL_CANDIDATES));
        }
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 0, 105, 156, ANNUAL_CANDIDATES));
        assertNull(client.selectAnnualAnimeSeries(null, null, null, 2026, 3, 105, 156, ANNUAL_CANDIDATES));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, "x".repeat(2001), 2026, 3, 105, 156, ANNUAL_CANDIDATES));
        verifyNoInteractions(http);
    }

    @Test
    void annualAnimeAcceptsTheInclusiveTwoHundredEpisodeBoundary() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var client = fixture(http, new ResourceHubProperties(), seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3));
        var boundary = List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("a0", "/M牧神J",
                List.of("9800-4K.mp4", "9999-4K.mp4")));
        assertEquals("a0", client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null,
                2100, 3, 9800, 9999, boundary));
        verify(http).sendAsync(any(), any());
    }

    @Test
    void annualAnimeRejectsNonNumericOutOfRangeAndSeasonEncodedSamplesBeforeHttp() {
        HttpClient http = mock(HttpClient.class);
        var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        for (String name : List.of("0-4K.mp4", "157-4K.mp4", "10000-4K.mp4", "105abc.mp4", "第105集.mp4",
                "2026.01.mp4", "105.txt", "牧神记.S03E105.mkv", "105-S03E01.mkv", "105-S03.mp4", "105 第3季.mp4")) {
            var candidate = List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("a0", "/M牧神J", List.of(name)));
            assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, candidate), name);
        }
        verifyNoInteractions(http);
    }

    @Test
    void annualAnimeRequiresTargetRangeEvidenceInEveryCandidate() {
        HttpClient http = mock(HttpClient.class);
        var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        var oldOnly = new QuarkMovieDirectoryAiClient.SeasonCandidate("a1", "/旧集目录",
                List.of("001-4K.mp4", "104-4K.mp4"));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, List.of(oldOnly)));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156,
                List.of(ANNUAL_CANDIDATES.get(0), oldOnly)));
        verifyNoInteractions(http);
    }

    @Test
    void annualAnimeKeepsEightCandidateSampleAndContextBudgets() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var client = fixture(http, new ResourceHubProperties(), seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3));
        List<String> samples = java.util.stream.IntStream.range(105, 113).mapToObj(i -> i + "-4K.mp4").toList();
        var eight = java.util.stream.IntStream.range(0, 8).mapToObj(i ->
                new QuarkMovieDirectoryAiClient.SeasonCandidate("a" + i, "/M牧神J/" + i, samples)).toList();
        assertEquals("a0", client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, eight));
        verify(http).sendAsync(any(), any());
        clearInvocations(http);
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156,
                java.util.Collections.nCopies(9, ANNUAL_CANDIDATES.get(0))));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156,
                List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("a0", "/M牧神J",
                        java.util.Collections.nCopies(9, "105-4K.mp4")))));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156,
                List.of(ANNUAL_CANDIDATES.get(0), ANNUAL_CANDIDATES.get(0))));
        var oversized = java.util.stream.IntStream.range(0, 8).mapToObj(i ->
                new QuarkMovieDirectoryAiClient.SeasonCandidate("a" + i, "/" + "p".repeat(580) + i,
                        java.util.Collections.nCopies(8, "105 " + "x".repeat(210) + ".mp4"))).toList();
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, oversized));
        verifyNoInteractions(http);
    }

    @Test
    void annualAnimeKeepsIndependentFallbackModelsAndBothResponseProtocols() throws Exception {
        for (String format : List.of("CHAT_COMPLETIONS", "RESPONSES")) {
            HttpClient http = mock(HttpClient.class);
            var properties = new ResourceHubProperties();
            var settings = properties.getQuark().getDirectoryAi();
            settings.setProvider("OPENAI"); settings.setBaseUrl("https://primary.example/v1");
            settings.setModel("primary-model"); settings.setApiKey("primary-key");
            var fallback = new ResourceHubProperties.ApiFallback();
            fallback.setBaseUrl("https://backup.example/v1"); fallback.setApiKey("backup-key");
            fallback.setModel("vendor/backup-model"); fallback.setApiFormat(format); settings.setFallbacks(List.of(fallback));
            var envelope = mapper.createObjectNode();
            if ("RESPONSES".equals(format)) {
                envelope.put("status", "completed").putArray("output").addObject().put("type", "message")
                        .put("role", "assistant").putArray("content").addObject().put("type", "output_text")
                        .put("text", seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3));
            } else envelope.putArray("choices").addObject().put("finish_reason", "stop")
                    .putObject("message").put("role", "assistant").put("content", seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3));
            HttpResponse<byte[]> unavailableResponse = response(503, "{}");
            HttpResponse<byte[]> successfulResponse = response(200, envelope.toString());
            var unavailable = java.util.concurrent.CompletableFuture.completedFuture(unavailableResponse);
            var successful = java.util.concurrent.CompletableFuture.completedFuture(successfulResponse);
            when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(unavailable, successful);
            assertEquals("a0", selectAnnual(new QuarkMovieDirectoryAiClient(mapper, properties, http)));
            var requests = ArgumentCaptor.forClass(HttpRequest.class);
            verify(http, times(2)).sendAsync(requests.capture(), any());
            HttpRequest backup = requests.getAllValues().get(1);
            assertEquals("backup.example", backup.uri().getHost());
            assertEquals("Bearer backup-key", backup.headers().firstValue("Authorization").orElseThrow());
            JsonNode payload = mapper.readTree(body(backup));
            assertEquals("vendor/backup-model", payload.path("model").asText());
            assertTrue(body(backup).contains("episodeRange"));
            assertFalse(body(backup).contains("Sxx"));
            assertFalse(body(backup).contains("primary-key"));
            if ("RESPONSES".equals(format)) {
                assertTrue(backup.uri().getPath().endsWith("/responses"));
                assertFalse(payload.path("store").asBoolean(true));
                assertEquals(4, payload.path("text").path("format").path("schema").path("properties").size());
            } else assertEquals(4, payload.path("response_format").path("json_schema").path("schema").path("properties").size());
            assertTrue(backup.timeout().orElseThrow().toMillis() > 0);
            assertTrue(backup.timeout().orElseThrow().toMillis() <= 20000);
            assertEquals("primary-model", settings.getModel());
        }
    }

    @Test
    void annualAnimeKeepsResponseBoundsTimeoutCancellationAndIndependentRetries() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties(); properties.getQuark().getDirectoryAi().setTimeoutSeconds(1);
        var pending = new java.util.concurrent.CompletableFuture<HttpResponse<byte[]>>();
        HttpResponse<byte[]> retryResponse = response(200, wrapper(seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3)));
        var completedRetry = java.util.concurrent.CompletableFuture.completedFuture(retryResponse);
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(pending, completedRetry);
        var client = new QuarkMovieDirectoryAiClient(mapper, properties, http);
        assertNull(selectAnnual(client)); assertTrue(pending.isCancelled());
        assertEquals("a0", selectAnnual(client));
        verify(http, times(2)).sendAsync(any(), any());
        for (String content : List.of(" ".repeat(16 * 1024 + 1), wrapper("x".repeat(4097)))) {
            HttpClient oversized = mock(HttpClient.class);
            HttpResponse<byte[]> oversizedResponse = response(200, content);
            var completedOversized = java.util.concurrent.CompletableFuture.completedFuture(oversizedResponse);
            when(oversized.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(completedOversized);
            assertNull(selectAnnual(new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), oversized)));
        }
    }

    @Test
    void annualAnimeUsesTheSameInferenceLockAsMovieSelection() throws Exception {
        HttpClient http = mock(HttpClient.class);
        CountDownLatch entered = new CountDownLatch(1);
        var pending = new java.util.concurrent.CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> { entered.countDown(); return pending; });
        var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        var annual = java.util.concurrent.CompletableFuture.supplyAsync(() -> selectAnnual(client));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertNull(select(client));
            verify(http).sendAsync(any(), any());
        } finally { pending.complete(response(200, wrapper(seasonOutput("MATCH", "a0", ANNUAL_TITLE, 3)))); }
        assertEquals("a0", annual.get(3, TimeUnit.SECONDS));
    }

    @Test
    void legacySeasonStillRequiresItsExplicitSeasonVideoMarkers() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var client = fixture(http, new ResourceHubProperties(), seasonOutput("MATCH", "s0", ANNUAL_TITLE, 3));
        var encoded = List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("s0", "/牧神记 第3季", List.of("牧神记.S03E01.mkv")));
        assertEquals("s0", client.selectSeason(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, encoded));
        assertNull(client.selectSeason(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, ANNUAL_CANDIDATES));
        assertNull(client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, encoded));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(requests.capture(), any());
        JsonNode payload = mapper.readTree(body(requests.getValue()));
        assertTrue(payload.path("messages").get(0).path("content").asText().contains("SxxEyy"));
        JsonNode evidence = mapper.readTree(payload.path("messages").get(1).path("content").asText());
        assertFalse(evidence.path("target").has("episodeRange"));
    }

    @Test
    void moviePromptMentionsHomophonesWithoutChangingItsResponseIdentity() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var client = fixture(http, new ResourceHubProperties(), output("MATCH", "d0", "什么意思夫妇", 2026, 1));
        assertEquals("d0", client.select("什么意思夫妇", "Mr. & Mrs. Pardon", null, 2026, 1,
                List.of(new QuarkMovieDirectoryAiClient.Candidate("d0", "/S 什庅億偲芙妇", List.of("2026.4K.mkv")))));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(requests.capture(), any());
        JsonNode payload = mapper.readTree(body(requests.getValue()));
        assertTrue(payload.path("messages").get(0).path("content").asText().contains("谐音字"));
        assertEquals(5, payload.path("format").path("properties").size());
    }

    private String seasonOutput(String decision, String id, String title, int season) {
        return mapper.createObjectNode().put("decision", decision).put("directoryId", id).put("expandedTitle", title)
                .put("season", season).toString();
    }
    private String selectAnnual(QuarkMovieDirectoryAiClient client) {
        return client.selectAnnualAnimeSeries(ANNUAL_TITLE, ANNUAL_ENGLISH, null, 2026, 3, 105, 156, ANNUAL_CANDIDATES);
    }

    private QuarkMovieDirectoryAiClient fixture(HttpClient http, ResourceHubProperties properties, String content) throws Exception {
        var reply = java.util.concurrent.CompletableFuture.completedFuture(response(200, wrapper(content)));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(reply);
        return new QuarkMovieDirectoryAiClient(mapper, properties, http);
    }
    private HttpResponse<byte[]> response(int status, String body) {
        @SuppressWarnings("unchecked") HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return response;
    }
    private String wrapper(String content) throws Exception {
        var body = mapper.createObjectNode().put("done", true).put("done_reason", "stop");
        body.putObject("message").put("role", "assistant").put("content", content);
        return body.toString();
    }
    private String output(String decision, String id, String title, int year, int installment) {
        return mapper.createObjectNode().put("decision", decision).put("directoryId", id).put("expandedTitle", title)
                .put("year", year).put("installment", installment).toString();
    }
    private String select(QuarkMovieDirectoryAiClient client) { return client.select(TITLE, ENGLISH, null, 2026, 2, CANDIDATES); }

    private String body(HttpRequest request) throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        var done = new java.util.concurrent.CompletableFuture<Void>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) { byte[] bytes = new byte[buffer.remaining()]; buffer.get(bytes); output.writeBytes(bytes); }
            public void onError(Throwable failure) { done.completeExceptionally(failure); }
            public void onComplete() { done.complete(null); }
        });
        done.get(1, TimeUnit.SECONDS);
        return output.toString(StandardCharsets.UTF_8);
    }
}
