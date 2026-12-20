package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.config.SharedHttpClients;
import com.gying.movie.utils.GuangyaShareLinks;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Native consumer API; no automatic replays of writes with an unknown remote outcome. */
@Component
public class GuangyaWebClient {
    private static final Logger LOG = LoggerFactory.getLogger(GuangyaWebClient.class);
    private static final String TASK_STATUS_STAGE = "GET_TASK_STATUS";
    private static final String API = "https://api.guangyapan.com";
    private static final String ACCOUNT = "https://account.guangyapan.com";
    private static final int MAX_RESPONSE = 4 * 1024 * 1024;
    private static final int PAGE_SIZE = 100;
    private static final Set<String> READ_PATHS = Set.of("/userres/v1/file/get_file_list",
            "/userres/v1/file/get_file_detail", "/userres/v1/get_task_status", "/userres/v1/get_share_list",
            "/userres/v1/get_share_access_token", "/userres/v1/get_share_page_files_list",
            "/userres/v1/get_share_summary", "/userres/v1/get_share_file_detail", "/userres/v1/get_res_download_url");
    private static final Set<String> WRITE_PATHS = Set.of("/userres/v1/file/create_dir",
            "/userres/v1/restore_share", "/userres/v1/share_file", "/userres/v1/delete_share",
            "/userres/v1/file/delete_file", "/userres/v1/file/recycle_file");
    private static final Set<String> ANONYMOUS_PATHS = Set.of("/userres/v1/get_share_access_token",
            "/userres/v1/get_share_page_files_list", "/userres/v1/get_share_summary",
            "/userres/v1/get_share_file_detail");
    private final GuangyaProperties properties;
    private final GuangyaSessionVault vault;
    private final ObjectMapper mapper;
    private final Transport transport;
    private final ThreadLocal<Long> operationDeadlineNanos = new ThreadLocal<>();
    private final String anonymousDeviceId = UUID.randomUUID().toString().replace("-", "");
    private volatile String verifiedAccessToken;
    private volatile String verifiedAccountUid;

    @Autowired
    public GuangyaWebClient(GuangyaProperties properties, GuangyaSessionVault vault, ObjectMapper mapper) {
        this(properties, vault, mapper, new JdkTransport());
    }
    public GuangyaWebClient(GuangyaProperties properties, GuangyaSessionVault vault,
            ObjectMapper mapper, Transport transport) {
        this.properties = properties; this.vault = vault; this.mapper = mapper; this.transport = transport;
    }

    public enum Outcome { REJECTED, UNKNOWN, AUTH_UNAVAILABLE }
    public static final class ActionException extends RuntimeException {
        private final Outcome outcome;
        private final Integer code;
        private final String stage;
        private ActionException(Outcome outcome, String stage, Integer code) {
            super("GUANGYA_" + outcome.name() + "_" + stage + (code == null ? "" : "_CODE_" + code));
            this.outcome = outcome; this.code = code; this.stage = stage;
        }
        public boolean unknown() { return outcome == Outcome.UNKNOWN; }
        public boolean authUnavailable() { return outcome == Outcome.AUTH_UNAVAILABLE; }
        public boolean retryable() { return false; }
        public Integer code() { return code; }
        public String stage() { return stage; }
        public Outcome outcome() { return outcome; }
    }
    public record WebResponse(int status, byte[] body) {
        @Override public String toString() { return "GuangyaWebResponse[redacted]"; }
    }
    @FunctionalInterface public interface Transport {
        WebResponse exchange(HttpRequest request) throws IOException, InterruptedException;
    }
    static final class JdkTransport implements Transport {
        private final java.util.function.Supplier<HttpClient> clientSupplier;
        JdkTransport() {
            this.clientSupplier = () -> SharedHttpClients.get(
                    Duration.ofSeconds(15), HttpClient.Redirect.NEVER, false);
        }
        JdkTransport(HttpClient client) { this.clientSupplier = () -> client; }
        @Override public WebResponse exchange(HttpRequest request) throws IOException, InterruptedException {
            var pending = clientSupplier.get().sendAsync(request, ignored -> new LimitedBodySubscriber(MAX_RESPONSE));
            try {
                HttpResponse<byte[]> response = pending.get(request.timeout().orElse(Duration.ofSeconds(20)).toNanos(),
                        java.util.concurrent.TimeUnit.NANOSECONDS);
                return new WebResponse(response.statusCode(), response.body());
            } catch (java.util.concurrent.TimeoutException ignored) {
                pending.cancel(true); throw new IOException("Guangya complete response timed out");
            } catch (java.util.concurrent.ExecutionException ignored) {
                pending.cancel(true); throw new IOException("Guangya complete response is unavailable");
            } catch (InterruptedException interrupted) {
                pending.cancel(true); throw interrupted;
            }
        }
    }

    /** Cancels an oversized stream before an unbounded body can be retained. */
    static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final long limit;
        private java.util.concurrent.Flow.Subscription subscription;
        private long received;
        private boolean failed;
        LimitedBodySubscriber(long limit) { this.limit = limit; }
        public java.util.concurrent.CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
            subscription = value; delegate.onSubscribe(value);
        }
        public void onNext(List<java.nio.ByteBuffer> buffers) {
            if (failed) return;
            long batch = 0; for (var buffer : buffers) batch += buffer.remaining();
            if (batch > limit - received) {
                failed = true; subscription.cancel(); delegate.onError(new IOException("Guangya response exceeds bound")); return;
            }
            received += batch; delegate.onNext(buffers);
        }
        public void onError(Throwable error) { if (!failed) { failed = true; delegate.onError(error); } }
        public void onComplete() { if (!failed) delegate.onComplete(); }
    }

    /** Epoch deadline is converted once to monotonic time and is local to the worker thread. */
    public void setOperationDeadline(long epochMillis) {
        long now = System.currentTimeMillis();
        long remaining = epochMillis <= now ? 0 : Math.min(epochMillis - now, 15L * 60 * 1000);
        operationDeadlineNanos.set(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining));
    }
    public void clearOperationDeadline() { operationDeadlineNanos.remove(); }

    private Duration requestTimeout(String stage) {
        long configured = java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.max(1, Math.min(60, properties.getTimeoutSeconds())));
        Long deadline = operationDeadlineNanos.get();
        if (deadline == null) return Duration.ofNanos(configured);
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw failure(Outcome.REJECTED, stage + "_DEADLINE", null);
        return Duration.ofNanos(Math.min(configured, remaining));
    }

    /** Admission is checked by QQ service, so pausing admission still permits draining old cleanup. */
    public boolean isReady() {
        try {
            GuangyaSessionVault.Session session = vault.read();
            return session != null && (session.expiresAt() > Instant.now().getEpochSecond() + 30
                    || session.refreshToken() != null);
        } catch (RuntimeException ignored) { return false; }
    }
    public String accountId() { return session().uid(); }
    public String deviceId() { return session().deviceId(); }
    public ObjectNode object() { return mapper.createObjectNode(); }

    public JsonNode call(String path, JsonNode body) {
        checkPath(path, false);
        GuangyaSessionVault.Session before = session();
        boolean write = WRITE_PATHS.contains(path);
        if (write) before = verifiedForWrite(before);
        WebResponse response = exchange(API + path, body, before, false, write, stage(path));
        JsonNode root = response.status() == 401 ? object() : json(response, write, stage(path));
        if (response.status() == 401 || businessCodeEquals(root, 117)) {
            logTaskStatusRejection(stage(path), response.status(), response.status() == 401 ? null : root, "AUTH_REFRESH_REQUIRED");
            GuangyaSessionVault.Session updated = refresh(before);
            if (write) updated = verifiedForWrite(updated);
            response = exchange(API + path, body, updated, false, write, stage(path));
            root = response.status() == 401 ? object() : json(response, write, stage(path));
            if (response.status() == 401 || businessCodeEquals(root, 117))
                throw responseFailure(Outcome.AUTH_UNAVAILABLE, stage(path), 117, response.status(),
                        response.status() == 401 ? null : root, "AUTH_REJECTED");
        }
        return parseBusiness(path, response.status(), root);
    }

    public JsonNode anonymousCall(String path, JsonNode body) {
        checkPath(path, true);
        WebResponse response = exchange(API + path, body, null, false, false, stage(path));
        return parseBusiness(path, response.status(), json(response, false, stage(path)));
    }

    public synchronized void verifyAccount() {
        GuangyaSessionVault.Session before = session();
        WebResponse response = exchange(ACCOUNT + "/v1/user/me", null, before, true, false, "ACCOUNT_INFO");
        JsonNode root = response.status() == 401 ? object() : json(response, false, "ACCOUNT_INFO");
        if (response.status() == 401 || businessCodeEquals(root, 117)) {
            before = refresh(before);
            response = exchange(ACCOUNT + "/v1/user/me", null, before, true, false, "ACCOUNT_INFO");
            root = response.status() == 401 ? object() : json(response, false, "ACCOUNT_INFO");
        }
        if (response.status() != 200 || explicitError(root) || !successfulCode(root)) throw failure(Outcome.AUTH_UNAVAILABLE, "ACCOUNT_INFO", null);
        JsonNode data = root.path("data").isObject() ? root.path("data") : root;
        if (explicitError(data) || !successfulCode(data) || !data.hasNonNull("sub") || !before.uid().equals(data.get("sub").asText())) {
            throw failure(Outcome.AUTH_UNAVAILABLE, "ACCOUNT_IDENTITY", null);
        }
        verifiedAccountUid = before.uid(); verifiedAccessToken = before.accessToken();
    }

    public List<JsonNode> listOwned(String parentId, boolean trash) {
        requireOpaque(parentId, 1024, true, "DIRECTORY_INPUT");
        List<JsonNode> result = new ArrayList<>(); Set<String> seen = new LinkedHashSet<>();
        for (int page = 0; page < maxPages(); page++) {
            ObjectNode body = object().put("parentId", parentId).put("page", page).put("pageSize", PAGE_SIZE)
                    .put("orderBy", 12).put("sortType", 1);
            if (trash) body.put("dirType", 4);
            JsonNode data = call("/userres/v1/file/get_file_list", body);
            List<JsonNode> rows = entries(data, "fileId", "OWNED_LIST");
            addUnique(result, seen, rows, "fileId", "OWNED_LIST");
            if (finishedPage(data, rows.size(), result.size(), "OWNED_LIST")) return List.copyOf(result);
        }
        throw failure(Outcome.REJECTED, "OWNED_LIST_BOUND", null);
    }

    public List<JsonNode> listOwnShares() {
        List<JsonNode> result = new ArrayList<>(); Set<String> seen = new LinkedHashSet<>();
        for (int page = 0; page < maxPages(); page++) {
            JsonNode data = call("/userres/v1/get_share_list", object().put("page", page).put("pageSize", PAGE_SIZE));
            List<JsonNode> rows = entries(data, "id", "OWN_SHARE_LIST");
            addUnique(result, seen, rows, "id", "OWN_SHARE_LIST");
            if (finishedPage(data, rows.size(), result.size(), "OWN_SHARE_LIST")) return List.copyOf(result);
        }
        throw failure(Outcome.REJECTED, "OWN_SHARE_LIST_BOUND", null);
    }

    /** share_file.shareId is a record ID on current consumer API, not necessarily the public URL ID. */
    public JsonNode canonicalCreatedShare(String returnedId, String expectedTitle) {
        requireOpaque(returnedId, 1024, false, "OWN_SHARE_CONFIRM");
        if (expectedTitle == null || expectedTitle.isEmpty() || expectedTitle.length() > 500
                || expectedTitle.chars().anyMatch(c -> c < 32 || c == 127)) throw failure(Outcome.UNKNOWN, "OWN_SHARE_CONFIRM", null);
        List<JsonNode> matches;
        try {
            matches = listOwnShares().stream().filter(row -> expectedTitle.equals(row.path("title").asText())
                    && (returnedId.equals(row.path("id").asText()) || returnedId.equals(row.path("shareId").asText()))).toList();
        } catch (RuntimeException ignored) { throw failure(Outcome.UNKNOWN, "OWN_SHARE_CONFIRM", null); }
        if (matches.size() != 1) throw failure(Outcome.UNKNOWN, "OWN_SHARE_CONFIRM", null);
        JsonNode found = matches.get(0);
        try {
            if (!nonemptyText(found, "shareId") || !nonemptyText(found, "id")
                    || !found.path("shareId").asText().equals(shareId(found.path("shareUrl").asText()))) {
                throw failure(Outcome.UNKNOWN, "OWN_SHARE_CONFIRM", null);
            }
        } catch (RuntimeException ignored) { throw failure(Outcome.UNKNOWN, "OWN_SHARE_CONFIRM", null); }
        return found;
    }

    public List<JsonNode> listShare(String shareId, String code, String parentId) {
        requireOpaque(shareId, 1024, false, "SHARE_INPUT");
        requireOpaque(code == null ? "" : code, 128, true, "SHARE_INPUT");
        ObjectNode body = object().put("shareId", shareId);
        if (code != null && !code.isEmpty()) body.put("code", code);
        JsonNode access = anonymousCall("/userres/v1/get_share_access_token", body);
        return listShareChildren(access.path("accessToken").asText(), parentId);
    }

    /** Cursor is authoritative; absence of hasMore does not terminate a populated page. */
    public List<JsonNode> listShareChildren(String accessToken, String parentId) {
        requireOpaque(accessToken, 32768, false, "SHARE_INPUT");
        requireOpaque(parentId, 1024, true, "SHARE_INPUT");
        List<JsonNode> result = new ArrayList<>(); Set<String> ids = new LinkedHashSet<>();
        Set<String> cursors = new LinkedHashSet<>(); JsonNode cursor = null;
        for (int page = 0; page < maxPages(); page++) {
            ObjectNode body = object().put("accessToken", accessToken).put("parentId", parentId)
                    .put("page", page).put("pageSize", PAGE_SIZE);
            if (cursor != null) body.set("cursor", cursor);
            JsonNode data = anonymousCall("/userres/v1/get_share_page_files_list", body);
            List<JsonNode> rows = entries(data, "fileId", "SHARE_LIST");
            addUnique(result, ids, rows, "fileId", "SHARE_LIST");
            Long total = total(data, "SHARE_LIST");
            JsonNode more = data.get("hasMore");
            if (more != null && !more.isNull() && !more.isBoolean()) throw failure(Outcome.REJECTED, "SHARE_LIST_SCHEMA", null);
            if (rows.isEmpty()) {
                if (total != null && result.size() < total || more != null && more.asBoolean()) throw failure(Outcome.REJECTED, "SHARE_LIST_INCOMPLETE", null);
                return List.copyOf(result);
            }
            if (more != null && more.isBoolean() && !more.asBoolean() && total != null && result.size() < total) {
                throw failure(Outcome.REJECTED, "SHARE_LIST_INCOMPLETE", null);
            }
            if (total != null && result.size() >= total || more != null && more.isBoolean() && !more.asBoolean()) return List.copyOf(result);
            JsonNode next = data.get("cursor");
            if (next != null && !next.isNull() && !(next.isTextual()
                    || next.isIntegralNumber() && next.canConvertToLong() && next.asLong() >= 0)) {
                throw failure(Outcome.REJECTED, "SHARE_CURSOR_SCHEMA", null);
            }
            String value = next == null ? "" : next.asText("");
            if (value.isEmpty()) {
                if (total != null && result.size() < total || more != null && more.asBoolean()
                        || total == null && (more == null || more.isNull()) && rows.size() >= PAGE_SIZE) throw failure(Outcome.REJECTED, "SHARE_LIST_INCOMPLETE", null);
                return List.copyOf(result);
            }
            requireOpaque(value, 8192, false, "SHARE_CURSOR_SCHEMA");
            String signature = (next.isTextual() ? "TEXT:" : "INTEGER:") + value;
            if (!cursors.add(signature)) throw failure(Outcome.REJECTED, "SHARE_CURSOR_REPEATED", null);
            cursor = next.deepCopy();
        }
        throw failure(Outcome.REJECTED, "SHARE_LIST_BOUND", null);
    }

    public static String shareId(String value) {
        URI uri = sourceUri(value);
        return uri.getRawPath().replaceAll("/$", "").substring(3);
    }
    public static String canonicalSourceUrl(String value) {
        URI uri = sourceUri(value);
        String query = uri.getRawQuery();
        return "https://www.guangyapan.com" + uri.getRawPath() + (query == null ? "" : "?" + query);
    }
    private static URI sourceUri(String value) {
        if (!GuangyaShareLinks.valid(value)) throw failure(Outcome.REJECTED, "SOURCE_URL", null);
        URI uri = URI.create(value.trim());
        if (uri.getRawFragment() != null && !uri.getRawFragment().isEmpty() && !"/share".equals(uri.getRawFragment())) {
            throw failure(Outcome.REJECTED, "SOURCE_URL", null);
        }
        return uri;
    }

    public JsonNode parseBusiness(String path, int status, JsonNode root) {
        boolean write = WRITE_PATHS.contains(path); String stage = stage(path);
        if (status != 200) {
            Outcome outcome = status == 401 ? Outcome.AUTH_UNAVAILABLE
                    : write && (status >= 500 || status >= 300 && status < 400) ? Outcome.UNKNOWN : Outcome.REJECTED;
            throw responseFailure(outcome, stage, null, status, root, "HTTP_STATUS");
        }
        if (root == null || !root.isObject())
            throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, status, root, "ROOT_TYPE");
        JsonNode code = root.get("code");
        if (code != null && !code.isNull()) {
            if (!code.isNumber())
                throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, status, root, "BUSINESS_CODE_TYPE");
            if (code.decimalValue().signum() != 0)
                throw responseFailure(Outcome.REJECTED, stage, code.canConvertToInt() ? code.asInt() : null, status, root, "BUSINESS_CODE_NONZERO");
        }
        if (explicitError(root)) throw responseFailure(Outcome.REJECTED, stage, null, status, root, "ROOT_ERROR_FIELDS");
        JsonNode data = root.get("data");
        if (data == null || data.isNull()) data = root;
        if (!data.isObject() || explicitError(data))
            throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, status, root,
                    !data.isObject() ? "DATA_TYPE" : "DATA_ERROR_FIELDS");
        String action = path.substring(path.lastIndexOf('/') + 1);
        boolean valid;
        switch (action) {
            case "get_file_list", "get_share_list", "get_share_page_files_list" -> {
                if (root.path("data").isObject() && root.path("data").isEmpty() && "success".equals(root.path("msg").asText())) {
                    return object().set("list", mapper.createArrayNode());
                }
                valid = data.path("list").isArray();
            }
            case "get_file_detail" -> valid = data.path("fileInfo").isObject() || data.path("file").isObject()
                    || nonemptyText(data, "fileId") && nonemptyText(data, "fileName");
            case "get_share_access_token" -> valid = nonemptyText(data, "accessToken");
            case "get_task_status" -> valid = data.path("status").isIntegralNumber() && data.path("status").canConvertToInt()
                    && !explicitError(data.get("detail"));
            case "delete_file", "recycle_file", "restore_share" -> valid = data.has("taskId") && data.get("taskId").isTextual();
            case "create_dir" -> valid = nonemptyText(data, "fileId");
            case "share_file" -> valid = nonemptyText(data, "shareId");
            case "delete_share" -> {
                valid = "success".equals(root.path("msg").asText()) || root.has("data");
                if (valid && data == root) return object();
            }
            case "get_share_summary", "get_share_file_detail" -> valid = !data.isEmpty() && data != root;
            case "get_res_download_url" -> valid = data.has("url") || data.has("downloadUrl") || data.has("urls") || data.has("list");
            default -> valid = false;
        }
        if (!valid) throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, status, root, "OPERATION_SCHEMA");
        return data;
    }

    private static ActionException responseFailure(Outcome outcome, String stage, Integer code,
            Integer httpStatus, JsonNode root, String reason) {
        logTaskStatusRejection(stage, httpStatus, root, reason);
        return failure(outcome, stage, code);
    }

    /** Report only bounded structure and numeric codes, never upstream text or request identities. */
    private static void logTaskStatusRejection(String stage, Integer httpStatus, JsonNode root, String reason) {
        if (!TASK_STATUS_STAGE.equals(stage)) return;
        JsonNode code = root == null ? null : root.get("code");
        JsonNode data = root == null ? null : root.get("data");
        JsonNode effective = data == null || data.isNull() ? root : data;
        JsonNode status = effective == null ? null : effective.get("status");
        JsonNode detail = effective == null ? null : effective.get("detail");
        boolean validCode = code != null && code.isIntegralNumber() && code.canConvertToInt();
        LOG.warn("event=guangya_task_status_response_rejected reason={} http_status={} business_code_present={} business_code_type={} business_code_numeric={} business_code_valid_integer={} business_code={} root_type={} data_type={} status_present={} status_type={} root_error_fields={} data_error_fields={} detail_type={} detail_error_fields={} detail_explicit_error={}",
                reason, httpStatus, root == null ? null : code != null, nodeType(code), code != null && code.isNumber(),
                validCode, validCode ? code.intValue() : null, root == null ? "UNAVAILABLE" : nodeType(root),
                root == null ? "UNAVAILABLE" : nodeType(data), effective == null ? null : status != null,
                effective == null ? "UNAVAILABLE" : nodeType(status), errorFieldTypes(root), errorFieldTypes(effective),
                effective == null ? "UNAVAILABLE" : nodeType(detail), errorFieldTypes(detail), explicitError(detail));
    }

    private static String nodeType(JsonNode value) { return value == null ? "ABSENT" : value.getNodeType().name(); }
    private static List<String> errorFieldTypes(JsonNode value) {
        List<String> fields = new ArrayList<>();
        if (value != null && value.isObject()) for (String key : List.of("error", "error_code", "error_description"))
            if (value.has(key)) fields.add(key + ":" + nodeType(value.get(key)));
        return fields;
    }

    private GuangyaSessionVault.Session verifiedForWrite(GuangyaSessionVault.Session value) {
        if (!value.uid().equals(verifiedAccountUid) || !value.accessToken().equals(verifiedAccessToken)) verifyAccount();
        GuangyaSessionVault.Session latest = session();
        if (!latest.uid().equals(verifiedAccountUid) || !latest.accessToken().equals(verifiedAccessToken)) {
            throw failure(Outcome.AUTH_UNAVAILABLE, "ACCOUNT_IDENTITY", null);
        }
        return latest;
    }

    private GuangyaSessionVault.Session session() {
        GuangyaSessionVault.Session current;
        try { current = vault.read(); } catch (RuntimeException ignored) { throw failure(Outcome.AUTH_UNAVAILABLE, "SESSION", null); }
        if (current == null) throw failure(Outcome.AUTH_UNAVAILABLE, "SESSION", null);
        return current.expiresAt() <= Instant.now().getEpochSecond() + 30 ? refresh(current) : current;
    }

    private GuangyaSessionVault.Session refresh(GuangyaSessionVault.Session rejected) {
        synchronized (vault) {
            GuangyaSessionVault.Session current;
            try { current = vault.read(); } catch (RuntimeException ignored) { throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH", null); }
            if (current == null) throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH", null);
            if (!current.uid().equals(rejected.uid()) || !current.clientId().equals(rejected.clientId())
                    || !current.deviceId().equals(rejected.deviceId())) throw failure(Outcome.AUTH_UNAVAILABLE, "SESSION_IDENTITY", null);
            if (!current.accessToken().equals(rejected.accessToken()) && current.expiresAt() > Instant.now().getEpochSecond() + 30) return current;
            if (current.refreshToken() == null) throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH", null);
            ObjectNode body = object().put("client_id", current.clientId()).put("grant_type", "refresh_token")
                    .put("refresh_token", current.refreshToken());
            WebResponse response;
            JsonNode root;
            try {
                response = exchange(ACCOUNT + "/v1/auth/token", body, current, true, false, "REFRESH");
                root = json(response, false, "REFRESH");
            } catch (RuntimeException ignored) { throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH", null); }
            JsonNode data = root != null && root.path("data").isObject() ? root.path("data") : root;
            if (response.status() != 200 || !successfulCode(root) || !successfulCode(data) || explicitError(root) || explicitError(data) || data == null
                    || !nonemptyText(data, "access_token")) throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH", null);
            if (data.hasNonNull("expires_in") && (!data.path("expires_in").isIntegralNumber()
                    || !data.path("expires_in").canConvertToLong())) throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH_SCHEMA", null);
            long expires = data.path("expires_in").isIntegralNumber() ? data.path("expires_in").asLong() : 3600;
            if (expires < 1 || expires > 90L * 86400) throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH_SCHEMA", null);
            String token = data.path("refresh_token").isTextual() && !data.path("refresh_token").asText().isEmpty()
                    ? data.path("refresh_token").asText() : current.refreshToken();
            GuangyaSessionVault.Session updated = new GuangyaSessionVault.Session(current.uid(), current.clientId(), current.deviceId(),
                    data.path("access_token").asText(), token, Instant.now().getEpochSecond() + expires,
                    current.importedAt(), current.accountHeaders());
            try { vault.save(updated); } catch (RuntimeException ignored) { throw failure(Outcome.AUTH_UNAVAILABLE, "REFRESH_STORAGE", null); }
            return updated;
        }
    }

    private WebResponse exchange(String address, JsonNode body, GuangyaSessionVault.Session session,
            boolean account, boolean write, String stage) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address))
                    .timeout(requestTimeout(stage))
                    .header("Accept", "application/json").header("Content-Type", "application/json")
                    .header("User-Agent", "Mozilla/5.0 (GYing Guangya native client)");
            if (account && session != null) {
                request.header("x-client-id", session.clientId()).header("x-sdk-version", "9.1.3")
                        .header("x-protocol-version", "301");
                for (Map.Entry<String, String> header : session.accountHeaders().entrySet()) {
                    request.setHeader(header.getKey(), header.getValue());
                }
            }
            if (!account) {
                request.header("dt", "4").header("traceparent", "00-" + UUID.randomUUID().toString().replace("-", "")
                        + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + "-01");
                request.header("did", session == null ? anonymousDeviceId : session.deviceId());
            }
            if (session != null) request.header("Authorization", "Bearer " + session.accessToken());
            if (body == null) request.GET();
            else request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
            WebResponse response = transport.exchange(request.build());
            if (response == null || response.body() == null || response.body().length > MAX_RESPONSE)
                throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null,
                        response == null ? null : response.status(), null,
                        response == null ? "RESPONSE_MISSING" : response.body() == null ? "BODY_MISSING" : "BODY_LIMIT");
            return response;
        } catch (ActionException e) { throw e; }
        catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, null, null, "EXCHANGE_INTERRUPTED");
        } catch (Exception ignored) {
            throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, null, null, "EXCHANGE_FAILURE");
        }
    }

    private JsonNode json(WebResponse response, boolean write, String stage) {
        try { return mapper.readTree(response.body()); }
        catch (Exception ignored) {
            throw responseFailure(write ? Outcome.UNKNOWN : Outcome.REJECTED, stage, null, response.status(), null, "JSON_PARSE");
        }
    }
    private static void checkPath(String path, boolean anonymous) {
        if (!(anonymous ? ANONYMOUS_PATHS.contains(path) : READ_PATHS.contains(path) || WRITE_PATHS.contains(path))) throw failure(Outcome.REJECTED, "ENDPOINT", null);
    }
    private static boolean successfulCode(JsonNode root) {
        if (root == null || !root.isObject()) return false;
        JsonNode code = root.get("code");
        return code == null || code.isNull() || code.isNumber() && code.decimalValue().signum() == 0;
    }
    private static boolean businessCodeEquals(JsonNode root, int value) {
        return root != null && root.path("code").isIntegralNumber() && root.path("code").asLong() == value;
    }
    private static boolean nonemptyText(JsonNode root, String key) {
        return root != null && root.path(key).isTextual() && !root.path(key).asText().isEmpty();
    }
    private static boolean explicitError(JsonNode data) {
        if (data == null || !data.isObject()) return false;
        for (String field : List.of("error", "error_code", "error_description")) {
            JsonNode value = data.get(field);
            if (value != null && !value.isNull() && (value.isTextual() && !value.asText().isEmpty()
                    || value.isNumber() && value.decimalValue().signum() != 0 || value.isBoolean() && value.asBoolean()
                    || value.isContainerNode() && !value.isEmpty())) return true;
        }
        return false;
    }
    private int maxPages() { return Math.max(1, Math.min(100, properties.getMaxPages())); }
    private int maxEntries() { return Math.max(1, Math.min(10000, properties.getMaxEntries())); }
    private List<JsonNode> entries(JsonNode data, String idKey, String stage) {
        if (!data.path("list").isArray()) throw failure(Outcome.REJECTED, stage + "_SCHEMA", null);
        List<JsonNode> rows = new ArrayList<>();
        for (JsonNode row : data.path("list")) {
            if (!row.isObject() || !nonemptyText(row, idKey)) throw failure(Outcome.REJECTED, stage + "_SCHEMA", null);
            rows.add(row);
        }
        return rows;
    }
    private void addUnique(List<JsonNode> out, Set<String> seen, List<JsonNode> rows, String idKey, String stage) {
        for (JsonNode row : rows) {
            if (!seen.add(row.path(idKey).asText())) throw failure(Outcome.REJECTED, stage + "_REPEATED", null);
            out.add(row);
            if (out.size() > maxEntries()) throw failure(Outcome.REJECTED, stage + "_BOUND", null);
        }
    }
    private Long total(JsonNode data, String stage) {
        JsonNode total = data.get("total");
        if (total == null || total.isNull()) return null;
        if (!total.isIntegralNumber() || !total.canConvertToLong() || total.asLong() < 0 || total.asLong() > maxEntries()) throw failure(Outcome.REJECTED, stage + "_TOTAL", null);
        return total.asLong();
    }
    private boolean finishedPage(JsonNode data, int rowCount, int seen, String stage) {
        Long count = total(data, stage);
        if (count != null) {
            if (seen >= count) return true;
            if (rowCount == 0) throw failure(Outcome.REJECTED, stage + "_INCOMPLETE", null);
            return false;
        }
        return rowCount < PAGE_SIZE;
    }
    private static void requireOpaque(String value, int length, boolean empty, String stage) {
        if (value == null || value.length() > length || !empty && value.isEmpty()
                || value.chars().anyMatch(c -> c <= 32 || c >= 127)) throw failure(Outcome.REJECTED, stage, null);
    }
    private static String stage(String path) { return path.substring(path.lastIndexOf('/') + 1).toUpperCase(java.util.Locale.ROOT); }
    private static ActionException failure(Outcome outcome, String stage, Integer code) { return new ActionException(outcome, stage, code); }
}
