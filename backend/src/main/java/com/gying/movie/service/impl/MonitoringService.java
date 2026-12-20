package com.gying.movie.service.impl;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import com.gying.movie.security.ClientIpResolver;
import com.gying.movie.utils.BoundedTtlCache;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class MonitoringService {
    private static final Logger log = LoggerFactory.getLogger(MonitoringService.class);
    private static final String ACCESS_SQL = "INSERT INTO site_access_log(request_path,method,status_code,visitor_hash,user_agent_hash,referer,duration_ms,event_type,client_ip,user_agent) VALUES (?,?,?,?,?,?,?,?,?,?)";
    private static final String SEARCH_SQL = "INSERT INTO site_search_log(keyword,visitor_hash,source,result_count) VALUES (?,?,'WEB',?)";
    private static final String RESOURCE_OP_SQL = "INSERT INTO resource_operation_log(visitor_hash,movie_id,resource_link_id,operation_type,provider,status,error_message) VALUES (?,?,?,?,?,?,?)";
    private static final int BATCH_CAPACITY = 2048;
    private static final int BATCH_DRAIN_LIMIT = 256;
    private static final int HOT_SEARCH_BUFFER_CAPACITY = 2048;
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final BoundedTtlCache<String, List<Map<String, Object>>> hotKeywordsCache = new BoundedTtlCache<>(Duration.ofSeconds(60), 64);
    private final ArrayBlockingQueue<Object[]> accessQueue = new ArrayBlockingQueue<>(BATCH_CAPACITY);
    private final ArrayBlockingQueue<Object[]> searchQueue = new ArrayBlockingQueue<>(BATCH_CAPACITY);
    private final ArrayBlockingQueue<Object[]> resourceOpQueue = new ArrayBlockingQueue<>(BATCH_CAPACITY);
    private final ConcurrentHashMap<String, Long> hotSearchPending = new ConcurrentHashMap<>();
    private volatile boolean asyncBatching;
    private ScheduledExecutorService flusher;
    public MonitoringService(JdbcTemplate jdbc, StringRedisTemplate redis) { this.jdbc=jdbc; this.redis=redis; }

    @PostConstruct
    public void startAsyncFlush() {
        asyncBatching = true;
        flusher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "gying-telemetry-flush");
            thread.setDaemon(true);
            return thread;
        });
        flusher.scheduleWithFixedDelay(this::flushAll, 1500, 1500, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stopAsyncFlush() {
        asyncBatching = false;
        if (flusher != null) {
            flusher.shutdown();
            try {
                flusher.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        flushAll();
    }

    private void flushAll() {
        flushQueue(accessQueue, ACCESS_SQL, "access batch");
        flushQueue(searchQueue, SEARCH_SQL, "search batch");
        flushQueue(resourceOpQueue, RESOURCE_OP_SQL, "resource operation batch");
        flushHotSearches();
    }

    private void flushHotSearches() {
        if (hotSearchPending.isEmpty()) return;
        Set<String> touchedDays = new java.util.HashSet<>();
        for (String compositeKey : hotSearchPending.keySet()) {
            Long delta = hotSearchPending.remove(compositeKey);
            if (delta == null || delta <= 0L) continue;
            int sep = compositeKey.indexOf('\0');
            if (sep <= 0 || sep + 1 >= compositeKey.length()) continue;
            String day = compositeKey.substring(0, sep);
            String keyword = compositeKey.substring(sep + 1);
            String redisKey = "hot:search:" + day;
            double increment = delta.doubleValue();
            recordBestEffort("search cache", () -> redis.opsForZSet().incrementScore(redisKey, keyword, increment));
            touchedDays.add(redisKey);
        }
        for (String redisKey : touchedDays) {
            recordBestEffort("search cache ttl", () -> redis.expire(redisKey, 32, TimeUnit.DAYS));
        }
    }

    private void flushQueue(ArrayBlockingQueue<Object[]> queue, String sql, String label) {
        if (queue.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(Math.min(queue.size(), BATCH_DRAIN_LIMIT));
        while (!queue.isEmpty()) {
            batch.clear();
            queue.drainTo(batch, BATCH_DRAIN_LIMIT);
            if (batch.isEmpty()) break;
            recordBestEffort(label, () -> jdbc.batchUpdate(sql, batch));
        }
    }

    public void access(String path,String method,int status,long duration,HttpServletRequest request,String eventType) {
        Object[] row = new Object[] {
                safePath(path), cut(method, 10), status, visitorHash(request),
                RegistrationService.sha256(header(request, "User-Agent")), safePath(header(request, "Referer")),
                duration, eventType, clientIp(request), rawUserAgent(request)
        };
        if (asyncBatching) {
            accessQueue.offer(row);
            return;
        }
        try { jdbc.update(ACCESS_SQL, row); }
        catch(Exception ignored) { }
    }
    public void search(String keyword,long resultCount,HttpServletRequest request) {
        String normalized = normalizeKeyword(keyword);
        if (normalized == null) return;
        long boundedCount = Math.max(0, Math.min(Integer.MAX_VALUE, resultCount));
        Object[] row = new Object[] { normalized, visitorHash(request), boundedCount };
        // Neither telemetry store is a prerequisite for returning the movie query.
        if (asyncBatching) {
            searchQueue.offer(row);
            String compositeKey = LocalDate.now() + "\0" + normalized;
            if (hotSearchPending.containsKey(compositeKey) || hotSearchPending.size() < HOT_SEARCH_BUFFER_CAPACITY) {
                hotSearchPending.merge(compositeKey, 1L, Long::sum);
            }
        } else {
            recordBestEffort("search database", () -> jdbc.update(SEARCH_SQL, normalized, row[1], boundedCount));
            recordBestEffort("search cache", () -> {
                String key = "hot:search:" + LocalDate.now();
                redis.opsForZSet().incrementScore(key, normalized, 1D);
                redis.expire(key, 32, TimeUnit.DAYS);
            });
        }
    }
    public void resourceOperation(String movieId,Long resourceId,String type,String provider,String status,String error,HttpServletRequest request) {
        Object[] row = new Object[] {
                visitorHash(request), cut(movieId, 64), resourceId, cut(type, 30), cut(provider, 50), cut(status, 30), cut(error, 500)
        };
        if (asyncBatching) {
            resourceOpQueue.offer(row);
            return;
        }
        recordBestEffort("resource operation database", () -> jdbc.update(RESOURCE_OP_SQL, row));
    }

    private void recordBestEffort(String destination, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            // Exception messages and stack traces may contain private request or connection data.
            log.warn("Unable to record {} telemetry: type={}", destination, error.getClass().getSimpleName());
        }
    }
    public Map<String,Object> overview() {
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("date", LocalDate.now().toString());
        out.put("timeZone", "Asia/Shanghai");
        // Page-view beacons are stored alongside API calls, but are not API requests.
        out.putAll(jdbc.queryForMap("""
                SELECT COALESCE(SUM(event_type='API'),0) requestsToday,
                       COUNT(DISTINCT CASE WHEN event_type='PAGE_VIEW' THEN visitor_hash END) visitorsToday,
                       COALESCE(SUM(event_type='PAGE_VIEW'),0) pageViewsToday,
                       COALESCE(SUM(event_type='API' AND status_code>=400 AND status_code<500),0) clientErrorsToday,
                       COALESCE(SUM(event_type='API' AND status_code>=500),0) serverErrorsToday
                FROM site_access_log WHERE created_at>=CURDATE()
                """));
        out.putAll(jdbc.queryForMap("SELECT COUNT(*) searchesToday FROM site_search_log WHERE created_at>=CURDATE()"));
        out.putAll(jdbc.queryForMap("SELECT COUNT(*) resourceOperationsToday FROM resource_operation_log WHERE created_at>=CURDATE()"));
        out.putAll(jdbc.queryForMap("""
                SELECT COALESCE(SUM(status='POSTED'),0) socialPostedToday,
                       COALESCE(SUM(status IN ('FAILED','PREPARE_FAILED')),0) socialFailedToday,
                       COALESCE(SUM(status IN ('PENDING','PREPARING','PUBLISHING')),0) socialPendingToday,
                       COALESCE(SUM(status='UNKNOWN'),0) socialUnknownToday
                FROM social_post_log WHERE created_at>=CURDATE()
                """));
        out.put("traffic", jdbc.queryForList("""
                SELECT DATE_FORMAT(created_at,'%Y-%m-%d') day,
                       COALESCE(SUM(event_type='API'),0) requests,
                       COUNT(DISTINCT CASE WHEN event_type='PAGE_VIEW' THEN visitor_hash END) visitors,
                       COALESCE(SUM(event_type='PAGE_VIEW'),0) pageViews,
                       COALESCE(SUM(event_type='API' AND status_code>=500),0) serverErrors
                FROM site_access_log WHERE created_at>=DATE_SUB(CURDATE(),INTERVAL 13 DAY)
                GROUP BY DATE_FORMAT(created_at,'%Y-%m-%d') ORDER BY day
                """));
        out.put("hotSearches", hotSearches(LocalDate.now(), 10));
        return out;
    }

    /**
     * Returns resource-health statistics and a page in three bounded SQL reads.
     * Summary deliberately ignores linkStatus so its buckets remain comparable
     * with the independently filtered page. UNKNOWN includes NULL/blank and any
     * status that is not one of the three persisted health states.
     */
    public Map<String, Object> resourceHealthPage(String provider, String keyword,
            String linkStatus, int page, int size) {
        String normalizedProvider = provider == null || "all".equalsIgnoreCase(provider.trim())
                ? "" : provider.trim();
        String term = keyword == null ? "" : keyword.trim();
        if (normalizedProvider.length() > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provider must be at most 50 characters");
        }
        if (term.length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Search must be at most 100 characters");
        }
        String selectedStatus = normalizeResourceHealthStatus(linkStatus);

        ResourceHealthFilter filter = resourceHealthFilter(normalizedProvider, term);
        String summarySql = "SELECT COUNT(*) total, "
                + "COALESCE(SUM(CASE WHEN " + resourceHealthBucket("NORMAL") + " THEN 1 ELSE 0 END),0) normal, "
                + "COALESCE(SUM(CASE WHEN " + resourceHealthBucket("INVALID") + " THEN 1 ELSE 0 END),0) invalid, "
                + "COALESCE(SUM(CASE WHEN " + resourceHealthBucket("SUSPECTED_INVALID") + " THEN 1 ELSE 0 END),0) suspectedInvalid, "
                + "COALESCE(SUM(CASE WHEN " + resourceHealthBucket("UNKNOWN") + " THEN 1 ELSE 0 END),0) unknown "
                + "FROM resource_link rl LEFT JOIN movie_metadata mm ON mm.id=rl.movie_id "
                + filter.where();
        Map<String, Object> summaryRow = jdbc.queryForMap(summarySql, filter.args().toArray());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", number(summaryRow.get("total")));
        summary.put("normal", number(summaryRow.get("normal")));
        summary.put("invalid", number(summaryRow.get("invalid")));
        summary.put("suspectedInvalid", number(summaryRow.get("suspectedInvalid")));
        summary.put("unknown", number(summaryRow.get("unknown")));

        ResourceHealthFilter pageFilter = filter.withStatus(selectedStatus);
        Long totalValue = jdbc.queryForObject("SELECT COUNT(*) FROM resource_link rl "
                + "LEFT JOIN movie_metadata mm ON mm.id=rl.movie_id " + pageFilter.where(),
                Long.class, pageFilter.args().toArray());
        long total = totalValue == null ? 0L : totalValue;
        int limit = Math.min(Math.max(size, 1), 100);
        long pages = (total + limit - 1) / limit;
        int current = (int) Math.min(Math.max(page, 1), Math.max(pages, 1));
        List<Map<String, Object>> rows = List.of();
        if (total > 0) {
            List<Object> args = new ArrayList<>(pageFilter.args());
            args.add(limit);
            args.add(((long) current - 1) * limit);
            List<Map<String, Object>> raw = jdbc.queryForList("SELECT rl.id,rl.movie_id,rl.name,rl.type,rl.provider,rl.url,"
                    + "rl.link_status,rl.status,rl.audit_status,rl.source,rl.source_ref,rl.validated_at,"
                    + "rl.last_check_error,rl.created_at,rl.updated_at,"
                    + "COALESCE(mm.title_cn,mm.title_en,rl.name) movie_title,mm.category movie_category,"
                    + "(SELECT CONCAT(CASE WHEN LOWER(si.source_type)='movie' THEN 'mv' ELSE LOWER(si.source_type) END,'/',si.external_id) "
                    + "FROM movie_source_identity si WHERE si.source='GYING' AND si.movie_id=mm.id "
                    + "AND si.match_status IN ('AUTO','CONFIRMED') AND LOWER(si.source_type) IN ('movie','mv','tv','ac') "
                    + "ORDER BY (si.match_status='CONFIRMED') DESC,si.confidence DESC,si.id DESC LIMIT 1) gying_movie_key "
                    + "FROM resource_link rl LEFT JOIN movie_metadata mm ON mm.id=rl.movie_id "
                    + pageFilter.where() + " ORDER BY rl.created_at DESC,rl.id DESC LIMIT ? OFFSET ?", args.toArray());
            rows = raw.stream().map(this::resourceHealthRow).toList();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("records", rows);
        result.put("total", total);
        result.put("page", current);
        result.put("size", limit);
        result.put("pages", pages);
        result.put("linkStatus", selectedStatus == null ? "all" : selectedStatus);
        return result;
    }

    private Map<String, Object> resourceHealthRow(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("movieId", row.get("movie_id"));
        out.put("movieTitle", row.get("movie_title"));
        out.put("movieCategory", row.get("movie_category"));
        out.put("gyingMovieKey", row.get("gying_movie_key"));
        out.put("name", row.get("name"));
        out.put("type", row.get("type"));
        out.put("provider", row.get("provider"));
        out.put("url", row.get("url"));
        out.put("linkStatus", row.get("link_status"));
        out.put("status", row.get("status"));
        out.put("auditStatus", row.get("audit_status"));
        out.put("source", row.get("source"));
        out.put("sourceRef", row.get("source_ref"));
        out.put("validatedAt", row.get("validated_at"));
        out.put("lastCheckError", row.get("last_check_error"));
        out.put("createdAt", row.get("created_at"));
        out.put("updatedAt", row.get("updated_at"));
        return out;
    }

    private ResourceHealthFilter resourceHealthFilter(String provider, String term) {
        List<Object> args = new ArrayList<>();
        List<String> predicates = new ArrayList<>(List.of("rl.status='ACTIVE' AND rl.deleted_at IS NULL"));
        if (!provider.isBlank()) {
            predicates.add("rl.provider=?");
            args.add(provider);
        }
        if (!term.isBlank()) {
            String escaped = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            predicates.add("(rl.movie_id LIKE ? ESCAPE '!' OR rl.name LIKE ? ESCAPE '!' "
                    + "OR rl.url LIKE ? ESCAPE '!' OR rl.provider LIKE ? ESCAPE '!' "
                    + "OR mm.title_cn LIKE ? ESCAPE '!' OR mm.title_en LIKE ? ESCAPE '!')");
            for (int i = 0; i < 6; i++) args.add(escaped);
        }
        return new ResourceHealthFilter(" WHERE " + String.join(" AND ", predicates), args);
    }

    private String normalizeResourceHealthStatus(String value) {
        if (value == null || value.isBlank() || "all".equalsIgnoreCase(value.trim())) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("NORMAL", "INVALID", "SUSPECTED_INVALID", "UNKNOWN").contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid resource link status");
        }
        return normalized;
    }

    private String resourceHealthBucket(String bucket) {
        String value = "UPPER(COALESCE(NULLIF(TRIM(rl.link_status),''),'UNKNOWN'))";
        return switch (bucket) {
            case "NORMAL", "INVALID", "SUSPECTED_INVALID" -> value + "='" + bucket + "'";
            case "UNKNOWN" -> value + " NOT IN ('NORMAL','INVALID','SUSPECTED_INVALID')";
            default -> throw new IllegalArgumentException("Unsupported resource bucket");
        };
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private record ResourceHealthFilter(String where, List<Object> args) {
        ResourceHealthFilter withStatus(String value) {
            if (value == null) return this;
            String condition = switch (value) {
                case "NORMAL", "INVALID", "SUSPECTED_INVALID", "UNKNOWN" -> "(" +
                        (value.equals("UNKNOWN")
                                ? "UPPER(COALESCE(NULLIF(TRIM(rl.link_status),''),'UNKNOWN')) NOT IN ('NORMAL','INVALID','SUSPECTED_INVALID')"
                                : "UPPER(COALESCE(NULLIF(TRIM(rl.link_status),''),'UNKNOWN'))='" + value + "'") + ")";
                default -> throw new IllegalArgumentException("Unsupported resource status");
            };
            return new ResourceHealthFilter(where + " AND " + condition, args);
        }
    }

    public List<Map<String,Object>> hotSearches(LocalDate date, int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        try {
            var set = redis.opsForZSet().reverseRangeWithScores("hot:search:" + date, 0, safeLimit - 1L);
            if (set != null && !set.isEmpty()) {
                return set.stream().map(v -> Map.<String,Object>of("keyword", String.valueOf(v.getValue()),
                        "count", v.getScore() == null ? 0 : v.getScore().longValue())).toList();
            }
        } catch (Exception ignored) {
            // A cache outage must not hide the rest of the database-backed dashboard.
        }
        return jdbc.queryForList("""
                SELECT keyword,COUNT(*) count FROM site_search_log
                WHERE created_at>=? AND created_at<? GROUP BY keyword ORDER BY count DESC,keyword LIMIT ?
                """, java.sql.Date.valueOf(date), java.sql.Date.valueOf(date.plusDays(1)), safeLimit);
    }

    /** Aggregated hot search keywords for the public search box (recent days, Redis first, MySQL fallback). */
    public List<Map<String,Object>> hotKeywords(int days,int limit) {
        int safeDays=Math.min(Math.max(days,1),30);
        int safeLimit=Math.min(Math.max(limit,1),20);
        String cacheKey = safeDays + ":" + safeLimit;
        if (asyncBatching) {
            return hotKeywordsCache.getOrCompute(cacheKey, () -> computeHotKeywords(safeDays, safeLimit));
        }
        return computeHotKeywords(safeDays, safeLimit);
    }

    private List<Map<String, Object>> computeHotKeywords(int safeDays, int safeLimit) {
        Map<String,Double> merged=new LinkedHashMap<>();
        try {
            LocalDate today=LocalDate.now();
            for(int offset=0;offset<safeDays;offset++){
                var tuples=redis.opsForZSet().reverseRangeWithScores("hot:search:"+today.minusDays(offset),0,49);
                if(tuples==null)continue;
                for(var tuple:tuples){
                    String keyword=tuple.getValue()==null?null:String.valueOf(tuple.getValue()).trim();
                    if(keyword==null||keyword.isBlank())continue;
                    merged.merge(keyword,tuple.getScore()==null?0D:tuple.getScore(),Double::sum);
                }
            }
        } catch(Exception ignored) { }
        if(merged.isEmpty()){
            try {
                jdbc.queryForList(
                        "SELECT keyword,COUNT(*) hits FROM site_search_log WHERE created_at>=? GROUP BY keyword ORDER BY hits DESC LIMIT ?",
                        java.sql.Date.valueOf(LocalDate.now().minusDays(safeDays-1L)),safeLimit)
                    .forEach(row->{
                        Object keyword=row.get("keyword");
                        if(keyword==null)return;
                        Object hits=row.get("hits");
                        merged.put(String.valueOf(keyword).trim(),hits instanceof Number number?number.doubleValue():0D);
                    });
            } catch(Exception ignored) { }
        }
        List<Map<String, Object>> result = merged.entrySet().stream()
                .filter(entry->!entry.getKey().isEmpty())
                .sorted((left,right)->Double.compare(right.getValue(),left.getValue()))
                .limit(safeLimit)
                .map(entry->Map.<String,Object>of("keyword",entry.getKey(),"count",entry.getValue().longValue()))
                .toList();
        return result;
    }
    public Map<String,Object> logs(String q,int page,int size) {
        String term=q==null?"":q.trim(); int limit=Math.min(Math.max(size,1),100),offset=(Math.max(page,1)-1)*limit; String like="%"+term+"%";
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("access",jdbc.queryForList("SELECT id,request_path,method,status_code,duration_ms,event_type,created_at,client_ip,user_agent FROM site_access_log WHERE ?='' OR request_path LIKE ? OR client_ip LIKE ? OR user_agent LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?",term,like,like,like,limit,offset));
        out.put("searches",jdbc.queryForList("SELECT id,keyword,source,result_count,created_at FROM site_search_log WHERE ?='' OR keyword LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?",term,like,limit,offset));
        out.put("resourceOperations",jdbc.queryForList("SELECT id,movie_id,resource_link_id,operation_type,provider,status,error_message,created_at FROM resource_operation_log WHERE ?='' OR movie_id LIKE ? OR operation_type LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?",term,like,like,limit,offset));
        out.put("qqSearches",jdbc.queryForList("SELECT id,keyword,status,movie_id,resource_count,failure_reason,created_at FROM qq_bot_search_log WHERE ?='' OR keyword LIKE ? OR status LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?",term,like,like,limit,offset));
        out.put("socialPosts",jdbc.queryForList("SELECT id,platform,title,status,error_message,posted_at,created_at FROM social_post_log WHERE ?='' OR title LIKE ? OR status LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?",term,like,like,limit,offset));
        return out;
    }
    /** Fetch only the selected stream. The legacy multi-stream endpoint remains compatible. */
    public Map<String,Object> logPage(String type, String q, String status, int page, int size) {
        LogDefinition definition = logDefinition(type);
        String filter = status == null ? "all" : status.trim().toLowerCase(Locale.ROOT);
        String statusSql = statusCondition(type, filter);
        String term = q == null ? "" : q.trim();
        if (term.length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Search must be at most 100 characters");
        }
        int limit = Math.min(Math.max(size, 1), 100);
        List<Object> args = new ArrayList<>();
        List<String> predicates = new ArrayList<>();
        if (!term.isEmpty()) {
            String like = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            List<String> matches = new ArrayList<>();
            for (String column : definition.searchColumns()) {
                matches.add(column + " LIKE ? ESCAPE '!' ");
                args.add(like);
            }
            predicates.add("(" + String.join(" OR ", matches) + ")");
        }
        if (!statusSql.isEmpty()) predicates.add("(" + statusSql + ")");
        String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + definition.table() + where,
                Long.class, args.toArray());
        long total = count == null ? 0 : count;
        long pages = (total + limit - 1) / limit;
        int current = (int) Math.min(Math.max(page, 1), Math.max(pages, 1));
        List<Map<String,Object>> records = List.of();
        if (total > 0) {
            args.add(limit);
            args.add(((long) current - 1) * limit);
            records = jdbc.queryForList("SELECT " + definition.columns() + " FROM " + definition.table()
                    + where + " ORDER BY id DESC LIMIT ? OFFSET ?", args.toArray());
        }
        return Map.of("records", records, "total", total, "page", current, "size", limit, "pages", pages);
    }

    private record LogDefinition(String table, String columns, List<String> searchColumns) { }

    private static LogDefinition logDefinition(String type) {
        // SQL identifiers are entirely server-owned, never interpolated from request parameters.
        if (type == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown log type");
        return switch (type) {
            case "access" -> new LogDefinition("site_access_log",
                    "id,request_path,method,status_code,duration_ms,event_type,created_at,client_ip,user_agent",
                    List.of("request_path", "method", "CAST(status_code AS CHAR)", "client_ip", "user_agent"));
            case "searches" -> new LogDefinition("site_search_log",
                    "id,keyword,source,result_count,created_at", List.of("keyword", "source"));
            case "resourceOperations" -> new LogDefinition("resource_operation_log",
                    "id,movie_id,resource_link_id,operation_type,provider,status,error_message,created_at",
                    List.of("movie_id", "CAST(resource_link_id AS CHAR)", "operation_type", "provider", "error_message"));
            case "qqSearches" -> new LogDefinition("qq_bot_search_log",
                    "id,keyword,status,movie_id,resource_count,failure_reason,created_at",
                    List.of("keyword", "status", "movie_id", "failure_reason"));
            case "socialPosts" -> new LogDefinition("social_post_log",
                    "id,platform,title,status,error_message,posted_at,created_at",
                    List.of("title", "status", "platform", "error_message"));
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown log type");
        };
    }

    private static String statusCondition(String type, String status) {
        if ("all".equals(status)) return "";
        if ("access".equals(type)) {
            return switch (status) {
                case "success" -> "status_code>=200 AND status_code<400";
                case "failure" -> "status_code>=400";
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported status filter");
            };
        }
        if ("searches".equals(type)) {
            return switch (status) {
                case "success" -> "result_count>0";
                case "failure" -> "result_count=0";
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported status filter");
            };
        }
        if ("socialPosts".equals(type)) {
            return switch (status) {
                case "success" -> "status='POSTED'";
                case "failure" -> "status IN ('FAILED','PREPARE_FAILED')";
                case "pending" -> "status IN ('PENDING','PREPARING','PUBLISHING')";
                case "attention" -> "status='UNKNOWN'";
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported status filter");
            };
        }
        return switch (status) {
            case "success" -> "status IN ('SUCCESS','SUCCEEDED','OK','SAVED','NORMAL','DONE','ACTIVE','PUBLISHED','LIBRARY_RESOURCE','RESOURCE_SELECTION')";
            case "failure" -> "status IN ('FAILED','FAIL','ERROR','REJECTED','DENIED','TIMEOUT','INVALID','NOT_FOUND','NO_RESULT','NO_METADATA','NO_RESOURCE','INVALID_RESOURCE','TRANSFER_FAILED','EXPIRED','RATE_LIMITED','UNSUPPORTED_PROVIDER')";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported status filter");
        };
    }

    public static String visitorHash(HttpServletRequest r){return RegistrationService.sha256(clientIp(r)+"|"+header(r,"User-Agent"));}
    // Only the security filter may resolve forwarded IPs; never read client-supplied IP headers here.
    private static String clientIp(HttpServletRequest r){return ClientIpResolver.resolved(r);}
    private static String rawUserAgent(HttpServletRequest r) {
        String value = r.getHeader("User-Agent");
        if (value == null) return null;
        // Preserve the received header; bound by Unicode characters, not UTF-16 halves.
        int length = value.codePointCount(0, value.length());
        return length <= 1024 ? value : value.substring(0, value.offsetByCodePoints(0, 1024));
    }
    private static String header(HttpServletRequest r,String name){String v=r.getHeader(name);return v==null?"":v;}
    private static String normalizeKeyword(String s){if(s==null)return null;String v=s.trim().replaceAll("\\s+"," ");return v.length()<2||v.length()>100?null:v;}
    private static String safePath(String value) {
        if (value == null || value.isBlank()) return null;
        try { return cut(URI.create(value).getPath(), 500); }
        catch (IllegalArgumentException ignored) { return null; }
    }
    private static String cut(String s,int n){if(s==null)return null;return s.length()>n?s.substring(0,n):s;}
}
