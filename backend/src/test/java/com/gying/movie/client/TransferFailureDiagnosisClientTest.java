package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.TransferFailureDiagnosisClient.Evidence;
import com.gying.movie.client.TransferFailureDiagnosisClient.Reply;
import com.gying.movie.client.TransferFailureDiagnosisClient.Status;
import com.gying.movie.config.ResourceHubProperties;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TransferFailureDiagnosisClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Evidence evidence = new Evidence("QUARK", "SOURCE_DIRECTORY", "500",
            List.of("directory response rejected the session as inactive"));

    @Test
    void usesTheConfiguredModelAndAcceptsOnlyAVerbatimEvidenceProposal() throws Exception {
        var configuration = new ResourceHubProperties.DirectoryAi();
        AtomicReference<HttpRequest> request = new AtomicReference<>();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            request.set(sent);
            return completedOllama("LOGIN_EXPIRED", "session as inactive");
        });

        var result = client.diagnose(evidence);

        assertEquals(Status.ACCEPTED, result.status());
        assertEquals("LOGIN_EXPIRED", result.category());
        assertEquals("session as inactive", result.evidence());
        assertEquals("http://host.docker.internal:21434/api/chat", request.get().uri().toString());
        assertEquals(10, request.get().timeout().orElseThrow().toSeconds());
        var payload = mapper.readTree(body(request.get()));
        assertEquals(configuration.getModel(), payload.path("model").asText());
        assertFalse(payload.path("stream").asBoolean(true));
        assertFalse(payload.path("think").asBoolean(true));
        assertEquals(256, payload.path("options").path("num_predict").asInt());
        assertFalse(payload.path("format").path("additionalProperties").asBoolean(true));
        var input = mapper.readTree(payload.path("messages").get(1).path("content").asText());
        assertEquals(4, input.size());
        assertEquals("QUARK", input.path("provider").asText());
        assertEquals("SOURCE_DIRECTORY", input.path("stage").asText());
        assertEquals("500", input.path("upstreamCode").asText());
        assertTrue(payload.path("messages").get(0).path("content").asText().contains("不决定换账号"));
        assertFalse(request.get().headers().firstValue("Authorization").isPresent());
    }

    @Test
    void supportsExplicitResponsesProtocolWithoutASecondRequest() throws Exception {
        var configuration = new ResourceHubProperties.DirectoryAi();
        configuration.setProvider("OPENAI");
        configuration.setBaseUrl("https://diagnostic.example/v1");
        configuration.setApiFormat("RESPONSES");
        configuration.setApiKey("test-model-key");
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<HttpRequest> request = new AtomicReference<>();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            calls.incrementAndGet();
            request.set(sent);
            var envelope = mapper.createObjectNode().put("status", "completed");
            envelope.putArray("output").addObject().put("type", "message").put("role", "assistant")
                    .putArray("content").addObject().put("type", "output_text").put("text", proposal("LOGIN_EXPIRED", "session as inactive"));
            return CompletableFuture.completedFuture(new Reply(200, envelope.toString().getBytes(StandardCharsets.UTF_8)));
        });

        assertEquals(Status.ACCEPTED, client.diagnose(evidence).status());

        assertEquals(1, calls.get());
        assertTrue(request.get().uri().toString().endsWith("/responses"));
        var payload = mapper.readTree(body(request.get()));
        assertFalse(payload.path("store").asBoolean(true));
        assertTrue(payload.path("input").isArray());
        assertEquals("json_schema", payload.path("text").path("format").path("type").asText());
        assertEquals("Bearer test-model-key", request.get().headers().firstValue("Authorization").orElseThrow());
    }

    @Test
    void supportsChatCompletionsAndJsonObjectWithoutProtocolRetry() throws Exception {
        var configuration = new ResourceHubProperties.DirectoryAi();
        configuration.setProvider("OPENAI");
        configuration.setBaseUrl("https://diagnostic.example/v1");
        configuration.setStructuredMode("JSON_OBJECT");
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<HttpRequest> request = new AtomicReference<>();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            calls.incrementAndGet();
            request.set(sent);
            var response = mapper.createObjectNode();
            response.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                    .put("role", "assistant").put("content", proposal("LOGIN_EXPIRED", "session as inactive"));
            return CompletableFuture.completedFuture(new Reply(200, response.toString().getBytes(StandardCharsets.UTF_8)));
        });

        assertEquals(Status.ACCEPTED, client.diagnose(evidence).status());

        assertEquals(1, calls.get());
        assertTrue(request.get().uri().toString().endsWith("/chat/completions"));
        assertEquals("json_object", mapper.readTree(body(request.get())).path("response_format").path("type").asText());
    }

    @Test
    void aFabricatedQuotationAnUnknownCategoryOrExtraFieldsCannotBecomeAProposal() throws Exception {
        for (String content : List.of(proposal("LOGIN_EXPIRED", "cookie expired"), proposal("UNKNOWN", ""),
                proposal("DELETE_RESOURCE", "session as inactive"), proposal("LOGIN_EXPIRED", "session as inactive") + " {}",
                "{\"category\":\"LOGIN_EXPIRED\",\"category\":\"SOURCE_EXPIRED\",\"evidence\":\"session as inactive\"}",
                "{\"category\":\"LOGIN_EXPIRED\",\"evidence\":\"session as inactive\",\"action\":\"switch account\"}")) {
            AtomicInteger calls = new AtomicInteger();
            var client = new TransferFailureDiagnosisClient(mapper, ResourceHubProperties.DirectoryAi::new, sent -> {
                calls.incrementAndGet();
                return completedOllamaContent(content);
            });

            assertFalse(client.diagnose(evidence).status() == Status.ACCEPTED, content);
            assertEquals(1, calls.get());
        }
    }

    @Test
    void aTimeoutCancelsThePendingTransportAndRetainsAUsableClientForTheNextFailure() {
        var configuration = new ResourceHubProperties.DirectoryAi();
        configuration.setTimeoutSeconds(1);
        var pending = new CompletableFuture<Reply>();
        AtomicInteger calls = new AtomicInteger();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            if (calls.incrementAndGet() == 1) return pending;
            return completedOllama("LOGIN_EXPIRED", "session as inactive");
        });
        long started = System.nanoTime();

        assertEquals(Status.TIMED_OUT, client.diagnose(evidence).status());

        assertTrue(pending.isCancelled());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2200);
        assertEquals(Status.ACCEPTED, client.diagnose(evidence).status());
        assertEquals(2, calls.get());
    }

    @Test
    void anAmbiguousFailureMakesOnlyOneAttemptDespiteConfiguredModelFallbacks() {
        var configuration = new ResourceHubProperties.DirectoryAi();
        configuration.setProvider("OPENAI");
        configuration.setBaseUrl("https://diagnostic.example/v1");
        var backup = new ResourceHubProperties.ApiFallback();
        backup.setBaseUrl("https://other-diagnostic.example/v1");
        configuration.setFallbacks(List.of(backup));
        AtomicInteger calls = new AtomicInteger();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new Reply(503, "{}".getBytes(StandardCharsets.UTF_8)));
        });

        assertEquals(Status.UNAVAILABLE, client.diagnose(evidence).status());
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsCredentialUrlPathAndUnknownMetadataInputBeforeTransport() {
        AtomicInteger calls = new AtomicInteger();
        var client = new TransferFailureDiagnosisClient(mapper, ResourceHubProperties.DirectoryAi::new, sent -> {
            calls.incrementAndGet();
            return completedOllama("LOGIN_EXPIRED", "session as inactive");
        });
        for (String fact : List.of("Cookie: test-session", "UID=123456", "Authorization: Bearer test-session",
                "https://pan.quark.cn/s/private-share", "D:\\private\\folder", "/private/folder", "Ｃookie: test-session")) {
            var input = new Evidence("QUARK", "SOURCE_DIRECTORY", "500", List.of(fact));
            assertEquals(Status.INVALID_RESPONSE, client.diagnose(input).status(), fact);
        }
        assertEquals(Status.INVALID_RESPONSE, client.diagnose(new Evidence("personal-provider", "SOURCE_DIRECTORY", "500", evidence.upstreamMessages())).status());
        assertEquals(Status.INVALID_RESPONSE, client.diagnose(new Evidence("QUARK", "private-stage", "500", evidence.upstreamMessages())).status());
        assertEquals(Status.INVALID_RESPONSE, client.diagnose(new Evidence(null, null, null, null)).status());
        assertEquals(0, calls.get());
    }

    @Test
    void rejectsUnsupportedEndpointsAndDisabledModelsBeforeTransport() {
        AtomicInteger calls = new AtomicInteger();
        var configuration = new ResourceHubProperties.DirectoryAi();
        var client = new TransferFailureDiagnosisClient(mapper, () -> configuration, sent -> {
            calls.incrementAndGet();
            return completedOllama("LOGIN_EXPIRED", "session as inactive");
        });
        configuration.setEnabled(false);
        assertEquals(Status.DISABLED, client.diagnose(evidence).status());
        configuration.setEnabled(true);
        for (String address : List.of("http://remote.example:21434", "http://user@localhost:21434", "http://localhost:21434/?token=test",
                "http://localhost:21434/path", "http://localhost:0")) {
            configuration.setBaseUrl(address);
            assertEquals(Status.INVALID_CONFIGURATION, client.diagnose(evidence).status(), address);
        }
        assertEquals(0, calls.get());
    }

    @Test
    void boundsResponseBytesBeforeBufferingAndRejectsOversizedReplies() {
        var subscriber = new TransferFailureDiagnosisClient.LimitedBodySubscriber();
        AtomicInteger cancelled = new AtomicInteger();
        subscriber.onSubscribe(new Flow.Subscription() {
            public void request(long count) { }
            public void cancel() { cancelled.incrementAndGet(); }
        });
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[16 * 1024 + 1])));
        assertTrue(subscriber.getBody().toCompletableFuture().isCompletedExceptionally());
        assertEquals(1, cancelled.get());
        var client = new TransferFailureDiagnosisClient(mapper, ResourceHubProperties.DirectoryAi::new,
                sent -> CompletableFuture.completedFuture(new Reply(200, new byte[16 * 1024 + 1])));
        assertEquals(Status.INVALID_RESPONSE, client.diagnose(evidence).status());
    }

    @Test
    void doesNotQueueAdditionalInferencesWhileOneDiagnosisIsRunning() throws Exception {
        var pending = new CompletableFuture<Reply>();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        var client = new TransferFailureDiagnosisClient(mapper, ResourceHubProperties.DirectoryAi::new, sent -> {
            calls.incrementAndGet();
            entered.countDown();
            return pending;
        });
        var first = CompletableFuture.supplyAsync(() -> client.diagnose(evidence));
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertEquals(Status.BUSY, client.diagnose(evidence).status());
            assertEquals(1, calls.get());
        } finally { pending.complete(completedOllama("LOGIN_EXPIRED", "session as inactive").join()); }
        assertEquals(Status.ACCEPTED, first.get(2, TimeUnit.SECONDS).status());
    }

    private String proposal(String category, String quotation) {
        return mapper.createObjectNode().put("category", category).put("evidence", quotation).toString();
    }
    private CompletableFuture<Reply> completedOllama(String category, String quotation) { return completedOllamaContent(proposal(category, quotation)); }
    private CompletableFuture<Reply> completedOllamaContent(String content) {
        var wrapper = mapper.createObjectNode().put("done", true).put("done_reason", "stop");
        wrapper.putObject("message").put("role", "assistant").put("content", content);
        return CompletableFuture.completedFuture(new Reply(200, wrapper.toString().getBytes(StandardCharsets.UTF_8)));
    }
    private String body(HttpRequest request) throws Exception {
        var output = new ByteArrayOutputStream();
        var done = new CompletableFuture<Void>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) {
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
            }
            public void onError(Throwable failure) { done.completeExceptionally(failure); }
            public void onComplete() { done.complete(null); }
        });
        done.get(1, TimeUnit.SECONDS);
        return output.toString(StandardCharsets.UTF_8);
    }
}
