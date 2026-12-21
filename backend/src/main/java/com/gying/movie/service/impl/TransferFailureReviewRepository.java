package com.gying.movie.service.impl;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Read-only, parameterized reads of persisted failure evidence; never reads credentials or QQ user fields. */
@Repository
public class TransferFailureReviewRepository {
    public static final List<String> KINDS = List.of(
            "QUARK_TASK", "BAIDU_TASK", "XUNLEI_TASK", "DISCOVERY", "QQ_SEARCH", "HUB_TASK");
    private final JdbcTemplate jdbc;

    public TransferFailureReviewRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record FailureRow(String kind, long recordId, String movieId, String movieTitle,
            String provider, String source, String sourceRef, String origin, String phase,
            String failureCode, String failureReason, LocalDateTime occurredAt, String status,
            Long discoveryId, Long resourceLinkId, String version) { }

    public List<FailureRow> failuresAfter(String kind, long afterId, int size) {
        Source source = source(kind);
        int limit = Math.min(Math.max(size, 1), 500);
        return jdbc.query(source.select() + " WHERE t.id>? AND (" + source.failurePredicate()
                        + ") ORDER BY t.id LIMIT ?",
                (rs, index) -> map(rs, kind), afterId, limit);
    }

    public List<FailureRow> failuresAfter(String kind, long afterId, LocalDateTime updatedSince, int size) {
        if (updatedSince == null) return failuresAfter(kind, afterId, size);
        Source source = source(kind);
        int limit = Math.min(Math.max(size, 1), 500);
        return jdbc.query(source.select() + " WHERE t.id>? AND " + source.updatedExpr() + ">=? AND ("
                        + source.failurePredicate() + ") ORDER BY t.id LIMIT ?",
                (rs, index) -> map(rs, kind), afterId, Timestamp.valueOf(updatedSince), limit);
    }

    public Optional<FailureRow> failure(String kind, Long recordId) {
        if (recordId == null || recordId <= 0) return Optional.empty();
        Source source = source(kind);
        return jdbc.query(source.select() + " WHERE t.id=? AND (" + source.failurePredicate() + ")",
                (rs, index) -> map(rs, kind), recordId).stream().findFirst();
    }

    /** Metadata enrichment only; a retry can change this row but cannot replace a captured diagnostic. */
    public Optional<FailureRow> record(String kind, Long recordId) {
        if (recordId == null || recordId <= 0) return Optional.empty();
        Source source = source(kind);
        return jdbc.query(source.select() + " WHERE t.id=?", (rs, index) -> map(rs, kind), recordId)
                .stream().findFirst();
    }

    /** At most one bounded query per record kind; a missing row is reported separately from its historic state. */
    public Map<String, String> currentStatuses(Collection<TransferFailureReviewEvent> records) {
        Map<String, List<Long>> ids = new LinkedHashMap<>();
        for (var event : records) {
            if (event.recordId() != null) ids.computeIfAbsent(event.kind(), ignored -> new ArrayList<>()).add(event.recordId());
        }
        Map<String, String> result = new LinkedHashMap<>();
        ids.forEach((kind, values) -> {
            List<Long> unique = values.stream().distinct().limit(100).toList();
            Source source = source(kind);
            String placeholders = String.join(",", java.util.Collections.nCopies(unique.size(), "?"));
            unique.forEach(id -> result.put(kind + ":" + id, "MISSING"));
            try {
                jdbc.query("SELECT id,status FROM " + source.table() + " WHERE id IN (" + placeholders + ")",
                        rs -> { result.put(kind + ":" + rs.getLong("id"), rs.getString("status")); }, unique.toArray());
            } catch (RuntimeException unavailable) {
                unique.forEach(id -> result.put(kind + ":" + id, "UNAVAILABLE"));
            }
        });
        return result;
    }

    private FailureRow map(ResultSet rs, String kind) throws SQLException {
        Timestamp time = rs.getTimestamp("occurred_at");
        return new FailureRow(kind, rs.getLong("record_id"), rs.getString("movie_id"), rs.getString("movie_title"),
                rs.getString("provider"), rs.getString("source"), rs.getString("source_ref"), rs.getString("origin"),
                rs.getString("phase"), rs.getString("failure_code"), rs.getString("failure_reason"),
                time == null ? null : time.toLocalDateTime(), rs.getString("status"),
                nullableLong(rs, "discovery_id"), nullableLong(rs, "resource_link_id"), rs.getString("version"));
    }

    private Source source(String kind) {
        return switch (kind) {
            case "QUARK_TASK" -> transfer("quark_transfer_task", "QUARK", "NULL");
            case "BAIDU_TASK" -> transfer("baidu_transfer_task", "BAIDU", "t.phase");
            case "XUNLEI_TASK" -> transfer("xunlei_transfer_task", "XUNLEI", "NULL");
            case "DISCOVERY" -> discovery();
            case "QQ_SEARCH" -> qq();
            case "HUB_TASK" -> hub();
            default -> throw new IllegalArgumentException("Unsupported failure record kind");
        };
    }

    private Source transfer(String table, String provider, String phase) {
        // table/provider/phase are only the above constants, never request values.
        String select = "SELECT t.id record_id,t.movie_id,mm.title_cn movie_title,'" + provider + "' provider,"
                + "d.source,d.source_ref," + json("t.request_payload", "origin") + " origin,"
                + phase + " phase,NULL failure_code,t.last_error failure_reason,"
                + "COALESCE(t.updated_at,t.finished_at,t.created_at) occurred_at,t.status,"
                + "t.discovery_result_id discovery_id,d.resource_link_id,"
                + "CONCAT(COALESCE(t.attempts,0),':',COALESCE(t.updated_at,t.finished_at,t.created_at)) version "
                + "FROM " + table + " t LEFT JOIN resource_discovery_result d ON d.id=t.discovery_result_id "
                + "LEFT JOIN movie_metadata mm ON mm.id=t.movie_id";
        return new Source(table, select, "UPPER(COALESCE(t.status,'')) IN ('FAILED','UNKNOWN','REVIEW_REQUIRED','ACTION_REQUIRED','ERROR','CLEANUP_FAILED')"
                + " OR (TRIM(COALESCE(t.last_error,''))<>'' AND UPPER(COALESCE(t.status,'')) "
                + "NOT IN ('SUCCEEDED','SAVED','PUBLISHED','CLEANED','CANCELED','CANCELLED'))",
                "COALESCE(t.updated_at,t.finished_at,t.created_at)");
    }

    private Source discovery() {
        String select = "SELECT t.id record_id,t.movie_id,mm.title_cn movie_title,t.provider,t.source,t.source_ref,"
                + "NULL origin,NULL phase,NULL failure_code,t.failure_reason,COALESCE(t.updated_at,t.created_at) occurred_at,"
                + "t.status,t.id discovery_id,t.resource_link_id,CAST(COALESCE(t.updated_at,t.created_at) AS CHAR) version "
                + "FROM resource_discovery_result t LEFT JOIN movie_metadata mm ON mm.id=t.movie_id";
        return new Source("resource_discovery_result", select,
                "UPPER(COALESCE(t.status,'')) IN ('FAILED','ACTION_REQUIRED','ERROR','INVALID','REJECTED')"
                        + " OR (TRIM(COALESCE(t.failure_reason,''))<>'' AND UPPER(COALESCE(t.status,'')) "
                        + "NOT IN ('SUCCEEDED','SAVED','PUBLISHED','CLEANED','CANCELED','CANCELLED'))",
                "COALESCE(t.updated_at,t.created_at)");
    }

    private Source qq() {
        String select = "SELECT t.id record_id,t.movie_id,mm.title_cn movie_title,'QQ' provider,'QQ_BOT' source,"
                + "NULL source_ref,'QQ_BOT' origin,NULL phase,NULL failure_code,t.failure_reason,t.created_at occurred_at,"
                + "t.status,NULL discovery_id,NULL resource_link_id,CAST(t.created_at AS CHAR) version "
                + "FROM qq_bot_search_log t LEFT JOIN movie_metadata mm ON mm.id=t.movie_id";
        return new Source("qq_bot_search_log", select,
                "TRIM(COALESCE(t.failure_reason,''))<>'' OR UPPER(COALESCE(t.status,'')) "
                        + "IN ('FAILED','ERROR','TRANSFER_FAILED','PARTIAL','ACTION_REQUIRED')",
                "t.created_at");
    }

    private Source hub() {
        String cleanupError = json("t.payload", "cleanupError");
        String select = "SELECT t.id record_id,t.movie_id,mm.title_cn movie_title,"
                + "COALESCE(NULLIF(" + json("t.payload", "provider") + ",''),'UNKNOWN') provider,t.source,NULL source_ref,"
                + json("t.payload", "origin") + " origin," + json("t.payload", "phase") + " phase,"
                + json("t.payload", "failureCode") + " failure_code,"
                + "COALESCE(NULLIF(t.last_error,'')," + cleanupError + ") failure_reason,"
                + "COALESCE(t.updated_at,t.finished_at,t.created_at) occurred_at,t.status,"
                + "NULL discovery_id,NULL resource_link_id,"
                + "CONCAT(COALESCE(t.attempts,0),':',COALESCE(t.updated_at,t.created_at)) version "
                + "FROM resource_hub_task t LEFT JOIN movie_metadata mm ON mm.id=t.movie_id";
        return new Source("resource_hub_task", select,
                "UPPER(COALESCE(t.status,'')) IN ('FAILED','ACTION_REQUIRED','ERROR','CLEANUP_FAILED')"
                        + " OR TRIM(COALESCE(t.last_error,''))<>'' OR TRIM(COALESCE(" + cleanupError + ",''))<>''",
                "COALESCE(t.updated_at,t.finished_at,t.created_at)");
    }

    private static String json(String column, String key) {
        return "NULLIF(CASE WHEN JSON_VALID(" + column + ") THEN JSON_UNQUOTE(JSON_EXTRACT(" + column + ",'$." + key + "')) END,'null')";
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private record Source(String table, String select, String failurePredicate, String updatedExpr) { }
}
