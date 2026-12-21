package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AiBridgePollingService {
    private final AiAssistantService assistant;
    private final AiModelSettingsService settings;
    private final AtomicBoolean dispatchQueued = new AtomicBoolean();
    private final ExecutorService dispatcher = createDispatcher();
    private DeferredResult<Map<String, Object>> waiting;
    private JsonNode acknowledgement;
    private boolean closed;

    private static ExecutorService createDispatcher() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "gying-bridge-notification");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public AiBridgePollingService(AiAssistantService assistant, AiModelSettingsService settings) {
        this.assistant = assistant;
        this.settings = settings;
    }

    public synchronized DeferredResult<Map<String, Object>> poll(JsonNode body) {
        if (closed) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AI bridge is stopping");
        if (body == null || !body.isObject() || !body.path("appliedVersion").isIntegralNumber()
                || !body.path("appliedVersion").canConvertToLong() || body.path("appliedVersion").asLong() < 0
                || body.size() != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid bridge acknowledgement");
        }
        if (waiting != null && !waiting.isSetOrExpired()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "A bridge poll is already waiting");
        }
        DeferredResult<Map<String, Object>> result = new DeferredResult<>(12000L);
        Map<String, Object> response = response(body);
        if (response.containsKey("jobId") || ((JsonNode) response.get("settings")).has("profiles")) {
            result.setResult(response);
            return result;
        }
        waiting = result;
        acknowledgement = body.deepCopy();
        result.onTimeout(() -> timeout(result));
        result.onError(error -> release(result));
        result.onCompletion(() -> release(result));
        workAvailable(new AiBridgeWorkAvailable());
        return result;
    }

    private Map<String, Object> response(JsonNode body) {
        JsonNode configuration = settings.synchronizeIfChanged(body);
        Map<String, Object> response;
        if (configuration.has("profiles")) {
            assistant.heartbeat();
            response = new LinkedHashMap<>();
        } else {
            response = new LinkedHashMap<>(assistant.claim(true));
        }
        response.put("pollProtocol", 1);
        response.put("settings", configuration);
        return response;
    }

    private synchronized void timeout(DeferredResult<Map<String, Object>> result) {
        if (waiting != result || closed) return;
        result.setResult(response(acknowledgement));
        release(result);
    }

    private synchronized void release(DeferredResult<Map<String, Object>> result) {
        if (waiting == result) {
            waiting = null;
            acknowledgement = null;
        }
    }

    @EventListener
    public void workAvailable(AiBridgeWorkAvailable event) {
        if (!dispatchQueued.compareAndSet(false, true)) return;
        try {
            dispatcher.execute(() -> {
                dispatchQueued.set(false);
                dispatch();
            });
        } catch (java.util.concurrent.RejectedExecutionException error) {
            dispatchQueued.set(false);
        }
    }

    private synchronized void dispatch() {
        if (closed || waiting == null) return;
        if (waiting.isSetOrExpired()) {
            release(waiting);
            return;
        }
        Map<String, Object> response = response(acknowledgement);
        if (response.containsKey("jobId") || ((JsonNode) response.get("settings")).has("profiles")) {
            DeferredResult<Map<String, Object>> result = waiting;
            result.setResult(response);
            release(result);
        }
    }

    @PreDestroy
    public synchronized void close() {
        closed = true;
        if (waiting != null) {
            waiting.setResult(Map.of("pollProtocol", 1));
            release(waiting);
        }
        dispatcher.shutdown();
    }
}
