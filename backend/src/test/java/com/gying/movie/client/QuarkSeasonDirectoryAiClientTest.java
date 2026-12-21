package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class QuarkSeasonDirectoryAiClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String CN = "月光骑士";
    private static final String EN = "Moon Knight";
    private static final List<QuarkMovieDirectoryAiClient.SeasonCandidate> CANDIDATES = List.of(
            new QuarkMovieDirectoryAiClient.SeasonCandidate("s0", "/Y 月光骑S 4K",
                    List.of("Moon.Knight.S01E01.mkv", "Moon.Knight.S01E02.mkv")));

    private String output(String decision, String id, String title, int season) {
        return mapper.createObjectNode().put("decision", decision).put("directoryId", id)
                .put("expandedTitle", title).put("season", season).toString();
    }

    private HttpResponse<byte[]> response(String content, boolean openai) {
        var envelope = mapper.createObjectNode();
        if (openai) envelope.putArray("choices").addObject().put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", content);
        else envelope.put("done", true).putObject("message").put("role", "assistant").put("content", content);
        @SuppressWarnings("unchecked") HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(envelope.toString().getBytes(StandardCharsets.UTF_8));
        return response;
    }

    private QuarkMovieDirectoryAiClient client(HttpClient http, ResourceHubProperties properties, String content) {
        boolean openai = "OPENAI".equals(properties.getQuark().getDirectoryAi().getProvider());
        HttpResponse<byte[]> reply = response(content, openai);
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(reply));
        return new QuarkMovieDirectoryAiClient(mapper, properties, http);
    }

    private String select(QuarkMovieDirectoryAiClient client) {
        return client.selectSeason(CN, EN, null, 2022, 1, CANDIDATES);
    }

    @Test void acceptsOnlyAProvidedSeasonCandidateWithTheIndependentFourFieldSchema() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        assertEquals("s0", select(client(http, properties, output("MATCH", "s0", CN, 1))));
        var capture = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(capture.capture(), any());
        var payload = mapper.readTree(body(capture.getValue()));
        assertEquals(List.of("decision", "directoryId", "expandedTitle", "season"),
                mapper.convertValue(payload.path("format").path("required"), List.class));
        assertFalse(payload.path("format").path("properties").has("installment"));
        assertFalse(payload.path("format").path("properties").has("year"));
        assertEquals(List.of(1), mapper.convertValue(payload.path("format").path("properties").path("season").path("enum"), List.class));
        assertTrue(payload.path("messages").get(0).path("content").asText().contains("不可信数据"));
        var input = mapper.readTree(payload.path("messages").get(1).path("content").asText());
        assertEquals(1, input.path("target").path("season").asInt());
        assertEquals(2022, input.path("target").path("year").asInt());
        assertEquals(2, input.path("candidates").get(0).path("videoNames").size());
        assertFalse(body(capture.getValue()).contains("https://pan.quark.cn"));
    }

    @Test void supportsHttpsOpenaiUsingTheSeasonSchemaAndExistingBoundedExchange() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var settings = properties.getQuark().getDirectoryAi();
        settings.setProvider("OPENAI"); settings.setBaseUrl("https://model.example/v1"); settings.setApiKey("test-private-key");
        assertEquals("s0", select(client(http, properties, output("MATCH", "s0", EN, 1))));
        var capture = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(capture.capture(), any());
        assertEquals("Bearer test-private-key", capture.getValue().headers().firstValue("Authorization").orElseThrow());
        var payload = mapper.readTree(body(capture.getValue()));
        assertEquals("tv_season_directory", payload.path("response_format").path("json_schema").path("name").asText());
        assertTrue(payload.path("response_format").path("json_schema").path("strict").asBoolean());
        assertFalse(body(capture.getValue()).contains("test-private-key"));
    }

    @Test void acceptsUnknownAsNoSelection() {
        HttpClient http = mock(HttpClient.class);
        assertNull(select(client(http, new ResourceHubProperties(), output("UNKNOWN", "", "", 1))));
        verify(http, times(1)).sendAsync(any(), any());
    }

    @Test void rejectsWrongSeasonUnknownIdentityMovieSchemaAndInventedScope() {
        for (String answer : List.of(output("MATCH", "s0", CN, 2), output("MATCH", "root", CN, 1),
                output("MATCH", "s0", "Other Show", 1),
                "{\"decision\":\"MATCH\",\"directoryId\":\"s0\",\"expandedTitle\":\"月光骑士\",\"season\":\"1\"}",
                "{\"decision\":\"MATCH\",\"directoryId\":\"s0\",\"expandedTitle\":\"月光骑士\",\"year\":2022,\"installment\":1}",
                "{\"decision\":\"MATCH\",\"directoryId\":\"s0\",\"expandedTitle\":\"月光骑士\",\"season\":1,\"season\":2}",
                output("MATCH", "s0", CN, 1) + " {}")) {
            HttpClient http = mock(HttpClient.class);
            assertNull(select(client(http, new ResourceHubProperties(), answer)), answer);
        }
    }

    @Test void rejectsEveryUnprovedOrConflictingVideoBeforeSendingAnyEvidence() {
        for (String video : List.of("Moon.Knight.E01.mkv", "Moon.Knight.S02E01.mkv",
                "Moon.Knight.S01E01.S02E03.mkv", "Moon.Knight.S01E01.exe")) {
            HttpClient http = mock(HttpClient.class);
            var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
            assertNull(client.selectSeason(CN, EN, null, 2022, 1,
                    List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("s0", "/moon", List.of(video)))), video);
            verifyNoInteractions(http);
        }
    }

    @Test void permitsOptionalYearAndSeparateGivenAliasesWithoutAddingAMovieInstallment() {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var client = client(http, properties, output("MATCH", "s0", "MoonKnight", 1));
        assertEquals("s0", client.selectSeason(CN, EN, "MoonKnight/Marvel Moon Knight", null, 1, CANDIDATES));
    }

    @Test void refusesExcessCandidateOrVideoCountsBeforeAnyHttpCall() {
        HttpClient http = mock(HttpClient.class);
        var client = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), http);
        assertNull(client.selectSeason(CN, EN, null, 2022, 1,
                java.util.Collections.nCopies(9, CANDIDATES.get(0))));
        assertNull(client.selectSeason(CN, EN, null, 2022, 1, List.of(
                new QuarkMovieDirectoryAiClient.SeasonCandidate("s0", "/moon",
                        java.util.Collections.nCopies(9, "Moon.Knight.S01E01.mkv")))));
        verifyNoInteractions(http);
    }

    @Test void selectObfuscatedEpisodeScopeAcceptsBoundedNumberedVideosAndRejectsMoviesOrWrongSeasons() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var properties = new ResourceHubProperties();
        var candidates = List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate(
                "obs0", "/Y 雲X令", List.of("01.mkv", "02 硬字幕.mkv")));
        assertEquals("obs0", client(http, properties, output("MATCH", "obs0", "云初令", 1))
                .selectObfuscatedEpisodeScope("云初令", null, null, 2026, 1, candidates));
        var capture = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(capture.capture(), any());
        var payload = mapper.readTree(body(capture.getValue()));
        assertTrue(payload.path("messages").get(0).path("content").asText().contains("加密目录主片名识别助手"));
        assertEquals(List.of("decision", "directoryId", "expandedTitle", "season"),
                mapper.convertValue(payload.path("format").path("required"), List.class));

        for (String invalid : List.of("Other.Movie.2026.mkv", "Show.S02E01.mkv", "01.exe")) {
            HttpClient rejectedHttp = mock(HttpClient.class);
            var rejectedClient = new QuarkMovieDirectoryAiClient(mapper, new ResourceHubProperties(), rejectedHttp);
            assertNull(rejectedClient.selectObfuscatedEpisodeScope("云初令", null, null, 2026, 1,
                    List.of(new QuarkMovieDirectoryAiClient.SeasonCandidate("obs0", "/Y 雲X令", List.of(invalid)))), invalid);
            verifyNoInteractions(rejectedHttp);
        }
    }

    private String body(HttpRequest request) throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        var done = new CompletableFuture<Void>();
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
