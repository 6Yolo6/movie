package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Proof for canceling an unstarted source-movie intent inside a reviewed, locked merge only. */
final class MovieMergeUnstartedFollowUp {
    static final String PARENT_ROWS = "movie_merge_followup_parents";
    private static final String TYPE = "TMDB_GYING_RESOURCE";
    private static final String MODE = "TMDB_UPDATES_RESOURCE_V1";
    private static final String BUDGET = "GYING_RESOURCE_DAILY_BUDGET_EXHAUSTED";
    private static final Set<String> PAYLOAD_KEYS = Set.of("mode", "movieId", "metadataTaskId", "tmdbId", "tmdbType",
            "season", "year", "phase", "policy", "blockedReason");
    private static final Set<String> TASK_COLUMNS = Set.of("id", "task_type", "movie_id", "tmdb_id", "tmdb_type", "keyword",
            "source", "status", "priority", "attempts", "max_attempts", "last_error", "payload", "scheduled_at",
            "started_at", "finished_at", "created_at", "updated_at");
    private static final List<String> SIDE_EFFECT_TABLES = List.of("resource_discovery_result", "quark_transfer_task",
            "baidu_transfer_task", "xunlei_transfer_task", "resource_link", "qq_transfer_cleanup_job", "baidu_temporary_cleanup_job");
    private static final Set<String> PARENT_TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELED");
    private MovieMergeUnstartedFollowUp() { }

    /** The caller must read these exact parent IDs into PARENT_ROWS, locking and fingerprinting them too. */
    static Long parentId(Map<String,Object> row, ObjectMapper json) {
        if (row == null || !TYPE.equals(row.get("task_type")) || !"GYING".equals(row.get("source"))) return null;
        try {
            JsonNode payload = payload(row, json);
            return positiveInteger(payload.path("metadataTaskId"));
        } catch (Exception invalid) { return null; }
    }

    /** Does not modify a task, cancel remote work, or authorize cancellation outside the merge transaction. */
    static boolean cancelable(Map<String,Object> row, Map<String,List<Map<String,Object>>> all,
            String from, String to, ObjectMapper json) {
        if (row == null || all == null || from == null || to == null || from.isBlank() || to.isBlank() || from.equals(to)
                || !TASK_COLUMNS.containsAll(row.keySet()) || positive(row.get("id")) == null
                || !TYPE.equals(row.get("task_type")) || !"GYING".equals(row.get("source"))
                || !from.equals(row.get("movie_id")) || !"PENDING".equals(row.get("status"))
                || !Long.valueOf(0).equals(integer(row.get("attempts"))) || !Long.valueOf(3).equals(integer(row.get("max_attempts")))
                || !Long.valueOf(3).equals(integer(row.get("priority"))) || row.get("started_at") != null || row.get("finished_at") != null
                || !(row.get("last_error") == null || BUDGET.equals(row.get("last_error")))) return false;
        LocalDateTime created = date(row.get("created_at")), updated = date(row.get("updated_at")), scheduled = date(row.get("scheduled_at"));
        if (created == null || updated == null || scheduled == null || updated.isBefore(created) || scheduled.isBefore(updated)) return false;
        for (String table : SIDE_EFFECT_TABLES) {
            if (!all.containsKey(table) || all.get(table) == null
                    || all.get(table).stream().anyMatch(value -> from.equals(value.get("movie_id")))) return false;
        }
        List<Map<String,Object>> tasks = all.get("resource_hub_task");
        if (tasks == null || tasks.stream().filter(value -> from.equals(value.get("movie_id"))).count() != 1
                || tasks.stream().filter(value -> positive(row.get("id")).equals(positive(value.get("id")))).count() != 1
                || tasks.stream().noneMatch(row::equals)) return false;
        Map<String,Object> source = unique(all.get("movie_metadata"), "id", from);
        Map<String,Object> target = unique(all.get("movie_metadata"), "id", to);
        if (!active(source) || !active(target)) return false;
        try {
            JsonNode payload = payload(row, json);
            Set<String> keys = new HashSet<>(); payload.fieldNames().forEachRemaining(keys::add);
            if (!PAYLOAD_KEYS.equals(keys) || !MODE.equals(payload.path("mode").textValue())
                    || !from.equals(payload.path("movieId").textValue()) || !"STRICT_MATCH".equals(payload.path("phase").textValue())
                    || !"GYING_SEARCH_ONLY_P2P_METADATA_FILES".equals(payload.path("policy").textValue())
                    || !BUDGET.equals(payload.path("blockedReason").textValue())) return false;
            Long tmdbId = positive(row.get("tmdb_id")), metadataTmdb = positive(source.get("tmdb_id"));
            String type = text(row.get("tmdb_type"));
            Long season = nonnegativeInteger(payload.path("season")), year = positiveInteger(payload.path("year"));
            if (tmdbId == null || !tmdbId.equals(metadataTmdb) || !tmdbId.equals(positiveInteger(payload.path("tmdbId")))
                    || !Set.of("movie", "tv").contains(type) || !type.equals(source.get("tmdb_type"))
                    || !type.equals(payload.path("tmdbType").textValue()) || date(source.get("tmdb_last_sync_at")) == null
                    || season == null || year == null || year < 1801 || year > 2200 || !year.equals(integer(source.get("year")))
                    || !year.equals(integer(target.get("year")))
                    || !ResourceHubHashUtils.sha256(type + "/" + tmdbId + "/" + season + "/" + from).equals(row.get("keyword"))) return false;
            if ("movie".equals(type)) {
                if (season != 0 || !"mv".equals(source.get("category")) || !"mv".equals(target.get("category"))) return false;
            } else if (season < 1 || season > 99 || !season.equals(integer(source.get("season")))
                    || !season.equals(integer(target.get("season"))) || !Set.of("tv", "ac").contains(text(source.get("category")))
                    || !Set.of("tv", "ac").contains(text(target.get("category")))) return false;
            List<Map<String,Object>> identities = all.get("movie_source_identity");
            if (identities == null) return false;
            List<Map<String,Object>> tmdb = identities.stream().filter(value -> from.equals(value.get("movie_id"))
                    && "TMDB".equals(value.get("source"))).toList();
            if (tmdb.size() != 1) return false;
            Map<String,Object> identity = tmdb.get(0);
            if (positive(identity.get("id")) == null || !"CONFIRMED".equals(identity.get("match_status"))
                    || !type.equals(identity.get("source_type")) || !tmdbId.toString().equals(identity.get("external_id"))
                    || !season.equals(integer(identity.get("season")))) return false;
            Long parentId = positiveInteger(payload.path("metadataTaskId"));
            Map<String,Object> parent = uniqueNumber(all.get(PARENT_ROWS), parentId);
            if (parent == null || parentId >= positive(row.get("id")) || !"METADATA_SYNC".equals(parent.get("task_type"))
                    || !"TMDB".equals(parent.get("source")) || parent.get("movie_id") != null
                    || !PARENT_TERMINAL.contains(text(parent.get("status")))) return false;
            Long attempts = positive(parent.get("attempts")), max = positive(parent.get("max_attempts"));
            LocalDateTime pc = date(parent.get("created_at")), ps = date(parent.get("started_at"));
            LocalDateTime pf = date(parent.get("finished_at")), pu = date(parent.get("updated_at"));
            return attempts != null && max != null && attempts <= max && pc != null && ps != null && pf != null && pu != null
                    && !ps.isBefore(pc) && !pf.isBefore(ps) && !pu.isBefore(pf)
                    && !created.isBefore(ps) && !created.isAfter(pf);
        } catch (Exception invalid) { return false; }
    }

    private static JsonNode payload(Map<String,Object> row, ObjectMapper json) throws java.io.IOException {
        if (!(row.get("payload") instanceof String raw) || raw.isBlank() || raw.length() > 16384)
            throw new IllegalArgumentException("Invalid follow-up payload");
        try (JsonParser parser = json.getFactory().createParser(raw)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode value = json.readTree(parser);
            if (value == null || !value.isObject() || parser.nextToken() != null) throw new IllegalArgumentException("Invalid follow-up payload");
            return value;
        }
    }
    private static Map<String,Object> unique(List<Map<String,Object>> rows, String key, String value) {
        if (rows == null) return null;
        List<Map<String,Object>> matches = rows.stream().filter(row -> value.equals(row.get(key))).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }
    private static Map<String,Object> uniqueNumber(List<Map<String,Object>> rows, Long id) {
        if (rows == null || id == null) return null;
        List<Map<String,Object>> matches = rows.stream().filter(row -> id.equals(positive(row.get("id")))).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }
    private static boolean active(Map<String,Object> row) { return row != null && "ACTIVE".equals(row.get("status")) && row.get("deleted_at") == null; }
    private static Long nonnegativeInteger(JsonNode value) { return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue() : null; }
    private static Long positiveInteger(JsonNode value) { Long result = nonnegativeInteger(value); return result != null && result > 0 ? result : null; }
    private static Long positive(Object value) { Long result = integer(value); return result != null && result > 0 ? result : null; }
    private static Long integer(Object value) {
        if (!(value instanceof Number)) return null;
        try { return new BigDecimal(value.toString()).longValueExact(); } catch (ArithmeticException | NumberFormatException invalid) { return null; }
    }
    private static String text(Object value) { return value == null ? "" : String.valueOf(value); }
    private static LocalDateTime date(Object value) {
        if (value instanceof LocalDateTime local) return local;
        return value instanceof Timestamp stamp ? stamp.toLocalDateTime() : null;
    }
}
