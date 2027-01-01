package com.gying.movie.controller;

import com.gying.movie.dto.AuthUser;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import com.gying.movie.service.IQqBotService;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.QqResourcePreferenceParser;
import com.gying.movie.utils.QqSearchIntent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Authenticated web adapter for the same bounded search/transfer workflow used by QQ. */
@RestController
@RequestMapping("/api/resource-search")
public class WebResourceSearchController {
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>]+|magnet:\\?[^\\s<>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_TITLE = Pattern.compile("(?i)https?://|magnet:|[\\p{Cc}\\p{Cf}]");
    private static final Logger log = LoggerFactory.getLogger(WebResourceSearchController.class);
    private static final int MAX_JOBS = 200;
    private final Map<String, SearchJob> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor = createExecutor();
    private final AuthHelper auth;
    private final IQqBotService qqBotService;

    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(8), runnable -> {
                    Thread thread = new Thread(runnable, "web-resource-search");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public WebResourceSearchController(AuthHelper auth, IQqBotService qqBotService) {
        this.auth = auth;
        this.qqBotService = qqBotService;
    }

    private static boolean continuesSearch(String keyword, String mode) {
        String term = QqSearchIntent.command(keyword);
        boolean magnet = "MAGNET".equals(mode);
        if (magnet) term = QqSearchIntent.title(term);
        return QqSearchIntent.isCandidateSelection(term) || QqSearchIntent.pageDirection(term) != 0
                || (!magnet && QqResourcePreferenceParser.parse(term, 1, 1) != null);
    }

    @PostMapping("/query")
    public synchronized ResponseEntity<Map<String, Object>> query(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        AuthUser user = auth.requireUser(authorization);
        String keyword = body == null || body.get("keyword") == null
                ? "" : String.valueOf(body.get("keyword")).trim();
        if (keyword.isBlank() || keyword.length() > 80) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1-80 个字符的片名、资料指令或候选序号");
        }
        String mode = String.valueOf(body.getOrDefault("mode", "DISK")).strip().toUpperCase(Locale.ROOT);
        if (!"DISK".equals(mode) && !"MAGNET".equals(mode)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择网盘或磁力搜索");
        }
        if ("MAGNET".equals(mode) && NON_TITLE.matcher(keyword).find()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入片名搜索磁力资源");
        }
        Instant cutoff = Instant.now().minusSeconds(900);
        jobs.values().removeIf(job -> job.finishedAt != null && job.finishedAt.isBefore(cutoff));
        // The service uses a single candidate set per user and mode. Bind follow-ups to the reply on screen.
        String previousId = body.containsKey("previousJobId") && continuesSearch(keyword, mode)
                ? Objects.toString(body.get("previousJobId"), "") : null;
        SearchJob latest = null;
        // A lost response or repeated click must not start a second transfer for this user.
        for (SearchJob job : jobs.values()) {
            if (!job.userId.equals(user.getId())) continue;
            if (job.finishedAt == null) {
                // Older clients omit mode and resume an active disk transfer on any repeat click.
                if (!job.mode.equals(mode) || body.containsKey("mode")
                        && (!job.keyword.equals(keyword) || !Objects.equals(previousId, job.previousId))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "已有其他搜索正在进行，请稍后重试");
                }
                return ResponseEntity.accepted().body(snapshot(job));
            }
            if (job.mode.equals(mode) && !job.superseded) latest = job;
        }
        if (previousId != null && (latest == null || !previousId.equals(latest.id) || !"SUCCEEDED".equals(latest.status))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此回复已失效，请重新输入片名或资料指令。");
        }
        if (jobs.size() >= MAX_JOBS) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "搜索繁忙，请稍后重试");
        }
        SearchJob job = new SearchJob(user.getId(), mode, keyword, previousId);
        jobs.put(job.id, job);
        try {
            executor.execute(() -> run(job));
            if (latest != null) latest.superseded = true;
        } catch (RejectedExecutionException error) {
            jobs.remove(job.id);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "搜索繁忙，请稍后重试");
        }
        return ResponseEntity.accepted().body(snapshot(job));
    }

    @GetMapping("/jobs/{jobId}")
    public Map<String, Object> getJob(@PathVariable String jobId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        AuthUser user = auth.requireUser(authorization);
        SearchJob job = jobs.get(jobId);
        if (job == null || !job.userId.equals(user.getId())
                || (job.finishedAt != null && job.finishedAt.isBefore(Instant.now().minusSeconds(900)))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "搜索任务已过期或服务已重启，请重新搜索");
        }
        return snapshot(job);
    }

    private void run(SearchJob job) {
        job.status = "RUNNING";
        try {
            String userKey = "web:" + job.userId;
            if ("MAGNET".equals(job.mode)) {
                var response = qqBotService.searchMagnets(job.keyword, userKey);
                var links = response.links().stream()
                        .map(link -> Map.of("url", link.url(), "name", link.name(), "type", "MAGNET"))
                        .toList();
                job.result = Map.of("reply", response.text(), "links", links,
                        "current", response.current(), "pages", response.pages());
            } else {
                var response = qqBotService.search(job.keyword, userKey);
                String reply = response.text();
                job.result = Map.of("reply", reply == null ? "" : reply, "links", extractLinks(reply));
                job.resultExpiresAt = response.expiresAt();
            }
            job.status = "SUCCEEDED";
        } catch (Exception error) {
            // Upstream exception bodies can contain private URLs or credentials.
            log.warn("Web resource search failed: type={}", error.getClass().getSimpleName());
            job.result = Map.of("message", "资源查询暂时不可用，请稍后重新搜索。");
            job.status = "FAILED";
        } finally {
            job.finishedAt = Instant.now();
        }
    }

    private Map<String, Object> snapshot(SearchJob job) {
        // Read status first: its volatile write publishes the completed result.
        String status = job.status;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobId", job.id);
        result.put("status", status);
        result.put("mode", job.mode);
        if ("SUCCEEDED".equals(status) || "FAILED".equals(status)) {
            Instant expiresAt = job.resultExpiresAt;
            if (expiresAt != null) {
                result.put("expiresAt", expiresAt.toEpochMilli());
                if (!expiresAt.isAfter(Instant.now())) {
                    result.put("reply", "资料临时分享已到期，请重新搜索获取新的自有分享。");
                    result.put("links", List.of());
                    return result;
                }
            }
            result.putAll(job.result);
        }
        return result;
    }

    @PreDestroy
    public void shutdown() { executor.shutdownNow(); }

    private static final class SearchJob {
        final String id = UUID.randomUUID().toString();
        final Long userId;
        final String mode;
        final String keyword;
        final String previousId;
        boolean superseded; // Only accessed inside the synchronized submission path.
        volatile String status = "QUEUED";
        volatile Instant finishedAt;
        volatile Instant resultExpiresAt;
        Map<String, Object> result = Map.of();
        SearchJob(Long userId, String mode, String keyword, String previousId) {
            this.userId = userId;
            this.mode = mode;
            this.keyword = keyword;
            this.previousId = previousId;
        }
    }

    private List<Map<String, String>> extractLinks(String reply) {
        List<Map<String, String>> links = new ArrayList<>();
        if (reply == null || reply.isBlank()) return links;
        String kind = "DISK";
        String name = null;
        for (String line : reply.split("\\r?\\n")) {
            String text = line.trim();
            if (text.equals("网盘资源：") || text.equals("资源类型：网盘资源")) kind = "DISK";
            else if (text.equals("磁力资源：") || text.equals("资源类型：磁力资源")) kind = "MAGNET";
            else if (text.startsWith("种子资源（") || text.startsWith("资源类型：种子资源（")) kind = "TORRENT";
            else if (text.equals("在线资源：") || text.equals("资源类型：在线资源")) kind = "ONLINE";
            if (text.startsWith("- ")) name = text.substring(2).replaceFirst("\\s+\\[[^\\]]+\\]$", "");
            if (text.startsWith("已选择资源：")) name = text.substring("已选择资源：".length());
            Matcher matcher = URL.matcher(line);
            while (matcher.find() && links.size() < 10) {
                String value = matcher.group().replaceAll("[\\s\\],；。]+$", "");
                if (value.isBlank() || links.stream().anyMatch(item -> value.equals(item.get("url")))) continue;
                Map<String, String> item = new LinkedHashMap<>();
                item.put("url", value);
                item.put("name", name == null || name.isBlank() ? "资源链接 " + (links.size() + 1) : name);
                item.put("type", value.regionMatches(true, 0, "magnet:", 0, 7) ? "MAGNET" : kind);
                links.add(item);
            }
        }
        return links;
    }
}
