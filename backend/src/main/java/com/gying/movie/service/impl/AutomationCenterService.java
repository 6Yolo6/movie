package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Projects existing state machines. There is deliberately no write or retry endpoint here. */
@Service
public class AutomationCenterService {
    private static final int MAX_ROWS = 100;
    private static final Comparator<Map<String, Object>> NEWEST = Comparator
            .comparing((Map<String, Object> row) -> (LocalDateTime) row.get("eventAt"),
                    Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(row -> (Long) row.get("recordId"), Comparator.reverseOrder())
            .thenComparing(row -> (String) row.get("domain"));

    private final List<Source<?>> sources;
    private final ISocialPublishTargetService targets;
    private final IMovieMetadataService movies;

    public AutomationCenterService(IResourceHubTaskService tasks, IResourceDiscoveryResultService discoveries,
            IResourceLinkService links, IQqBotSearchLogService searches, IQqChannelPostLogService channels,
            ISocialPostLogService social, ISocialPublishTargetService targets, IMovieMetadataService movies) {
        this.movies = movies;
        this.targets = targets;
        sources = List.of(
                new Source<>("RESOURCE_HUB_TASK", tasks, this::task, "updated_at", "status", "id", null,
                        "task_type, source, scheduled_at, started_at, finished_at, attempts, max_attempts, last_error"),
                new Source<>("RESOURCE_DISCOVERY", discoveries, this::discovery, "updated_at", "status", "task_id", "resource_link_id",
                        "task_id, resource_link_id, source, title, provider, resource_type, share_url, created_at, failure_reason"),
                new Source<>("RESOURCE_LINK", links, this::resource, "updated_at", "link_status", null, "id",
                        "name, provider, type, url, source, status, validated_at, last_check_error"),
                new Source<>("QQ_BOT_SEARCH", searches, this::botSearch, "created_at", "status", null, null,
                        "keyword, resource_count, failure_reason"),
                new Source<>("QQ_CHANNEL_POST", channels, this::channelPost, "created_at", "status", null, "resource_link_id",
                        "resource_link_id, title, channel_type, link_url, posted_at, error_message"),
                new Source<>("SOCIAL_POST", social, this::social, "updated_at", "status", null, "resource_link_id",
                        "resource_link_id, target_id, platform, title, external_url, posted_at, created_at, error_message"));
    }

    public Map<String, Object> overview(int requestedLimit, String domain, String status) {
        var events = events(requestedLimit, domain, status);
        Map<String, Long> domains = new LinkedHashMap<>();
        Map<String, Map<String, Long>> statuses = new LinkedHashMap<>();
        for (Source<?> source : sources) {
            var counts = source.counts();
            statuses.put(source.domain, counts);
            domains.put(source.domain, counts.values().stream().mapToLong(Long::longValue).sum());
        }
        return Map.of("generatedAt", LocalDateTime.now(), "limit", limit(requestedLimit), "domains", domains, "movies", recentMovies(events),
                "statuses", statuses, "events", events, "retryPolicy", Map.of(
                        "unknown", "MANUAL_REVIEW", "publishing", "IN_FLIGHT", "cleanup", "VERIFY_CLEANUP",
                        "retryableSocial", List.of("PENDING", "PREPARE_FAILED")));
    }

    public List<Map<String, Object>> events(int requestedLimit, String domain, String status) {
        int size = limit(requestedLimit);
        List<Source<?>> selected = normalized(domain) == null ? sources : List.of(source(domain));
        List<Map<String, Object>> events = selected.stream()
                .flatMap(source -> source.read(size, normalized(status), null).stream())
                .sorted(NEWEST).limit(size).toList();
        checkTargets(events);
        return events;
    }

    private QueryWrapper<MovieMetadata> catalog() {
        return new QueryWrapper<MovieMetadata>()
                .select("id", "title_cn", "title_en", "category", "year", "season")
                .isNull("deleted_at").eq("status", "ACTIVE");
    }

    public record MovieOption(String movieId, String title, Integer year, String category, Integer season) {}

    private MovieOption option(MovieMetadata movie) {
        String title = movie.getTitleCn();
        if (title == null || title.isBlank()) title = movie.getTitleEn();
        return new MovieOption(movie.getId(), title == null || title.isBlank() ? movie.getId() : title,
                movie.getYear(), movie.getCategory(), movie.getSeason());
    }

    public List<MovieOption> searchMovies(String query) {
        String term = query == null ? "" : query.strip();
        if (term.isEmpty() || term.length() > 128) return List.of();
        // An ID is an exact lookup. LOCATE treats %, _ and backslashes as literal title text.
        Map<String, MovieOption> found = new LinkedHashMap<>();
        var exact = catalog().and(q -> q.apply("BINARY id = BINARY {0}", term)
                .or().eq("title_cn", term).or().eq("title_en", term));
        var partial = catalog().and(q -> q.apply("LOCATE({0}, title_cn) > 0", term)
                .or().apply("LOCATE({0}, title_en) > 0", term)
                .or().apply("LOCATE({0}, series_name) > 0", term)
                .or().apply("LOCATE({0}, aliases) > 0", term));
        for (var filter : List.of(exact, partial)) {
            movies.list(filter.orderByDesc("year", "id").last("LIMIT 15"))
                    .forEach(row -> found.putIfAbsent(row.getId(), option(row)));
            if (found.size() >= 15) break;
        }
        return found.values().stream().limit(15).toList();
    }

    private List<MovieOption> recentMovies(List<Map<String, Object>> events) {
        var ids = events.stream().map(event -> (String) event.get("movieId"))
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (!ids.isEmpty()) {
            var byId = new HashMap<String, MovieOption>();
            movies.list(catalog().in("id", ids)).forEach(row -> byId.put(row.getId(), option(row)));
            var options = ids.stream().map(byId::get).filter(Objects::nonNull).limit(15).toList();
            if (!options.isEmpty()) return options;
        }
        return movies.list(catalog().orderByDesc("updated_at", "id").last("LIMIT 15"))
                .stream().map(this::option).toList();
    }

    /** Keep a busy stage from crowding other publishing branches out of the movie view. */
    public Map<String, Object> flow(String movieId) {
        if (movieId == null || movieId.isBlank() || movieId.trim().length() > 128) {
            throw new IllegalArgumentException("Invalid movie id");
        }
        String id = movieId.trim();
        var movie = movies.getOne(catalog().eq("id", id).apply("BINARY id = BINARY {0}", id));
        if (movie == null) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Movie not found");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("movieId", id);
        result.put("title", option(movie).title());
        int perSource = 30;
        boolean truncated = false;
        List<Map<String, Object>> events = new ArrayList<>();
        for (Source<?> source : sources) {
            var rows = source.read(perSource + 1, null, Map.of("movieId", id));
            truncated |= rows.size() > perSource;
            events.addAll(rows.subList(0, Math.min(rows.size(), perSource)));
        }
        events.sort(NEWEST);
        checkTargets(events);
        result.put("events", events);
        result.put("truncated", truncated);
        return result;
    }

    public Map<String, Object> detail(String domain, long id) {
        var record = source(domain).find(id);
        if (record == null) throw new IllegalArgumentException("Automation record not found");
        // Bound related rows per table before merging. The selected row is always present, even if old.
        var related = sources.stream().flatMap(source -> source.read(MAX_ROWS, null, record).stream())
                .filter(row -> !record.get("domain").equals(row.get("domain")) || !record.get("recordId").equals(row.get("recordId")))
                .sorted(NEWEST).toList();
        List<Map<String, Object>> timeline = new ArrayList<>(related.stream().limit(MAX_ROWS - 1).toList());
        timeline.add(record);
        timeline.sort(NEWEST.reversed());
        checkTargets(timeline);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("record", record);
        result.put("timeline", timeline);
        result.put("truncated", related.size() >= MAX_ROWS);
        result.put("retryEligible", record.get("retryEligible"));
        result.put("retryBlockedReason", record.get("retryBlockedReason"));
        return result;
    }

    private Source<?> source(String name) {
        return sources.stream().filter(s -> s.domain.equals(normalized(name))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported automation domain"));
    }

    /** All SQL identifiers come from the fixed catalogue above. Filters are bound before LIMIT. */
    private record Source<T>(String domain, IService<T> service, Function<T, Map<String, Object>> project,
            String timeColumn, String stateColumn, String taskColumn, String linkColumn, String eventColumns) {
        private QueryWrapper<T> visible() {
            var query = new QueryWrapper<T>();
            if ("RESOURCE_LINK".equals(domain)) query.isNull("deleted_at");
            return query;
        }

        // Exclude task payloads, extraction codes, user keys and reply previews at the SQL boundary.
        private QueryWrapper<T> projection() {
            return visible().select("id", "movie_id", timeColumn, stateColumn, eventColumns);
        }

        Map<String, Object> find(long id) {
            T value = service.getOne(projection().eq("id", id));
            return value == null ? null : project.apply(value);
        }

        Map<String, Long> counts() {
            var query = visible().select(stateColumn + " AS status", "COUNT(*) AS cnt").groupBy(stateColumn);
            Map<String, Long> counts = new LinkedHashMap<>();
            for (var group : service.listMaps(query)) {
                String key = state((String) group.get("status"));
                if (group.get("cnt") instanceof Number n) counts.merge(key, n.longValue(), Long::sum);
            }
            return counts;
        }

        List<Map<String, Object>> read(int size, String status, Map<String, Object> anchor) {
            var query = projection();
            if (status != null) {
                query.apply("COALESCE(NULLIF(UPPER(TRIM(" + stateColumn + ")), ''), 'UNKNOWN') = {0}", status);
            }
            if (anchor != null) {
                // Match the most specific shared keys. Never widen a known task/link to all versions of the movie.
                boolean byTask = taskColumn != null && anchor.get("taskId") != null;
                boolean byLink = linkColumn != null && anchor.get("resourceLinkId") != null;
                if (byTask) query.eq(taskColumn, anchor.get("taskId"));
                if (byLink) query.eq(linkColumn, anchor.get("resourceLinkId"));
                if (!byTask && !byLink) {
                    if (!(anchor.get("movieId") instanceof String movie) || movie.isBlank()) return List.of();
                    query.eq("movie_id", movie);
                }
                if (domain.equals(anchor.get("domain"))) query.ne("id", anchor.get("recordId"));
            }
            return service.list(query.orderByDesc(timeColumn, "id").last("LIMIT " + size)).stream().map(project).toList();
        }
    }

    private void checkTargets(List<Map<String, Object>> rows) {
        var candidates = rows.stream().filter(row -> "SOCIAL_POST".equals(row.get("domain"))
                && Boolean.TRUE.equals(row.get("retryEligible"))).toList();
        var ids = candidates.stream().map(row -> (Long) row.get("targetId")).filter(Objects::nonNull).distinct().toList();
        Set<Long> enabled = ids.isEmpty() ? Set.of() : targets.list(new QueryWrapper<SocialPublishTarget>()
                .select("id", "enabled").in("id", ids)).stream()
                .filter(target -> Boolean.TRUE.equals(target.getEnabled())).map(SocialPublishTarget::getId).collect(Collectors.toSet());
        for (var row : candidates) {
            if (row.get("targetId") == null || !enabled.contains(row.get("targetId"))) block(row, "TARGET_UNAVAILABLE");
        }
    }

    private Map<String, Object> task(ResourceHubTask row) {
        var item = base("RESOURCE_HUB_TASK", row.getId(), row.getMovieId(), row.getUpdatedAt(), row.getStatus());
        item.put("taskId", row.getId());
        item.put("taskType", row.getTaskType());
        item.put("source", row.getSource());
        item.put("scheduledAt", row.getScheduledAt());
        item.put("startedAt", row.getStartedAt());
        item.put("finishedAt", row.getFinishedAt());
        item.put("attempts", row.getAttempts());
        item.put("maxAttempts", row.getMaxAttempts());
        boolean exhausted = row.getAttempts() != null && row.getMaxAttempts() != null && row.getAttempts() >= row.getMaxAttempts();
        // Resource Hub owns scheduling, cancellation and checkpoint recovery. FAILED is not runnable.
        classify(item, row.getLastError(), exhausted ? "ATTEMPTS_EXHAUSTED" : "RESOURCE_HUB_MANAGED");
        return item;
    }

    private Map<String, Object> discovery(ResourceDiscoveryResult row) {
        var item = base("RESOURCE_DISCOVERY", row.getId(), row.getMovieId(), row.getUpdatedAt(), row.getStatus());
        item.put("taskId", row.getTaskId());
        item.put("resourceLinkId", row.getResourceLinkId());
        item.put("source", row.getSource());
        item.put("title", row.getTitle());
        item.put("provider", row.getProvider());
        item.put("resourceType", row.getResourceType());
        item.put("externalUrl", externalUrl(row.getShareUrl()));
        item.put("createdAt", row.getCreatedAt());
        classify(item, row.getFailureReason(), "MANUAL_DISCOVERY_FLOW");
        var review = DirectoryReview.forRecord(row);
        if (review != null) item.put("directoryReview", review);
        return item;
    }

    private Map<String, Object> resource(ResourceLink row) {
        var item = base("RESOURCE_LINK", row.getId(), row.getMovieId(), row.getUpdatedAt(), row.getLinkStatus());
        item.put("resourceLinkId", row.getId());
        item.put("title", row.getName());
        item.put("provider", row.getProvider());
        item.put("resourceType", row.getType());
        item.put("externalUrl", externalUrl(row.getUrl()));
        item.put("source", row.getSource());
        item.put("resourceStatus", row.getStatus());
        item.put("validatedAt", row.getValidatedAt());
        classify(item, row.getLastCheckError(), "RESOURCE_REVIEW_REQUIRED");
        return item;
    }

    private Map<String, Object> botSearch(QqBotSearchLog row) {
        var item = base("QQ_BOT_SEARCH", row.getId(), row.getMovieId(), row.getCreatedAt(), row.getStatus());
        item.put("keyword", row.getKeyword());
        item.put("resourceCount", row.getResourceCount());
        classify(item, row.getFailureReason(), "SEARCH_IS_A_HISTORY_RECORD");
        return item;
    }

    private Map<String, Object> channelPost(QqChannelPostLog row) {
        var item = base("QQ_CHANNEL_POST", row.getId(), row.getMovieId(), row.getCreatedAt(), row.getStatus());
        item.put("resourceLinkId", row.getResourceLinkId());
        item.put("title", row.getTitle());
        item.put("platform", row.getChannelType());
        item.put("externalUrl", externalUrl(row.getLinkUrl()));
        item.put("postedAt", row.getPostedAt());
        classify(item, row.getErrorMessage(), "CHANNEL_HISTORY_ONLY");
        return item;
    }

    private Map<String, Object> social(SocialPostLog row) {
        var item = base("SOCIAL_POST", row.getId(), row.getMovieId(), row.getUpdatedAt(), row.getStatus());
        item.put("resourceLinkId", row.getResourceLinkId());
        item.put("targetId", row.getTargetId());
        item.put("platform", row.getPlatform());
        item.put("title", row.getTitle());
        item.put("externalUrl", externalUrl(row.getExternalUrl()));
        item.put("postedAt", row.getPostedAt());
        item.put("createdAt", row.getCreatedAt());
        String resolution = SocialPublishingService.tiebaResolution(row);
        if (resolution != null) {
            item.put("failureCode", null);
            block(item, resolution);
            return item;
        }
        boolean allowed = !"TIEBA".equals(row.getPlatform()) && SocialPublishingService.isRetryable(row.getStatus()) && row.getPostedAt() == null
                && normalized(row.getExternalUrl()) == null;
        classify(item, row.getErrorMessage(), allowed ? null : "STATE_DOES_NOT_ALLOW_AUTOMATIC_RETRY");
        return item;
    }

    private static Map<String, Object> base(String domain, Long id, String movieId, LocalDateTime at, String status) {
        var item = new LinkedHashMap<String, Object>();
        item.put("domain", domain);
        item.put("recordId", id);
        item.put("movieId", movieId);
        item.put("status", state(status));
        item.put("eventAt", at);
        return item;
    }

    static boolean uncertainAttempt(String error) {
        var message = Objects.toString(normalized(error), "");
        return message.contains("CLEANUP") || message.contains("清理未确认")
                || message.contains("UNKNOWN") || message.contains("UNCERTAIN")
                || message.contains("UNCONFIRMED") || message.contains("结果不明");
    }

    // Never pass upstream text, response bodies or reply previews through to the centre.
    private static void classify(Map<String, Object> item, String error, String reason) {
        String status = (String) item.get("status");
        String message = Objects.toString(normalized(error), "");
        String code = null;
        if (status.contains("CLEANUP") || message.contains("CLEANUP") || message.contains("清理未确认")) {
            reason = "CLEANUP_REQUIRES_VERIFICATION";
            code = "CLEANUP_UNCONFIRMED";
        } else if (status.equals("UNKNOWN") || uncertainAttempt(message)) {
            reason = "UNKNOWN_REQUIRES_REVIEW";
            code = "OUTCOME_UNKNOWN";
        } else if (Set.of("PREPARING", "PUBLISHING", "RUNNING").contains(status)) {
            reason = "IN_FLIGHT";
        } else if (Set.of("SUCCEEDED", "POSTED", "SAVED", "NORMAL", "LIBRARY_RESOURCE", "RESOURCE_SELECTION").contains(status)) {
            // A successful result may contain a fallback diagnostic. It is not a failed event.
            code = null;
        } else if (!message.isEmpty() || status.contains("FAIL") || status.equals("INVALID")) {
            if (message.contains("AUTH_REQUIRED") || message.contains("LOGIN_REQUIRED")) code = "LOGIN_REQUIRED";
            else if (message.contains("TIMEOUT") || message.contains("TIMED OUT")) code = "TIMEOUT";
            else if (message.contains("RATE_LIMIT") || message.contains("429")) code = "RATE_LIMITED";
            else if (message.contains("QUARK_FILE_PLAN_DESTINATION")) code = "QUARK_FILE_PLAN_DESTINATION";
            else code = "REVIEW_SOURCE_LOG";
        }
        item.put("failureCode", code);
        block(item, reason);
    }

    private static void block(Map<String, Object> item, String reason) {
        item.put("retryEligible", reason == null);
        item.put("retryBlockedReason", reason);
    }

    private static String externalUrl(String value) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value.trim());
            if (uri.getHost() == null || uri.getRawUserInfo() != null || !"https".equalsIgnoreCase(uri.getScheme())) return null;
            return "https://" + uri.getRawAuthority() + uri.getRawPath();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static int limit(int value) { return Math.min(Math.max(value, 1), MAX_ROWS); }
    private static String normalized(String value) { return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT); }
    private static String state(String value) { return Objects.toString(normalized(value), "UNKNOWN"); }
}
