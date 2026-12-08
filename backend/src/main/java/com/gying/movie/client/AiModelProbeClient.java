package com.gying.movie.client;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AiModelProbeClient {
    private static final int LIMIT = 1024 * 1024;
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
    private final ObjectMapper mapper;
    private final String localHost;
    private final Duration timeout;
    private final Semaphore active = new Semaphore(1);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Autowired
    public AiModelProbeClient(ObjectMapper mapper,
            @Value("${APP_AI_MODEL_TEST_LOCAL_HOST:host.docker.internal}") String localHost) {
        this(mapper, localHost, Duration.ofSeconds(30));
    }

    AiModelProbeClient(ObjectMapper mapper, String localHost, Duration timeout) {
        this.mapper = mapper; this.localHost = localHost; this.timeout = timeout;
    }

    public ObjectNode test(JsonNode configuration) {
        if (!active.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "正在测试模型，请稍后再试");
        long started = System.nanoTime();
        var status = new AtomicInteger();
        var result = mapper.createObjectNode().put("ok", false).put("testedAt", Instant.now().toString())
                .put("version", configuration.path("version").asLong()).put("role", configuration.path("role").asText())
                .put("siteId", configuration.path("siteId").asText()).put("label", configuration.path("label").asText())
                .put("model", configuration.path("model").asText()).putNull("httpStatus");
        try {
            URI base = URI.create(configuration.path("baseUrl").asText());
            result.put("host", base.getHost());
            if (!"directory".equals(configuration.path("role").asText()) && LOOPBACK.contains(base.getHost()))
                base = new URI(base.getScheme(), null, localHost, base.getPort(), base.getPath(), null, null);
            boolean api = "OPENAI".equals(configuration.path("provider").asText());
            boolean embedding = "embedding".equals(configuration.path("role").asText());
            boolean structured = Set.of("directory", "research").contains(configuration.path("role").asText());
            String format = api ? configuration.path("apiFormat").asText("AUTO") : "OLLAMA";
            String secret = configuration.path("apiKey").asText();
            if (!configuration.path("apiKeyFile").asText().isBlank()) {
                Path file = Path.of(configuration.path("apiKeyFile").asText());
                if (!Files.isRegularFile(file) || Files.size(file) > 8192) throw new IOException();
                secret = Files.readString(file, StandardCharsets.UTF_8).strip();
            }
            if (secret.length() > 4096 || secret.chars().anyMatch(character -> character < 33 || character > 126))
                throw new IOException();
            ObjectNode payload = payload(configuration.path("model").asText(), api, embedding, structured,
                    configuration.path("structuredMode").asText("JSON_SCHEMA"));
            String prefix = api ? base.getPath().replaceAll("/+$", "") : "";
            if (api && prefix.isEmpty()) prefix = "/v1";
            long deadline = started + timeout.toNanos();
            for (int attempt = 0; attempt < 2; attempt++) {
                boolean responses = api && !embedding && "RESPONSES".equals(format);
                String route = embedding ? api ? "/embeddings" : "/api/embed"
                        : api ? responses ? "/responses" : "/chat/completions" : "/api/chat";
                URI endpoint = new URI(base.getScheme(), null, base.getHost(), base.getPort(), prefix + route, null, null);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new java.net.http.HttpTimeoutException("timeout");
                var builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining))
                        .header("Content-Type", "application/json").header("User-Agent", "GYing-Movie/1.0");
                if (!secret.isBlank()) builder.header("Authorization", "Bearer " + secret);
                builder.POST(HttpRequest.BodyPublishers.ofString((responses ? DirectoryResponsesProtocol.request(payload) : payload).toString()));
                result.put("apiFormat", api && !embedding
                        ? responses ? "RESPONSES" : "CHAT_COMPLETIONS" : embedding && api ? "EMBEDDINGS" : "OLLAMA");
                HttpResponse<byte[]> response = send(builder.build(), remaining, status);
                JsonNode body = null;
                try { body = read(response.body()); } catch (IOException invalid) { }
                if (response.statusCode() == 400 && api && !embedding && "AUTO".equals(format)
                        && body != null && DirectoryResponsesProtocol.required(body)) {
                    format = "RESPONSES"; continue;
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300)
                    return failure(result, "MODEL_HTTP_ERROR", "该站点返回 HTTP " + response.statusCode()
                            + "；401/403请核对站点权限、密钥和模型授权。本次不切换其他站点。");
                if (body == null || !body.isObject() || body.hasNonNull("error"))
                    return failure(result, "MODEL_RESPONSE_INVALID", "模型未返回有效响应，上游原始正文已隐藏");
                if (embedding) {
                    JsonNode vectors = api ? body.path("data") : body.path("embeddings");
                    JsonNode vector = vectors.isArray() && vectors.size() == 1
                            ? api ? vectors.get(0).path("embedding") : vectors.get(0) : null;
                    if (vector == null || !vector.isArray() || vector.size() < 32 || vector.size() > 4096
                            || api && vectors.get(0).path("index").asInt(-1) != 0)
                        return failure(result, "EMBEDDING_RESPONSE_INVALID", "向量响应数量或维度无效");
                    for (JsonNode value : vector) if (!value.isNumber() || !Double.isFinite(value.asDouble()))
                        return failure(result, "EMBEDDING_RESPONSE_INVALID", "向量包含无效数值");
                    return result.put("ok", true).put("dimensions", vector.size()).put("message", "向量生成成功；未写入或重建索引");
                }
                JsonNode normalized = responses ? DirectoryResponsesProtocol.response(body) : body;
                if (normalized == null || !api && (!body.path("done").asBoolean() || "length".equals(body.path("done_reason").asText())))
                    return failure(result, "MODEL_OUTPUT_TRUNCATED", "模型回答未完成、被拒绝或被截断");
                JsonNode message;
                if (api) {
                    JsonNode choices = normalized.path("choices");
                    if (!choices.isArray() || choices.size() != 1 || !"stop".equals(choices.get(0).path("finish_reason").asText()))
                        return failure(result, "MODEL_RESPONSE_INVALID", "模型未完成测试回答");
                    message = choices.get(0).path("message");
                } else message = normalized.path("message");
                if (!"assistant".equals(message.path("role").asText()) || !message.path("content").isTextual())
                    return failure(result, "MODEL_RESPONSE_INVALID", "模型助手消息格式无效");
                String text = message.path("content").asText().replaceAll("(?s)<think>.*?</think>", "").trim();
                boolean correct = structured ? correctJson(text) : "323".equals(text);
                if (!correct) return failure(result, "MODEL_TEST_MISMATCH", "已收到回答，但未通过固定测试内容校验");
                return result.put("ok", true).put("answer", structured ? "{\"answer\":323}" : "323")
                        .put("message", structured ? "结构化测试通过；不代表复杂影视查询已验证" : "基本请求测试通过；不代表复杂查询或工具链路已验证");
            }
            return failure(result, "MODEL_RESPONSE_INVALID", "模型协议测试未完成");
        } catch (java.net.http.HttpTimeoutException | TimeoutException timedOut) {
            return failure(result, "TIMEOUT", "该站点测试超过30秒；本次不切换备用站点");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException)
                return failure(result, "TIMEOUT", "该站点测试超过30秒；本次不切换备用站点");
            if (cause instanceof ResponseLimitException)
                return failure(result, "MODEL_RESPONSE_INVALID", "模型响应超过大小限制");
            return failure(result, "MODEL_UNAVAILABLE", "模型连接不可用；详细敏感信息已隐藏");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failure(result, "CANCELLED", "模型测试已中断");
        } catch (Exception failure) {
            return failure(result, "MODEL_UNAVAILABLE", "模型连接或密钥文件不可用；详细敏感信息已隐藏");
        } finally {
            if (status.get() > 0) result.put("httpStatus", status.get());
            result.put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            active.release();
        }
    }

    private HttpResponse<byte[]> send(HttpRequest request, long budget, AtomicInteger status)
            throws ExecutionException, InterruptedException, TimeoutException {
        var pending = http.sendAsync(request, info -> {
            status.set(info.statusCode());
            return new LimitedBodySubscriber();
        });
        try { return pending.get(budget, TimeUnit.NANOSECONDS); }
        finally { if (!pending.isDone()) pending.cancel(true); }
    }

    private ObjectNode payload(String model, boolean api, boolean embedding, boolean structured, String mode) {
        var payload = mapper.createObjectNode().put("model", model);
        if (embedding) {
            payload.putArray("input").add("科幻电影测试");
            if (api) payload.put("encoding_format", "float");
            else payload.put("truncate", false).put("keep_alive", 0).putObject("options").put("num_gpu", 0).put("num_ctx", 4096);
            return payload;
        }
        payload.put("stream", false);
        payload.putArray("messages").addObject().put("role", "user").put("content", structured
                ? "计算17乘以19，只返回JSON对象，格式为{\"answer\":计算结果}。" : "计算17乘以19，只给数字。");
        var schema = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("answer");
        schema.putObject("properties").putObject("answer").put("type", "integer");
        if (api) {
            payload.put("max_tokens", 256).put("temperature", 0);
            if (structured) {
                var format = payload.putObject("response_format").put("type", "JSON_OBJECT".equals(mode) ? "json_object" : "json_schema");
                if (!"JSON_OBJECT".equals(mode)) format.putObject("json_schema").put("name", "model_test").put("strict", true).set("schema", schema);
            }
        } else {
            payload.put("think", false).put("keep_alive", "10m").putObject("options").put("num_ctx", 4096).put("num_predict", 256).put("temperature", 0);
            if (structured) payload.set("format", schema);
        }
        return payload;
    }

    private JsonNode read(byte[] bytes) throws IOException {
        try (var parser = mapper.getFactory().createParser(bytes)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode result = mapper.readTree(parser);
            if (parser.nextToken() != null) throw new IOException();
            return result;
        }
    }

    private boolean correctJson(String text) {
        try {
            JsonNode answer = read(text.getBytes(StandardCharsets.UTF_8));
            return answer != null && answer.isObject() && answer.size() == 1
                    && answer.path("answer").isIntegralNumber() && answer.path("answer").canConvertToInt()
                    && answer.path("answer").asInt() == 323;
        } catch (IOException invalid) { return false; }
    }

    private ObjectNode failure(ObjectNode result, String code, String message) {
        return result.put("ok", false).put("errorCode", code).put("message", message);
    }

    private static final class ResponseLimitException extends IOException { }

    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription incoming) {
            if (subscription != null) { incoming.cancel(); return; }
            subscription = incoming; subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > LIMIT - bytes.size()) {
                    subscription.cancel(); result.completeExceptionally(new ResponseLimitException()); return;
                }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
