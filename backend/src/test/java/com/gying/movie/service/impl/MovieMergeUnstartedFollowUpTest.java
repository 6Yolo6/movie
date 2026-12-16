package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class MovieMergeUnstartedFollowUpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FROM = "old", TO = "retained";
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 16, 10, 0);
    private static Map<String,Object> map(Object... values) {
        Map<String,Object> result = new HashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }
    private static Map<String,List<Map<String,Object>>> fixture() {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("mode", "TMDB_UPDATES_RESOURCE_V1"); payload.put("movieId", FROM); payload.put("metadataTaskId", 1);
        payload.put("tmdbId", 123); payload.put("tmdbType", "tv"); payload.put("season", 4); payload.put("year", 2026);
        payload.put("phase", "STRICT_MATCH"); payload.put("policy", "GYING_SEARCH_ONLY_P2P_METADATA_FILES");
        payload.put("blockedReason", "GYING_RESOURCE_DAILY_BUDGET_EXHAUSTED");
        var task = map("id", 10L, "task_type", "TMDB_GYING_RESOURCE", "source", "GYING", "movie_id", FROM,
                "tmdb_id", 123L, "tmdb_type", "tv", "keyword", ResourceHubHashUtils.sha256("tv/123/4/" + FROM),
                "status", "PENDING", "attempts", 0, "max_attempts", 3, "priority", 3, "last_error", null,
                "created_at", START.plusSeconds(2), "updated_at", START.plusMinutes(1), "scheduled_at", START.plusDays(1),
                "started_at", null, "finished_at", null, "payload", payload.toString());
        var source = map("id", FROM, "status", "ACTIVE", "deleted_at", null, "year", 2026, "category", "tv",
                "tmdb_id", 123L, "tmdb_type", "tv", "season", 4, "tmdb_last_sync_at", START.plusSeconds(1));
        var target = map("id", TO, "status", "ACTIVE", "deleted_at", null, "year", 2026, "category", "tv", "season", 4);
        var identity = map("id", 20L, "movie_id", FROM, "source", "TMDB", "source_type", "tv",
                "external_id", "123", "season", 4, "match_status", "CONFIRMED");
        var parent = map("id", 1L, "task_type", "METADATA_SYNC", "source", "TMDB", "movie_id", null,
                "status", "FAILED", "attempts", 1, "max_attempts", 3, "created_at", START.minusSeconds(1), "started_at", START,
                "finished_at", START.plusSeconds(3), "updated_at", START.plusSeconds(3));
        Map<String,List<Map<String,Object>>> all = new HashMap<>();
        all.put("resource_hub_task", List.of(task)); all.put("movie_metadata", List.of(source, target));
        all.put("movie_source_identity", List.of(identity)); all.put(MovieMergeUnstartedFollowUp.PARENT_ROWS, List.of(parent));
        for (String table : List.of("resource_discovery_result", "quark_transfer_task", "baidu_transfer_task", "xunlei_transfer_task",
                "resource_link", "qq_transfer_cleanup_job", "baidu_temporary_cleanup_job")) all.put(table, List.of());
        return all;
    }
    private static Map<String,Object> task(Map<String,List<Map<String,Object>>> all) { return all.get("resource_hub_task").get(0); }
    private static Map<String,Object> parent(Map<String,List<Map<String,Object>>> all) { return all.get(MovieMergeUnstartedFollowUp.PARENT_ROWS).get(0); }
    private static boolean allowed(Map<String,List<Map<String,Object>>> all) { return MovieMergeUnstartedFollowUp.cancelable(task(all), all, FROM, TO, JSON); }

    @Test void initialBudgetDeferredIntentIsRecognizedWithoutChangingTheCheckpoint() {
        var all = fixture(); var before = new HashMap<>(task(all)); var beforeParent = new HashMap<>(parent(all));
        assertEquals(1L, MovieMergeUnstartedFollowUp.parentId(task(all), JSON));
        assertTrue(allowed(all)); assertEquals(before, task(all)); assertEquals(beforeParent, parent(all));
        assertFalse(MovieMergeUnstartedFollowUp.cancelable(task(all), all, TO, FROM, JSON));
        assertFalse(MovieMergeUnstartedFollowUp.cancelable(task(all), all, FROM, FROM, JSON));
    }
    @Test void movieIntentUsesZeroSeasonEvenWithLegacyDefaultSeasonOnMetadata() throws Exception {
        var all = fixture(); var row = task(all); ObjectNode payload = (ObjectNode) JSON.readTree((String) row.get("payload"));
        payload.put("tmdbType", "movie"); payload.put("season", 0); row.put("payload", payload.toString());
        row.put("tmdb_type", "movie"); row.put("keyword", ResourceHubHashUtils.sha256("movie/123/0/" + FROM));
        for (var movie : all.get("movie_metadata")) { movie.put("category", "mv"); movie.put("season", 1); }
        all.get("movie_metadata").get(0).put("tmdb_type", "movie");
        var identity = all.get("movie_source_identity").get(0); identity.put("source_type", "movie"); identity.put("season", 0);
        assertTrue(allowed(all));
    }
    @Test void targetHistoryIsPreservedAndJdbcTimestampsAreAccepted() {
        var all = fixture(); var row = task(all);
        for (String field : List.of("created_at", "updated_at", "scheduled_at")) row.put(field, Timestamp.valueOf((LocalDateTime) row.get(field)));
        all.put("resource_link", List.of(map("id", 50L, "movie_id", TO, "status", "ACTIVE")));
        all.put("quark_transfer_task", List.of(map("id", 51L, "movie_id", TO, "status", "SUBMITTED")));
        assertTrue(allowed(all));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "FAILED", "UNKNOWN", "CANCELED", "ATTEMPTED", "NEGATIVE_ATTEMPT", "STRING_ATTEMPT", "MAX_ATTEMPTS",
            "STARTED", "FINISHED", "FOREIGN_SOURCE", "WRONG_TYPE", "WRONG_MOVIE", "ERROR", "WRONG_KEYWORD", "NO_SCHEDULE",
            "TEXT_SCHEDULE", "BACKWARD_SCHEDULE", "BACKWARD_UPDATE", "NO_CREATED", "HIDDEN_RESPONSE", "HIDDEN_SAVED_PATH",
            "NO_METADATA", "INACTIVE_METADATA", "WRONG_METADATA_TMDB", "NO_METADATA_SYNC", "WRONG_YEAR", "WRONG_SEASON",
            "NO_IDENTITY", "UNCONFIRMED_IDENTITY", "WRONG_IDENTITY", "DUPLICATE_IDENTITY", "NO_PARENT", "DUPLICATE_PARENT",
            "PARENT_ACTIVE", "PARENT_UNKNOWN", "PARENT_SOURCE", "PARENT_TYPE", "PARENT_NOT_STARTED", "PARENT_UNFINISHED",
            "PARENT_NOT_EXECUTED", "PARENT_FINISHED_TOO_EARLY", "PARENT_FINISHED_TOO_LATE", "PARENT_MOVIE", "NO_TASK_SNAPSHOT", "DUPLICATE_TASK"})
    void changedOrIncompletePersistedEvidenceRemainsBlocked(String scenario) {
        var all = fixture(); var row = task(all); var parent = parent(all);
        switch (scenario) {
            case "RUNNING", "FAILED", "UNKNOWN", "CANCELED" -> row.put("status", scenario);
            case "ATTEMPTED" -> row.put("attempts", 1);
            case "NEGATIVE_ATTEMPT" -> row.put("attempts", -1);
            case "STRING_ATTEMPT" -> row.put("attempts", "0");
            case "MAX_ATTEMPTS" -> row.put("max_attempts", 4);
            case "STARTED" -> row.put("started_at", START);
            case "FINISHED" -> row.put("finished_at", START);
            case "FOREIGN_SOURCE" -> row.put("source", "TMDB");
            case "WRONG_TYPE" -> row.put("task_type", "P2P_ARCHIVE");
            case "WRONG_MOVIE" -> row.put("movie_id", TO);
            case "ERROR" -> row.put("last_error", "unconfirmed transfer");
            case "WRONG_KEYWORD" -> row.put("keyword", "0".repeat(64));
            case "NO_SCHEDULE" -> row.remove("scheduled_at");
            case "TEXT_SCHEDULE" -> row.put("scheduled_at", "2026-12-17 10:00:00");
            case "BACKWARD_SCHEDULE" -> row.put("scheduled_at", START);
            case "BACKWARD_UPDATE" -> row.put("updated_at", START.minusDays(1));
            case "NO_CREATED" -> row.remove("created_at");
            case "HIDDEN_RESPONSE" -> row.put("response_payload", "{}");
            case "HIDDEN_SAVED_PATH" -> row.put("saved_path", "/saved");
            case "NO_METADATA" -> all.remove("movie_metadata");
            case "INACTIVE_METADATA" -> all.get("movie_metadata").get(0).put("status", "DELETED");
            case "WRONG_METADATA_TMDB" -> all.get("movie_metadata").get(0).put("tmdb_id", 999L);
            case "NO_METADATA_SYNC" -> all.get("movie_metadata").get(0).remove("tmdb_last_sync_at");
            case "WRONG_YEAR" -> all.get("movie_metadata").get(1).put("year", 2025);
            case "WRONG_SEASON" -> all.get("movie_metadata").get(1).put("season", 3);
            case "NO_IDENTITY" -> all.remove("movie_source_identity");
            case "UNCONFIRMED_IDENTITY" -> all.get("movie_source_identity").get(0).put("match_status", "AUTO");
            case "WRONG_IDENTITY" -> all.get("movie_source_identity").get(0).put("external_id", "999");
            case "DUPLICATE_IDENTITY" -> all.put("movie_source_identity", List.of(all.get("movie_source_identity").get(0), new HashMap<>(all.get("movie_source_identity").get(0))));
            case "NO_PARENT" -> all.remove(MovieMergeUnstartedFollowUp.PARENT_ROWS);
            case "DUPLICATE_PARENT" -> all.put(MovieMergeUnstartedFollowUp.PARENT_ROWS, List.of(parent, new HashMap<>(parent)));
            case "PARENT_ACTIVE" -> parent.put("status", "RUNNING");
            case "PARENT_UNKNOWN" -> parent.put("status", "UNKNOWN");
            case "PARENT_SOURCE" -> parent.put("source", "GYING");
            case "PARENT_TYPE" -> parent.put("task_type", "RESOURCE_DISCOVERY");
            case "PARENT_NOT_STARTED" -> parent.remove("started_at");
            case "PARENT_UNFINISHED" -> parent.remove("finished_at");
            case "PARENT_NOT_EXECUTED" -> parent.put("attempts", 0);
            case "PARENT_FINISHED_TOO_EARLY" -> parent.put("finished_at", START.plusSeconds(1));
            case "PARENT_FINISHED_TOO_LATE" -> parent.put("finished_at", START.plusDays(2));
            case "PARENT_MOVIE" -> parent.put("movie_id", "foreign");
            case "NO_TASK_SNAPSHOT" -> all.put("resource_hub_task", List.of());
            case "DUPLICATE_TASK" -> all.put("resource_hub_task", List.of(row, new HashMap<>(row)));
            default -> fail(scenario);
        }
        assertFalse(MovieMergeUnstartedFollowUp.cancelable(row, all, FROM, TO, JSON), scenario);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ARCHIVE_PHASE", "WRONG_MODE", "WRONG_POLICY", "WRONG_REASON", "ATTEMPTED_AT", "SELECTED_COUNT",
            "GYING_IDENTITY", "SHARE_URL", "HIDDEN_NESTED", "EXTRA_NULL", "WRONG_MOVIE", "STRING_TMDB", "WRONG_TMDB", "STRING_SEASON",
            "WRONG_SEASON", "STRING_YEAR", "NO_PARENT_ID", "NEGATIVE_PARENT_ID", "STRING_PARENT_ID", "WRONG_PARENT_ID", "ARRAY", "DUPLICATE_FIELD", "TRAILING_JSON"})
    void onlyTheExactPreClaimCheckpointCanBeCanceled(String scenario) throws Exception {
        var all = fixture(); var row = task(all); ObjectNode payload = (ObjectNode) JSON.readTree((String) row.get("payload"));
        switch (scenario) {
            case "ARCHIVE_PHASE" -> payload.put("phase", "ARCHIVE_QUEUED");
            case "WRONG_MODE" -> payload.put("mode", "RESOURCE_ONLY");
            case "WRONG_POLICY" -> payload.put("policy", "REMOTE_TRANSFER");
            case "WRONG_REASON" -> payload.put("blockedReason", "GYING_NO_STRICT_MATCH");
            case "ATTEMPTED_AT" -> payload.put("attemptedAt", START.toString());
            case "SELECTED_COUNT" -> payload.put("selectedCount", 0);
            case "GYING_IDENTITY" -> payload.put("gyingIdentityId", 55);
            case "SHARE_URL" -> payload.put("shareUrl", "https://example.test/s/identity");
            case "HIDDEN_NESTED" -> payload.putObject("checkpoint").put("status", "UNKNOWN");
            case "EXTRA_NULL" -> payload.putNull("response");
            case "WRONG_MOVIE" -> payload.put("movieId", TO);
            case "STRING_TMDB" -> payload.put("tmdbId", "123");
            case "WRONG_TMDB" -> payload.put("tmdbId", 999);
            case "STRING_SEASON" -> payload.put("season", "4");
            case "WRONG_SEASON" -> payload.put("season", 0);
            case "STRING_YEAR" -> payload.put("year", "2026");
            case "NO_PARENT_ID" -> payload.remove("metadataTaskId");
            case "NEGATIVE_PARENT_ID" -> payload.put("metadataTaskId", -1);
            case "STRING_PARENT_ID" -> payload.put("metadataTaskId", "1");
            case "WRONG_PARENT_ID" -> payload.put("metadataTaskId", 999);
            case "ARRAY", "DUPLICATE_FIELD", "TRAILING_JSON" -> { }
            default -> fail(scenario);
        }
        String raw = payload.toString();
        raw = switch (scenario) {
            case "ARRAY" -> "[]";
            case "DUPLICATE_FIELD" -> raw.substring(0, raw.length()-1) + ",\"phase\":\"STRICT_MATCH\"}";
            case "TRAILING_JSON" -> raw + " {}";
            default -> raw;
        };
        row.put("payload", raw); assertFalse(allowed(all), scenario);
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource_discovery_result", "quark_transfer_task", "baidu_transfer_task", "xunlei_transfer_task",
            "resource_link", "qq_transfer_cleanup_job", "baidu_temporary_cleanup_job", "resource_hub_task"})
    void anotherSourceMovieTaskOrSideEffectPreventsCancellation(String table) {
        var all = fixture(); var row = task(all); var evidence = map("id", 88L, "movie_id", FROM, "status", "SUCCEEDED");
        all.put(table, table.equals("resource_hub_task") ? List.of(row, evidence) : List.of(evidence));
        assertFalse(allowed(all), table);
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource_discovery_result", "quark_transfer_task", "baidu_transfer_task", "xunlei_transfer_task",
            "resource_link", "qq_transfer_cleanup_job", "baidu_temporary_cleanup_job"})
    void anIncompleteSideEffectSnapshotCannotBeTreatedAsEmpty(String table) {
        var all = fixture(); all.remove(table); assertFalse(allowed(all), table);
    }
}
