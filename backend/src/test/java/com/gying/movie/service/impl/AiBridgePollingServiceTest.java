package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.ResourceHubProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class AiBridgePollingServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final MutableClock clock = new MutableClock();
    private final AiAssistantService queue = new AiAssistantService(mapper, clock);
    private final AiModelSettingsService settings = new AiModelSettingsService(mapper, new ResourceHubProperties(), "", "");
    private final AiBridgePollingService polling = new AiBridgePollingService(queue, settings);

    AiBridgePollingServiceTest() {
        ReflectionTestUtils.setField(queue, "events", (ApplicationEventPublisher) event ->
                polling.workAvailable((AiBridgeWorkAvailable) event));
    }

    @AfterEach
    void close() {
        polling.close();
        queue.close();
        settings.close();
    }

    private ObjectNode acknowledgement(long version) {
        return mapper.createObjectNode().put("appliedVersion", version);
    }

    private Map<String, Object> await(DeferredResult<Map<String, Object>> waiting) throws Exception {
        CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        waiting.setResultHandler(value -> result.complete((Map<String, Object>) value));
        return result.get(3, TimeUnit.SECONDS);
    }

    @Test
    void waitsWithoutClaimingAndWakesImmediatelyWhenAPersistedQuestionArrives() throws Exception {
        var waiting = polling.poll(acknowledgement(0));
        assertFalse(waiting.hasResult());
        String id = (String) queue.submit(1L, mapper.createObjectNode().put("message", "fixture question")).get("jobId");
        var result = await(waiting);
        assertEquals(id, result.get("jobId"));
        assertEquals(1, result.get("attempt"));
        assertEquals("gying", ((JsonNode) result.get("request")).path("scope").asText());
        assertEquals(clock.instant().plusSeconds(45).toString(), result.get("leaseExpiresAt"));
        assertFalse(((JsonNode) result.get("settings")).has("profiles"));
        assertTrue(queue.claim(true).isEmpty());
    }

    @Test
    void returnsAnExistingQuestionWithoutOpeningAnIdleWaiter() throws Exception {
        queue.heartbeat();
        String id = (String) queue.submit(1L, mapper.createObjectNode().put("message", "fixture question")).get("jobId");
        assertEquals(id, await(polling.poll(acknowledgement(0))).get("jobId"));
    }

    @Test
    void changesWakeIdlePollAndUnchangedProfilesAreNotResent() throws Exception {
        var waiting = polling.poll(acknowledgement(0));
        ObjectNode updated = mapper.createObjectNode().put("version", 1);
        updated.putObject("profiles");
        ReflectionTestUtils.setField(settings, "saved", updated);
        polling.workAvailable(new AiBridgeWorkAvailable());
        var result = await(waiting);
        assertEquals(1, ((JsonNode) result.get("settings")).path("version").asInt());
        assertTrue(((JsonNode) result.get("settings")).has("profiles"));
        assertFalse(polling.poll(acknowledgement(1)).hasResult());
    }

    @Test
    void configurationMustBeAcknowledgedBeforeTheNextQuestionIsClaimed() throws Exception {
        queue.heartbeat();
        String id = (String) queue.submit(1L, mapper.createObjectNode().put("message", "fixture question")).get("jobId");
        ObjectNode updated = mapper.createObjectNode().put("version", 1);
        updated.putObject("profiles");
        ReflectionTestUtils.setField(settings, "saved", updated);
        var configuration = await(polling.poll(acknowledgement(0)));
        assertTrue(((JsonNode) configuration.get("settings")).has("profiles"));
        assertFalse(configuration.containsKey("jobId"));
        assertEquals("PENDING", queue.get(1L, id).get("status"));
        var result = await(polling.poll(acknowledgement(1)));
        assertEquals(id, result.get("jobId"));
        assertEquals(1, result.get("attempt"));
    }

    @Test
    void boundsConcurrentWaitersAndValidatesTheAcknowledgement() {
        polling.poll(acknowledgement(0));
        assertEquals(429, assertThrows(ResponseStatusException.class, () -> polling.poll(acknowledgement(0))).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> polling.poll(acknowledgement(-1))).getStatusCode().value());
        assertThrows(ResponseStatusException.class, () -> polling.poll(acknowledgement(0).put("unknown", true)));
        assertThrows(ResponseStatusException.class, () -> polling.poll(mapper.createObjectNode().put("appliedVersion", "0")));
    }

    @Test
    void timeoutRefreshesHeartbeatWithoutChangingTheOfflineThreshold() throws Exception {
        var waiting = polling.poll(acknowledgement(0));
        clock.now = clock.now.plusSeconds(12);
        ReflectionTestUtils.invokeMethod(polling, "timeout", waiting);
        assertFalse(await(waiting).containsKey("jobId"));
        assertEquals(true, queue.availability().get("available"));
        clock.now = clock.now.plusSeconds(15);
        assertEquals(false, queue.availability().get("available"));
        assertFalse(polling.poll(acknowledgement(0)).hasResult());
    }

    @Test
    void closingReleasesWaitersAndDoesNotConsumeAQuestionAfterCancellation() throws Exception {
        var waiting = polling.poll(acknowledgement(0));
        ReflectionTestUtils.invokeMethod(polling, "release", waiting);
        queue.submit(1L, mapper.createObjectNode().put("message", "fixture question"));
        assertEquals("PENDING", queue.get(1L, (String) queue.submit(1L, mapper.createObjectNode().put("message", "fixture question")).get("jobId")).get("status"));
        var claimed = queue.claim(true);
        assertEquals(1, claimed.get("attempt"));
        var next = polling.poll(acknowledgement(0));
        polling.close();
        assertEquals(1, await(next).get("pollProtocol"));
        assertEquals(503, assertThrows(ResponseStatusException.class, () -> polling.poll(acknowledgement(0))).getStatusCode().value());
    }

    private static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
}
