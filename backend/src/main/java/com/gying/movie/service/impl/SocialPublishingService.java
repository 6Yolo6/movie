package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.client.SocialPublisherClient;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.entity.SocialPostLog;
import com.gying.movie.entity.SocialPublishTarget;
import com.gying.movie.service.ISocialPostLogService;
import com.gying.movie.service.ISocialPublishTargetService;
import com.gying.movie.utils.ResourceHubHashUtils;
import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;

@Service
public class SocialPublishingService {
    private static final Set<String> RETRYABLE_STATES = Set.of("PENDING", "PREPARE_FAILED");
    private static final String WEIBO_AUTH_REQUIRED = "[WEIBO_AUTH_REQUIRED]";
    private static final String PROTECTED_MOVIE_LOG = """
            SELECT 1 FROM social_post_log protected_log
            WHERE protected_log.target_id = social_post_log.target_id
              AND protected_log.movie_id = social_post_log.movie_id
              AND protected_log.id <> social_post_log.id
              AND protected_log.status NOT IN ('PENDING', 'PREPARE_FAILED')
            """;
    private static final String OWNED_MARKER = "[MANUAL_WEIBO_OWNED] ";
    private static final String DAILY_MARKER = "[DAILY_SYNC] ";
    private static final String ADMIN_MANUAL_QUEUE = """
            SELECT 1 FROM resource_link r WHERE r.id = social_post_log.resource_link_id AND r.source = 'ADMIN_MANUAL'
            """;
    private static final String WEIBO_MANUAL_QUEUE = """
            SELECT 1 FROM resource_link r WHERE r.id = social_post_log.resource_link_id AND r.source = 'GYING_PUBLISHED'
            """;
    public static final List<String> ACTIVE_QUEUE = List.of("PENDING", "PREPARE_FAILED", "PREPARING", "PUBLISHING");
    private static final String BEFORE_PUBLICATION = "Failed before publication: ";
    private static final DateTimeFormatter ATTEMPT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern TIEBA_CLOSURE = Pattern.compile(
            "\\[TIEBA_NOT_POSTED\\] (已人工核实未发出|管理员放弃未提交的草稿)，不再重试。原记录时间 "
                    + "(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) ");
    private static final Pattern TIEBA_REVIEW = Pattern.compile(
            "已提交|已发布|已发出|已发帖|发送成功|提交成功|发布成功|清理|未确认|无法确认|结果未知|不确定|待核实|审核中|回执"
                    + "|receipt|submitted|published|outcome|unclear|manual verification|tieba[.]baidu[.]com/p/",
            Pattern.CASE_INSENSITIVE);
    private static final Logger logger = LoggerFactory.getLogger(SocialPublishingService.class);
    private final Set<Long> activeTargets = ConcurrentHashMap.newKeySet();
    private final ISocialPublishTargetService targetService;
    private final ISocialPostLogService logService;
    private final SocialPublisherClient publisherClient;
    private final JdbcTemplate jdbcTemplate;
    private final ExecutorService executor = createExecutor();

    private static ExecutorService createExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                2, 4, 60L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(32),
                r -> {
                    Thread thread = new Thread(r, "social-publishing");
                    thread.setDaemon(true);
                    return thread;
                },
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public SocialPublishingService(
            ISocialPublishTargetService targetService,
            ISocialPostLogService logService,
            SocialPublisherClient publisherClient,
            JdbcTemplate jdbcTemplate) {
        this.targetService = targetService;
        this.logService = logService;
        this.publisherClient = publisherClient;
        this.jdbcTemplate = jdbcTemplate;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    public Map<String, Object> publishNext(Long targetId, boolean runNow) {
        SocialPublishTarget target = requireTarget(targetId);
        rejectUnconfirmed(target);
        return withTarget(targetId, () -> publishNext(target, runNow, null));
    }

    private <T> T withTarget(Long targetId, java.util.function.Supplier<T> work) {
        if (!activeTargets.add(targetId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This target is already publishing");
        }
        try { return work.get(); } finally { activeTargets.remove(targetId); }
    }

    private static void rejectUnconfirmed(SocialPublishTarget target) {
        if ("TIEBA".equals(target.getPlatform())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Confirm the individual Tieba forum before publishing");
        }
    }

    public Map<?, ?> requireTiebaReady(SocialPublishTarget target, String forum) {
        return requireTiebaReady(target, forum, publisherClient.health().get("tieba"));
    }

    private Map<?, ?> requireTiebaReady(SocialPublishTarget target, String forum, Object health) {
        if (!"TIEBA".equals(target.getPlatform()) || !"default".equals(target.getAccountKey())
                || forum == null || forum.isBlank() || !forum.equals(target.getTargetRef())
                || target.getPostsPerRun() == null || target.getPostsPerRun() < 1 || target.getPostsPerRun() > 3
                || !(health instanceof Map<?, ?> state)
                || !Boolean.TRUE.equals(state.get("enabled")) || !forumReady(state, forum)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Tieba disabled, unconfirmed or unavailable");
        }
        return state;
    }

    private static boolean forumReady(Map<?, ?> state, String forum) {
        if (!state.containsKey("forums")) {
            return forum.equals(state.get("forum")) && Boolean.TRUE.equals(state.get("ready"));
        }
        if (!(state.get("forums") instanceof List<?> forums)) return false;
        return forums.stream().anyMatch(item -> item instanceof Map<?, ?> check
                && forum.equals(check.get("forum")) && Boolean.TRUE.equals(check.get("ready")));
    }

    public synchronized Map<String, Object> confirmTieba(Long targetId, String forum) {
        SocialPublishTarget target = requireTarget(targetId);
        return withTarget(targetId, () -> {
            checkTiebaPost(target, forum);
            return publishNext(target, true, forum);
        });
    }

    private void checkTiebaPost(SocialPublishTarget target, String forum) {
        // The publisher checks the same live gate again after claiming the log.
        Object gate = requireTiebaReady(target, forum).get("publication");
        if (!(gate instanceof Map<?, ?> state) || !(state.get("status") instanceof String status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "无法核对贴吧发布记录，请刷新后重试");
        }
        if ("CLEAR".equals(status)) return;
        String ref = state.get("logId") instanceof Number id ? " #" + id.longValue() : "";
        String reason = switch (status) {
            case "UNKNOWN" -> "贴吧记录" + ref + " 发布结果未确认，请核对账号贴子和审核通知，在核实前请勿重发";
            case "PREPARING", "PUBLISHING" -> "贴吧记录" + ref + " 正在处理，请等待完成后刷新";
            case "COOLDOWN" -> "贴吧处于一小时冷却期" + (state.get("retryAfterSeconds") instanceof Number seconds
                    ? "，约 " + Math.max(1, (seconds.longValue() + 59) / 60) + " 分钟后可发布" : "");
            default -> "无法核对贴吧发布记录，请刷新后重试";
        };
        throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    public record QueueItem(Long logId, Long targetId, String movieId, String title, Long resourceId, String forum,
            String status, boolean needsReview, boolean discardable, String version, String resolution) {}

    // Both writers retain the old diagnostic after the timestamp. Only their full prefixes close a failure.
    static String tiebaResolution(SocialPostLog log) {
        if (!"TIEBA".equals(log.getPlatform()) || !"FAILED".equals(log.getStatus())
                || log.getPostedAt() != null || log.getExternalUrl() != null || log.getErrorMessage() == null) {
            return null;
        }
        var match = TIEBA_CLOSURE.matcher(log.getErrorMessage());
        if (!match.lookingAt()) return null;
        String timestamp = match.group(2);
        try {
            // Reject dates that the formatter would silently normalize, such as February 30.
            if (!timestamp.equals(ATTEMPT_TIME.format(LocalDateTime.parse(timestamp, ATTEMPT_TIME)))) return null;
        } catch (DateTimeParseException invalid) {
            return null;
        }
        return "已人工核实未发出".equals(match.group(1)) ? "TIEBA_NOT_POSTED" : "TIEBA_DRAFT_DISCARDED";
    }

    QueueItem activeQueue(SocialPublishTarget target) {
        var log = logService.getOne(new QueryWrapper<SocialPostLog>().eq("target_id", target.getId())
                .in("status", ACTIVE_QUEUE).orderByAsc("created_at", "id").last("LIMIT 1"), false);
        return log == null ? null : queueItem(log, target);
    }

    // Reuse the exact same eligibility rule for the flow, the log list and the confirmed write.
    public static QueueItem queueItem(SocialPostLog log, SocialPublishTarget target) {
        boolean tieba = "TIEBA".equals(log.getPlatform());
        boolean bound = target != null && log.getTargetId() != null && log.getTargetId().equals(target.getId())
                && Objects.equals(log.getPlatform(), target.getPlatform());
        String forum = tieba && bound ? target.getTargetRef() : null;
        String error = Objects.toString(log.getErrorMessage(), "");
        String resolution = tiebaResolution(log);
        boolean review = resolution == null && (!bound || "FAILED".equals(log.getStatus()) || "UNKNOWN".equals(log.getStatus())
                || AutomationCenterService.uncertainAttempt(error)
                || isRetryable(log.getStatus()) && (log.getPostedAt() != null || log.getExternalUrl() != null)
                || tieba && (forum == null || forum.isBlank() || !"default".equals(target.getAccountKey())
                        || TIEBA_REVIEW.matcher(error).find()));
        String detail = error.startsWith(DAILY_MARKER) ? error.substring(DAILY_MARKER.length()) : error;
        boolean versioned = tieba && bound && log.getId() != null && log.getResourceLinkId() != null
                && log.getMovieId() != null && !log.getMovieId().isBlank()
                && log.getUpdatedAt() != null && target.getUpdatedAt() != null;
        boolean discardable = versioned && !review && "PREPARE_FAILED".equals(log.getStatus())
                && detail.startsWith(BEFORE_PUBLICATION) && !detail.substring(BEFORE_PUBLICATION.length()).isBlank();
        String version = versioned ? ResourceHubHashUtils.sha256(log.getId() + "/" + log.getTargetId() + "/"
                + log.getMovieId() + "/" + log.getResourceLinkId() + "/" + log.getStatus() + "/" + log.getUpdatedAt()
                + "\n" + forum + "\n" + log.getTitle() + "\n" + error + "\n" + target.getUpdatedAt()) : null;
        return new QueueItem(log.getId(), log.getTargetId(), log.getMovieId(), log.getTitle(), log.getResourceLinkId(),
                forum, log.getStatus(), review, discardable, version, resolution);
    }

    // Retain the JSON value type so that strings or numeric values cannot imply consent.
    public record DiscardTiebaDraft(Long targetId, String movieId, Long resourceId, String confirmedForum,
            String version, Object confirmedDiscard) {}

    public synchronized Map<String, Object> discardTiebaDraft(Long logId, DiscardTiebaDraft input) {
        if (input == null || !Boolean.TRUE.equals(input.confirmedDiscard()) || logId == null || logId <= 0
                || input.targetId() == null || input.targetId() <= 0 || input.resourceId() == null || input.resourceId() <= 0
                || input.movieId() == null || input.movieId().isBlank() || input.version() == null || input.version().isBlank()
                || input.confirmedForum() == null || input.confirmedForum().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请确认要放弃的贴吧草稿和目标吧名");
        }
        return withTarget(input.targetId(), () -> {
            var target = targetService.getById(input.targetId());
            var log = logService.getById(logId);
            var item = log == null ? null : queueItem(log, target);
            if (item == null || !item.discardable() || !logId.equals(item.logId())
                    || !input.targetId().equals(item.targetId()) || !input.movieId().equals(item.movieId())
                    || !input.resourceId().equals(item.resourceId()) || !input.confirmedForum().equals(item.forum())
                    || !input.version().equals(item.version())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "草稿或目标已变化，请刷新后核对");
            }
            // The publisher excludes this terminal marker from the shared forum cooldown.
            // An atomic compare-and-set competes with its PREPARING claim, including in another process.
            int changed = jdbcTemplate.update("""
                    UPDATE social_post_log l JOIN social_publish_target t ON t.id = l.target_id
                    SET l.status = 'FAILED', l.error_message = LEFT(CONCAT(
                        '[TIEBA_NOT_POSTED] 管理员放弃未提交的草稿，不再重试。原记录时间 ', ?, ' ', l.error_message), 1000),
                        l.updated_at = NOW()
                    WHERE l.id = ? AND l.target_id = ? AND l.resource_link_id = ? AND BINARY l.movie_id = BINARY ?
                      AND BINARY l.platform = 'TIEBA' AND BINARY l.status = 'PREPARE_FAILED'
                      AND l.posted_at IS NULL AND l.external_url IS NULL AND l.updated_at = ?
                      AND BINARY l.error_message = BINARY ? AND BINARY l.title <=> BINARY ?
                      AND BINARY t.platform = 'TIEBA' AND BINARY t.account_key = 'default'
                      AND BINARY t.target_ref = BINARY ? AND t.updated_at = ?
                    """, ATTEMPT_TIME.format(log.getUpdatedAt()), logId, input.targetId(), input.resourceId(),
                    input.movieId(), log.getUpdatedAt(), log.getErrorMessage(), log.getTitle(),
                    input.confirmedForum(), target.getUpdatedAt());
            if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "草稿状态已变化，请刷新后核对");
            return Map.of("status", "FAILED", "logId", logId);
        });
    }

    // Share the scheduled target lock and the forum cooldown with the original entry points.
    Map<String, Object> publishSelected(AutomationActionService.Confirmation input,
            java.util.function.Supplier<com.gying.movie.entity.MovieMetadata> revalidate) {
        var choice = input.choice();
        return withTarget(choice.targetId(), () -> {
            if ("TIEBA".equals(choice.platform())) {
                synchronized (this) {
                    var movie = revalidate.get();
                    boolean review = "REVIEW_TIEBA".equals(choice.kind());
                    var target = requireTarget(choice.targetId());
                    if (review) {
                        var state = requireTiebaReady(target, input.confirmedForum());
                        if (!input.confirmedNotPosted() || !(state.get("publication") instanceof Map<?, ?> gate)
                                || !"UNKNOWN".equals(gate.get("status")) || !(gate.get("logId") instanceof Number id)
                                || !Long.valueOf(id.longValue()).equals(choice.logId())) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "Review the current Tieba attempt first");
                        }
                    } else {
                        checkTiebaPost(target, input.confirmedForum());
                    }
                    var check = checkExactShare(choice.resourceId(), movie.getId());
                    if (check != ShareStatus.AVAILABLE) return blockedShare(target.getId(), check);
                    // The remote request takes time. Re-read the exact choice before queuing or claiming a review.
                    movie = revalidate.get();
                    if (review) {
                        var log = requireLog(choice.logId());
                        if (!"UNKNOWN".equals(log.getStatus()) || log.getUpdatedAt() == null
                                || !choice.version().endsWith("/" + log.getUpdatedAt())
                                || !movie.getId().equals(log.getMovieId()) || !choice.resourceId().equals(log.getResourceLinkId())
                                || !choice.targetId().equals(log.getTargetId()) || log.getExternalUrl() != null || log.getPostedAt() != null) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "Tieba attempt changed");
                        }
                        return publisherClient.publishReviewedTieba(log.getId(), Map.of(
                                "confirmedNotPosted", true, "confirmedForum", input.confirmedForum(),
                                "targetId", choice.targetId(), "resourceId", choice.resourceId(), "movieId", movie.getId(),
                                "expectedUpdatedAt", ATTEMPT_TIME.format(log.getUpdatedAt())));
                    }
                    return dispatchSelected(input, movie);
                }
            }
            return dispatchSelected(input, revalidate.get());
        });
    }

    private Map<String, Object> dispatchSelected(AutomationActionService.Confirmation input,
            com.gying.movie.entity.MovieMetadata movie) {
        var choice = input.choice();
        var target = requireTarget(choice.targetId());
        if (!target.getPlatform().equals(choice.platform()) || legacyBlocks(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Publishing target changed");
        }
        if ("SEND_OWNED".equals(choice.kind())) {
            return publishOwnedWithinTarget(choice.targetId(), choice.resourceId());
        }
        SocialPostLog log;
        if ("RETRY".equals(choice.kind())) {
            log = requireLog(choice.logId());
        } else {
            String title = movie.getTitleCn();
            if (title == null || title.isBlank()) title = movie.getTitleEn();
            log = queue(target, Map.of("resource_link_id", choice.resourceId(), "movie_id", movie.getId(),
                    "title", title == null ? movie.getId() : title), false);
        }
        if (!choice.targetId().equals(log.getTargetId()) || !choice.platform().equals(log.getPlatform())
                || !movie.getId().equals(log.getMovieId()) || !choice.resourceId().equals(log.getResourceLinkId())
                || AutomationCenterService.uncertainAttempt(log.getErrorMessage())
                || !isRetryable(log.getStatus()) || log.getPostedAt() != null
                || log.getExternalUrl() != null && !log.getExternalUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Selected publication is no longer retryable");
        }
        if (choice.logId() != null && !"TIEBA".equals(choice.platform())) return retryWithinTarget(log, false);
        return publishQueued(log, true, input.confirmedForum());
    }

    ShareStatus checkShare(Long resourceId, String movieId, String provider, String urlHash) {
        if (resourceId == null || movieId == null || provider == null || urlHash == null) return ShareStatus.INDETERMINATE;
        try {
            var check = publisherClient.checkShare(resourceId);
            if (check != null && resourceId.equals(check.resourceId()) && movieId.equals(check.movieId())
                    && provider.equals(check.provider()) && urlHash.equals(check.urlHash()) && check.status() != null) {
                return check.status();
            }
        } catch (org.springframework.web.client.RestClientException | IllegalStateException ignored) {
            // Connection loss, an older publisher or a changed resource cannot authorize a post.
        }
        return ShareStatus.INDETERMINATE;
    }

    private ShareStatus checkCandidate(Map<String, Object> row) {
        return checkShare(((Number) row.get("resource_link_id")).longValue(), (String) row.get("movie_id"),
                (String) row.get("provider"), (String) row.get("url_hash"));
    }

    private ShareStatus checkExactShare(Long resourceId, String movieId) {
        var rows = jdbcTemplate.queryForList(CANDIDATE_COLUMNS + SELECTABLE_RESOURCES
                + " AND rl.id = ? AND BINARY rl.movie_id = BINARY ?", resourceId, movieId);
        return rows.size() == 1 ? checkCandidate(rows.get(0)) : ShareStatus.INDETERMINATE;
    }

    private Map<String, Object> blockedShare(Long targetId, ShareStatus status) {
        return Map.of("targetId", targetId, "blocked", true,
                "status", status == ShareStatus.UNAVAILABLE ? "SHARE_UNAVAILABLE" : "SHARE_CHECK_FAILED");
    }

    // Only “next” operations may choose an alternative. Keep the original log and selection on a retry.
    private Map<String, Object> nextTieba(SocialPublishTarget target, boolean runNow, String forum, LocalDateTime since) {
        Long targetId = target.getId();
        var candidates = since == null ? jdbcTemplate.queryForList(TIEBA_NEXT_SQL, targetId)
                : jdbcTemplate.queryForList(TIEBA_DAILY_SQL, targetId, since);
        if (candidates.isEmpty()) return Map.of("targetId", targetId, "status", "SKIPPED", "message", "No unposted resource candidate");
        for (var candidate : candidates) {
            var status = checkCandidate(candidate);
            if (status == ShareStatus.UNAVAILABLE) continue;
            if (status != ShareStatus.AVAILABLE) return blockedShare(targetId, status);
            var log = queue(target, candidate, false);
            if (since != null && !isDaily(log)) throw new IllegalStateException("Daily queue changed");
            return publishQueued(log, runNow, forum);
        }
        return blockedShare(targetId, ShareStatus.UNAVAILABLE);
    }

    Map<String, Object> publishNext(SocialPublishTarget target, boolean runNow, String forum) {
        return publishNext(target, runNow, forum, null);
    }

    Map<String, Object> publishNext(SocialPublishTarget target, boolean runNow, String forum, LocalDateTime since) {
        Long targetId = target.getId();
        // Resume the existing queue first, including logs whose resource version changed.
        boolean weibo = "WEIBO".equals(target.getPlatform());
        QueryWrapper<SocialPostLog> pendingQuery = new QueryWrapper<SocialPostLog>()
                .eq("target_id", targetId).in("status", RETRYABLE_STATES)
                .notExists(ADMIN_MANUAL_QUEUE).notExists(PROTECTED_MOVIE_LOG);
        if (since == null) pendingQuery.and(q -> q.isNull("error_message").or()
                .apply("LEFT(error_message, {0}) <> {1}", DAILY_MARKER.length(), DAILY_MARKER));
        if (weibo) {
            pendingQuery.and(q -> {
                q.notExists(WEIBO_MANUAL_QUEUE);
                if (since != null) q.or().apply("LEFT(error_message, {0}) = {1}", DAILY_MARKER.length(), DAILY_MARKER);
            }).notExists("""
                    SELECT 1 FROM social_post_log owned
                    WHERE owned.target_id = social_post_log.target_id AND owned.movie_id = social_post_log.movie_id
                      AND LEFT(owned.error_message, 21) = '[MANUAL_WEIBO_OWNED] '
                    """)
                    .and(q -> q.isNull("error_message").or().apply("LEFT(error_message, {0}) <> {1}", OWNED_MARKER.length(), OWNED_MARKER));
        }
        List<SocialPostLog> pending = logService.list(pendingQuery.orderByAsc("created_at").orderByAsc("id").last("LIMIT 1"));
        SocialPostLog log;
        if ("TIEBA".equals(target.getPlatform())) {
            if (pending.isEmpty()) return nextTieba(target, runNow, forum, since);
            var existing = pending.get(0);
            var check = checkExactShare(existing.getResourceLinkId(), existing.getMovieId());
            if (check != ShareStatus.AVAILABLE) return blockedShare(targetId, check);
        }
        if (pending.isEmpty()) {
            Map<String, Object> candidate = since == null ? nextCandidate(targetId, weibo) : dailyCandidate(targetId, since);
            if (candidate == null) {
                return Map.of("targetId", targetId, "status", "SKIPPED", "message", "No unposted resource candidate");
            }
            log = queue(target, candidate, false);
            if (since != null && !isDaily(log)) throw new IllegalStateException("Daily queue changed");
        } else {
            log = pending.get(0);
        }
        return publishQueued(log, runNow, forum);
    }

    private Map<String, Object> publishQueued(SocialPostLog log, boolean runNow, String forum) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("targetId", log.getTargetId());
        result.put("logId", log.getId());
        result.put("title", log.getTitle());
        result.put("status", log.getStatus());
        if (runNow && isRetryable(log.getStatus())) {
            Map<String, Object> published = send(log, forum);
            result.put("publisher", published);
            if (published.get("status") instanceof String status && !status.isBlank()) {
                result.put("status", status);
            } else {
                SocialPostLog refreshed = logService.getById(log.getId());
                result.put("status", refreshed == null ? log.getStatus() : refreshed.getStatus());
            }
        }
        String status = String.valueOf(result.get("status"));
        result.put("retryable", isRetryable(status));
        result.put("blocked", !isRetryable(status) && !"POSTED".equals(status));
        return result;
    }

    public Map<String, Object> publishNext(List<Long> targetIds, boolean runNow) {
        List<SocialPublishTarget> targets = targetIds == null || targetIds.isEmpty()
                ? targetService.list(new QueryWrapper<SocialPublishTarget>().eq("enabled", true).orderByAsc("id"))
                : targetService.listByIds(targetIds);
        List<Map<String, Object>> items = new ArrayList<>();
        int posted = 0;
        int pending = 0;
        int skipped = 0;
        int failed = 0;
        int processing = 0;
        int unknown = 0;
        for (SocialPublishTarget target : targets) {
            if ("TIEBA".equals(target.getPlatform()) || legacyBlocks(target)) {
                skipped++;
                items.add(Map.of("targetId", target.getId(), "status", "SKIPPED", "message", "Manual confirmation required"));
                continue;
            }
            try {
                Map<String, Object> item = publishNext(target.getId(), runNow);
                items.add(item);
                switch (String.valueOf(item.get("status")).toUpperCase()) {
                    case "POSTED" -> posted++;
                    case "PENDING" -> pending++;
                    case "SKIPPED" -> skipped++;
                    case "PREPARE_FAILED" -> failed++;
                    case "PREPARING", "PUBLISHING" -> processing++;
                    default -> unknown++;
                }
            } catch (Exception error) {
                // An HTTP failure does not prove that the publisher did not submit content.
                unknown++;
                items.add(Map.of(
                        "targetId", target.getId(),
                        "status", "UNKNOWN",
                        "error", safeMessage(error)));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("selected", targets.size());
        result.put("posted", posted);
        result.put("pending", pending);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("processing", processing);
        result.put("unknown", unknown);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> retry(Long logId) {
        SocialPostLog log = requireLog(logId);
        return withTarget(log.getTargetId(), () -> retryWithinTarget(requireLog(logId), false));
    }

    private SocialPostLog requireLog(Long logId) {
        SocialPostLog log = logService.getById(logId);
        if (log == null) throw new IllegalArgumentException("Social post log not found");
        return log;
    }

    private Map<String, Object> send(SocialPostLog log, String forum) {
        if (isDaily(log)) return publisherClient.publishDaily(log.getId(), forum);
        if (forum != null) return publisherClient.publishTieba(log.getId(), forum);
        return isOwnedManual(log) ? publisherClient.publishOwnedWeibo(log.getId()) : publisherClient.publish(log.getId());
    }

    static boolean isDaily(SocialPostLog log) {
        return log.getErrorMessage() != null && log.getErrorMessage().startsWith(DAILY_MARKER);
    }

    static boolean isOwnedManual(SocialPostLog log) {
        return "WEIBO".equals(log.getPlatform()) && log.getErrorMessage() != null
                && log.getErrorMessage().startsWith(OWNED_MARKER);
    }

    private Map<String, Object> retryWithinTarget(SocialPostLog log, boolean automatic) {
        if (!isRetryable(log.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Publication cannot be retried automatically; verify in-flight, unknown or historical outcomes first");
        }
        rejectUnconfirmed(requireTarget(log.getTargetId()));
        if (automatic && isOwnedManual(log)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This Weibo entry requires manual confirmation");
        }
        if (isOwnedManual(log)) {
            Long blocked = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM social_post_log
                    WHERE target_id = ? AND movie_id = ? AND id <> ?
                    """, Long.class, log.getTargetId(), log.getMovieId(), log.getId());
            if (blocked != null && blocked > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Another publication exists for this film");
            }
        }
        // The publisher owns the atomic state transition. Never reset a possibly active attempt here.
        Map<String, Object> result = new LinkedHashMap<>(send(log, null));
        result.put("logId", log.getId());
        return result;
    }

    // The Windows publisher also drains legacy PENDING rows while automatic selection is paused.
    public boolean legacyQqPaused() {
        return Integer.valueOf(1).equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sys_config WHERE config_key='qq.channel.auto_post.enabled'
                              AND LOWER(TRIM(config_value))='false')
                   AND NOT EXISTS(SELECT 1 FROM qq_channel_post_log WHERE status IN ('PENDING','PREPARING','PUBLISHING','UNKNOWN'))
                """, Integer.class));
    }

    private boolean legacyBlocks(SocialPublishTarget target) {
        return "QQ_CHANNEL".equals(target.getPlatform()) && !legacyQqPaused();
    }

    public void runDueTargets() {
        runDueTargets(LocalDateTime.now().withNano(0));
    }

    void runDueTargets(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        List<SocialPublishTarget> targets = targetService.list(new QueryWrapper<SocialPublishTarget>()
                .eq("enabled", true)
                .eq("auto_post_enabled", true)
                .orderByAsc("schedule_time")
                .orderByAsc("id"));
        recoverWeiboAuthenticationFailures(targets);
        var forums = targets.stream().filter(t -> "TIEBA".equals(t.getPlatform())).toList();
        boolean tiebaOccupied;
        try {
            tiebaOccupied = forums.stream().anyMatch(t -> activeTargets.contains(t.getId()))
                    || resumeTiebaBatch(forums, now);
        } catch (RuntimeException failure) {
            logger.warn("Cannot check Tieba daily progress ({})", failure.getClass().getSimpleName());
            tiebaOccupied = true;
        }
        for (SocialPublishTarget target : targets) {
            if (!Boolean.TRUE.equals(target.getEnabled()) || !Boolean.TRUE.equals(target.getAutoPostEnabled()) || legacyBlocks(target)) continue;
            LocalTime due = parseTime(target.getScheduleTime());
            if (activeTargets.contains(target.getId()) || now.toLocalTime().isBefore(due)
                    || (target.getLastAutoRunAt() != null
                    && target.getLastAutoRunAt().toLocalDate().equals(today))) {
                continue;
            }
            LocalDateTime since = target.getLastAutoRunAt() == null ? now.minusDays(1) : target.getLastAutoRunAt();
            if ("TIEBA".equals(target.getPlatform())) {
                if (tiebaOccupied) continue;
                tiebaOccupied = true;
                submitTarget(target, () -> runTiebaPost(target, since, now, null));
            } else {
                submitTarget(target, () -> {
                    if (stampRun(target, now)) runTarget(target, since);
                });
            }
        }
    }

    private boolean stampRun(SocialPublishTarget target, LocalDateTime now) {
        SocialPublishTarget stamp = new SocialPublishTarget();
        stamp.setId(target.getId());
        stamp.setLastAutoRunAt(now);
        stamp.setUpdatedAt(now);
        return targetService.updateById(stamp);
    }

    private void recoverWeiboAuthenticationFailures(List<SocialPublishTarget> targets) {
        LocalDateTime newSessionAt = null;
        boolean sessionChecked = false;
        for (SocialPublishTarget target : targets) {
            if (!"WEIBO".equals(target.getPlatform()) || !Boolean.TRUE.equals(target.getEnabled())
                    || !Boolean.TRUE.equals(target.getAutoPostEnabled()) || activeTargets.contains(target.getId())) continue;
            List<SocialPostLog> failures = logService.list(new QueryWrapper<SocialPostLog>()
                    .eq("target_id", target.getId()).eq("platform", "WEIBO")
                    .eq("status", "PREPARE_FAILED").likeRight("error_message", WEIBO_AUTH_REQUIRED)
                    .notExists(ADMIN_MANUAL_QUEUE).notExists(WEIBO_MANUAL_QUEUE).notExists(PROTECTED_MOVIE_LOG)
                    .isNull("external_url").orderByAsc("created_at").orderByAsc("id"));
            if (failures.isEmpty()) continue;
            if (!sessionChecked) {
                sessionChecked = true;
                try {
                    Map<String, Object> weibo = publisherClient.weiboSessionStatus();
                    if (Boolean.TRUE.equals(weibo.get("ready"))
                            && weibo.get("sessionUpdatedAt") instanceof String updatedAt) {
                        newSessionAt = OffsetDateTime.parse(updatedAt).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
                    }
                } catch (Exception ignored) {
                    // No verified new session means no automatic recovery.
                }
            }
            if (newSessionAt == null) continue;
            LocalDateTime sessionAt = newSessionAt;
            List<SocialPostLog> recoverable = failures.stream()
                    .filter(log -> log.getUpdatedAt() != null && sessionAt.isAfter(log.getUpdatedAt()))
                    .limit(Math.min(Math.max(value(target.getPostsPerRun(), 1), 1), 20)).toList();
            if (!recoverable.isEmpty()) submitTarget(target, () -> runRecoveredLogs(target, recoverable));
        }
    }

    private void submitTarget(SocialPublishTarget target, Runnable work) {
        if (!activeTargets.add(target.getId())) return;
        try {
            executor.submit(() -> {
                try { work.run(); } finally { activeTargets.remove(target.getId()); }
            });
        } catch (java.util.concurrent.RejectedExecutionException error) {
            activeTargets.remove(target.getId());
            if (!executor.isShutdown()) throw error;
        }
    }

    private void runRecoveredLogs(SocialPublishTarget target, List<SocialPostLog> logs) {
        for (int i = 0; i < logs.size(); i++) {
            try {
                Map<String, Object> published = retryWithinTarget(requireLog(logs.get(i).getId()), true);
                if (Boolean.FALSE.equals(published.get("ok")) || authenticationRequired(published)) return;
            } catch (Exception ignored) {
                return; // Recheck ownership and session at the next scheduler tick.
            }
            if (i + 1 < logs.size() && !waitInterval(target)) return;
        }
    }

    private boolean resumeTiebaBatch(List<SocialPublishTarget> forums, LocalDateTime now) {
        if (forums.isEmpty()) return false;
        var progress = TiebaBatchProgress.load(jdbcTemplate);
        if (progress == null) return false;
        var target = forums.stream().filter(t -> t.getId() == progress.targetId()).findFirst().orElse(null);
        if (!progress.matches(target, now)) {
            progress.take(jdbcTemplate);
            return false;
        }
        var receipt = logService.getById(progress.receiptId());
        if (!progress.verified(receipt)) {
            progress.take(jdbcTemplate);
            logger.warn("Tieba daily batch stopped: target={} missing receipt={}", progress.targetId(), progress.receiptId());
            return true;
        }
        if (!now.isBefore(receipt.getPostedAt().plusHours(1))) {
            submitTarget(target, () -> runTiebaPost(target, progress.since(), now, progress));
        }
        return true;
    }

    private synchronized void runTiebaPost(SocialPublishTarget batch, LocalDateTime since, LocalDateTime now,
                                           TiebaBatchProgress progress) {
        try {
            SocialPublishTarget current = requireTarget(batch.getId());
            if (!now.toLocalDate().equals(LocalDate.now()) || !Boolean.TRUE.equals(current.getAutoPostEnabled())
                    || !Objects.equals(batch.getScheduleTime(), current.getScheduleTime())
                    || !Objects.equals(batch.getTargetRef(), current.getTargetRef())
                    || !Objects.equals(batch.getPostsPerRun(), current.getPostsPerRun())) return;
            // A later manual post can extend the shared cooldown. Keep the slot until the account is clear.
            var health = publisherClient.health().get("tieba");
            if (!(health instanceof Map<?, ?> state) || !(state.get("publication") instanceof Map<?, ?> gate)
                    || !"CLEAR".equals(gate.get("status"))) return;
            if (state.get("forums") instanceof List<?> forums && forums.stream().anyMatch(item ->
                    item instanceof Map<?, ?> check && Objects.equals(current.getTargetRef(), check.get("forum"))
                            && ("BUSY".equals(check.get("status")) || "ERROR".equals(check.get("status"))))) return;
            if (progress == null) {
                if (!Objects.equals(batch.getLastAutoRunAt(), current.getLastAutoRunAt()) || !stampRun(current, now)) return;
            } else if (!progress.matches(current, now) || !progress.take(jdbcTemplate)) {
                return;
            }
            requireTiebaReady(current, batch.getTargetRef(), state);
            int slot = progress == null ? 1 : progress.completed() + 1;
            var result = publishNext(current, true, current.getTargetRef(), since);
            if (!"POSTED".equals(result.get("status")) || !(result.get("publisher") instanceof Map<?, ?> reply)
                    || !"POSTED".equals(reply.get("status")) || Boolean.FALSE.equals(reply.get("ok"))
                    || Boolean.TRUE.equals(reply.get("reused")) || !(result.get("logId") instanceof Number logId)) {
                logger.info("Tieba daily batch stopped: target={} slot={} status={}", current.getId(), slot, result.get("status"));
                return;
            }
            if (slot < current.getPostsPerRun()) {
                new TiebaBatchProgress(current.getId(), current.getTargetRef(), current.getScheduleTime(),
                        current.getPostsPerRun(), slot, progress == null ? now : progress.startedAt(), since, logId.longValue())
                        .save(jdbcTemplate);
            }
        } catch (RuntimeException failure) {
            logger.warn("Tieba daily attempt stopped: target={} reason={}", batch.getId(), failure.getClass().getSimpleName());
        }
    }

    private void runTarget(SocialPublishTarget target, LocalDateTime since) {
        int count = Math.min(Math.max(value(target.getPostsPerRun(), 1), 1), 20);
        int delay = Math.min(Math.max(value(target.getPostIntervalSeconds(), 60), 0), 86400);
        for (int i = 0; i < count; i++) {
            try {
                if (legacyBlocks(target)) return;
                SocialPublishTarget refreshed = requireTarget(target.getId());
                if (!Boolean.TRUE.equals(refreshed.getAutoPostEnabled())) return;
                if (!target.getPlatform().equals(refreshed.getPlatform())) return;
                Map<String, Object> result = "WEIBO".equals(refreshed.getPlatform())
                        ? publishNext(refreshed, true, null, since) : publishNext(refreshed, true, null);
                if ("SKIPPED".equals(result.get("status"))) return;
                if (result.get("publisher") instanceof Map<?, ?> published
                        && (Boolean.FALSE.equals(published.get("ok")) || authenticationRequired(published))) return;
            } catch (Exception ignored) {
                // A lost publisher response may already have crossed the send boundary.
                // Stop this batch instead of creating more uncertain publications.
                return;
            }
            if (delay > 0 && i + 1 < count) {
                try {
                    Thread.sleep(delay * 1000L);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean authenticationRequired(Map<?, ?> published) {
        return Boolean.TRUE.equals(published.get("authenticationRequired"));
    }

    private boolean waitInterval(SocialPublishTarget target) {
        int delay = Math.min(Math.max(value(target.getPostIntervalSeconds(), 60), 0), 86400);
        try {
            if (delay > 0) Thread.sleep(delay * 1000L);
            return true;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private SocialPublishTarget requireTarget(Long targetId) {
        SocialPublishTarget target = targetService.getById(targetId);
        if (target == null) {
            throw new IllegalArgumentException("Social publish target not found");
        }
        if (!Boolean.TRUE.equals(target.getEnabled())) {
            throw new IllegalStateException("Social publish target is disabled");
        }
        return target;
    }

    // Operator-entered shares are already in the library. A transfer receipt is only required for collected rows.
    private static final String RECHECKABLE_RESOURCES = """
            FROM resource_link rl
            JOIN movie_metadata m ON m.id = rl.movie_id
            WHERE (BINARY rl.source = 'ADMIN_MANUAL'
                OR (rl.source IN ('GYING_PUBLISHED', 'RESOURCE_HUB') AND rl.auto_collected = 1
                  AND rl.validated_at IS NOT NULL AND (rl.source = 'RESOURCE_HUB' OR TRIM(COALESCE(rl.source_ref, '')) <> '')))
              AND rl.status = 'ACTIVE' AND rl.deleted_at IS NULL AND rl.link_status = 'NORMAL'
              AND rl.audit_status = 1 AND rl.type = 'DISK'
              AND COALESCE(rl.report_count, 0) = 0
              AND REGEXP_LIKE(rl.url, CONCAT('^https://', CASE rl.provider
                    WHEN 'QUARK' THEN 'pan[.]quark[.]cn'
                    WHEN 'BAIDU' THEN 'pan[.]baidu[.]com'
                    WHEN 'XUNLEI' THEN 'pan[.]xunlei[.]com'
                  END, '/s/[a-zA-Z0-9_-]+([?][^[:space:]#]*)?',
                  IF(rl.source = 'ADMIN_MANUAL', '(#[^[:space:]#]*)?', ''), '$'), 'c')
              AND m.deleted_at IS NULL AND COALESCE(m.status, 'ACTIVE') = 'ACTIVE'
            """;
    public static final String RECHECKABLE_LINK = "SELECT 1 " + RECHECKABLE_RESOURCES + " AND rl.id = resource_link.id";
    private static final String SELECTABLE_RESOURCES = RECHECKABLE_RESOURCES + " AND COALESCE(rl.last_check_error, '') = '' ";
    static final String SELECTABLE_LINK = "SELECT 1 " + SELECTABLE_RESOURCES + " AND rl.id = resource_link.id";
    // Scheduled posts and the QQ digest only use previously verified, collected shares.
    static final String VERIFIED_RESOURCES = SELECTABLE_RESOURCES + " AND rl.source <> 'ADMIN_MANUAL' ";
    private static final String UNPOSTED = """
              AND NOT EXISTS (
                SELECT 1 FROM social_post_log existing
                WHERE existing.target_id = ? AND existing.movie_id = rl.movie_id
              )
            """;
    private static final String OWNED_WEIBO_CANDIDATES = SELECTABLE_RESOURCES + UNPOSTED
            + " AND rl.source IN ('GYING_PUBLISHED', 'ADMIN_MANUAL') ";

    private static final String CANDIDATE_COLUMNS = """
            SELECT rl.id AS resource_link_id, rl.movie_id, rl.provider, SHA2(rl.url, 256) AS url_hash,
                   m.updated_at AS movie_updated, COALESCE(NULLIF(m.title_cn, ''), NULLIF(m.title_en, ''), m.id) AS title
            """;
    private static final String DAILY_ORDERED = "WITH eligible AS (" + CANDIDATE_COLUMNS + VERIFIED_RESOURCES + UNPOSTED + """
            ), recent AS (
                SELECT movie_id, resource_link_id, MAX(created_at) AS published_at
                FROM resource_operation_log
                WHERE operation_type = 'GYING_PUBLISH' AND status = 'SUCCESS' AND created_at >= ?
                GROUP BY movie_id, resource_link_id
            )
            SELECT e.*, 1 AS daily_sync FROM eligible e
            LEFT JOIN recent r ON r.movie_id = e.movie_id AND r.resource_link_id = e.resource_link_id
            ORDER BY r.published_at DESC, e.movie_updated DESC, e.resource_link_id DESC
            """;
    static final String DAILY_SQL = DAILY_ORDERED + " LIMIT 1";
    static final String TIEBA_DAILY_SQL = DAILY_ORDERED + " LIMIT 5";
    static final String TIEBA_NEXT_SQL = CANDIDATE_COLUMNS + VERIFIED_RESOURCES + UNPOSTED + """
              AND rl.source = 'RESOURCE_HUB'
            ORDER BY COALESCE(m.popularity, 0) DESC, COALESCE(m.tmdb_popularity, 0) DESC, rl.created_at DESC, rl.id DESC
            LIMIT 5
            """;

    private Map<String, Object> dailyCandidate(Long targetId, LocalDateTime since) {
        var rows = jdbcTemplate.queryForList(DAILY_SQL, targetId, since);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final String OWNED_WEIBO_COLUMNS = """
            SELECT rl.id AS resource_link_id, rl.movie_id,
              COALESCE(NULLIF(m.title_cn, ''), NULLIF(m.title_en, ''), m.id) AS title,
              COALESCE(m.year, '') AS release_year, rl.provider, rl.source,
              SUBSTRING_INDEX(SUBSTRING(rl.url, 9), '/', 1) AS share_host
            """;

    public Map<String, Object> previewOwnedWeibo(Long targetId) {
        requireWeiboTarget(targetId);
        Long available = jdbcTemplate.queryForObject("SELECT COUNT(DISTINCT rl.movie_id) " + OWNED_WEIBO_CANDIDATES,
                Long.class, targetId);
        List<Map<String, Object>> candidates = jdbcTemplate.queryForList(OWNED_WEIBO_COLUMNS + OWNED_WEIBO_CANDIDATES
                + " ORDER BY rl.created_at DESC, rl.id DESC LIMIT 1", targetId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", available == null ? 0L : available);
        result.put("candidate", candidates.isEmpty() ? null : candidates.get(0));
        result.put("queued", ownedQueueSize(targetId));
        result.put("unknown", logService.count(new QueryWrapper<SocialPostLog>().eq("target_id", targetId).eq("status", "UNKNOWN")));
        return result;
    }

    private long ownedQueueSize(Long targetId) {
        return logService.count(new QueryWrapper<SocialPostLog>().eq("target_id", targetId).in("status", ACTIVE_QUEUE));
    }

    public Map<String, Object> publishOwnedWeibo(Long targetId, Long resourceId) {
        return withTarget(targetId, () -> publishOwnedWithinTarget(targetId, resourceId));
    }

    private Map<String, Object> publishOwnedWithinTarget(Long targetId, Long resourceId) {
        SocialPublishTarget target = requireWeiboTarget(targetId);
        if (ownedQueueSize(targetId) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Resolve the existing publishing queue first");
        }
        List<Map<String, Object>> candidates = jdbcTemplate.queryForList(OWNED_WEIBO_COLUMNS + OWNED_WEIBO_CANDIDATES
                + " AND rl.id = ? LIMIT 1", targetId, resourceId);
        if (candidates.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The previewed resource is no longer available");
        }
        SocialPostLog log = queue(target, candidates.get(0), true);
        if (!isOwnedManual(log)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A publication already exists for the previewed resource");
        }
        return publishQueued(log, true, null);
    }

    private SocialPublishTarget requireWeiboTarget(Long targetId) {
        SocialPublishTarget target = requireTarget(targetId);
        if (!"WEIBO".equals(target.getPlatform())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This action requires an enabled Weibo target");
        }
        return target;
    }

    private Map<String, Object> nextCandidate(Long targetId, boolean weibo) {
        String sql = """
                WITH ranked_resources AS (
                  SELECT rl.id AS resource_link_id, rl.movie_id, rl.url, rl.created_at,
                         COALESCE(NULLIF(m.title_cn, ''), NULLIF(m.title_en, ''), m.id) AS title,
                         COALESCE(m.year, '') AS release_year,
                         LOWER(COALESCE(NULLIF(m.tmdb_type, ''), NULLIF(m.category, ''), 'movie')) AS media_type,
                         COALESCE(m.summary, '') AS summary,
                         COALESCE(m.poster_url, '') AS poster_url,
                         COALESCE(m.popularity, 0) AS site_popularity,
                         COALESCE(m.tmdb_popularity, 0) AS tmdb_popularity,
                         ROW_NUMBER() OVER (PARTITION BY rl.movie_id ORDER BY rl.created_at DESC, rl.id DESC) AS resource_rank
                  FROM resource_link rl
                  JOIN movie_metadata m ON m.id = rl.movie_id
                  WHERE rl.status = 'ACTIVE'
                    AND rl.deleted_at IS NULL
                    AND COALESCE(rl.link_status, 'NORMAL') = 'NORMAL'
                    AND rl.source = 'RESOURCE_HUB'
                    AND COALESCE(rl.url, '') <> ''
                    AND m.deleted_at IS NULL
                    AND COALESCE(m.status, 'ACTIVE') = 'ACTIVE'
                    AND NOT EXISTS (
                      SELECT 1 FROM social_post_log existing
                      WHERE existing.target_id = ? AND existing.movie_id = rl.movie_id
                        AND (existing.status NOT IN ('PENDING', 'PREPARE_FAILED')
                             OR EXISTS (SELECT 1 FROM resource_link manual WHERE manual.id = existing.resource_link_id
                                        AND manual.source = 'ADMIN_MANUAL') %s)
                    )
                )
                SELECT * FROM ranked_resources
                WHERE resource_rank = 1
                ORDER BY site_popularity DESC, tmdb_popularity DESC, created_at DESC, resource_link_id DESC
                LIMIT 1
                """;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.formatted(weibo ? """
                OR LEFT(existing.error_message, 21) = '[MANUAL_WEIBO_OWNED] '
                OR EXISTS (SELECT 1 FROM resource_link owned WHERE owned.id = existing.resource_link_id
                           AND owned.source = 'GYING_PUBLISHED')
                """ : ""), targetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private SocialPostLog queue(SocialPublishTarget target, Map<String, Object> candidate, boolean owned) {
        Long resourceId = ((Number) candidate.get("resource_link_id")).longValue();
        SocialPostLog log = logService.getOne(new QueryWrapper<SocialPostLog>()
                .eq("target_id", target.getId())
                .eq("resource_link_id", resourceId)
                .last("LIMIT 1"), false);
        if (log != null) {
            return log; // Keep ownership, final outcomes and historical failures intact.
        }
        log = new SocialPostLog();
        log.setTargetId(target.getId());
        log.setPlatform(target.getPlatform());
        log.setResourceLinkId(resourceId);
        log.setMovieId(String.valueOf(candidate.get("movie_id")));
        log.setTitle(String.valueOf(candidate.get("title")));
        log.setCreatedAt(LocalDateTime.now());
        log.setStatus("PENDING");
        // Preserve explicit consent across pre-send failures without adding a database column.
        if (owned) log.setErrorMessage(OWNED_MARKER);
        if (candidate.containsKey("daily_sync")) log.setErrorMessage(DAILY_MARKER);
        log.setUpdatedAt(LocalDateTime.now());
        try {
            if (!logService.save(log)) throw new IllegalStateException("Social post could not be queued");
        } catch (DuplicateKeyException error) {
            SocialPostLog existing = logService.getOne(new QueryWrapper<SocialPostLog>()
                    .eq("target_id", target.getId())
                    .eq("resource_link_id", resourceId)
                    .last("LIMIT 1"), false);
            if (existing == null) throw error;
            return existing;
        }
        return log;
    }

    static boolean isRetryable(String status) {
        return status != null && RETRYABLE_STATES.contains(status);
    }

    private LocalTime parseTime(String value) {
        try {
            return LocalTime.parse(value == null ? "10:00" : value.trim());
        } catch (DateTimeParseException error) {
            return LocalTime.of(10, 0);
        }
    }

    private int value(Integer value, int fallback) {
        return value == null ? fallback : value;
    }

    private String safeMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message.length() > 1000 ? message.substring(0, 1000) : message;
    }
}
