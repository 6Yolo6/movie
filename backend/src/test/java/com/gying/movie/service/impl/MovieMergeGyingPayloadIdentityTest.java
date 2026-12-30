package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class MovieMergeGyingPayloadIdentityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FROM = "tmdb_movie_1437511", TO = "Xm50M", KEY = "mv/" + TO + "/0";
    private static Map<String,Object> row(String type) {
        var row = new HashMap<String,Object>();
        row.put("id", 7L); row.put("status", "FAILED"); row.put("finished_at", LocalDateTime.of(2026, 12, 16, 18, 0));
        row.put("task_type", type); row.put("source", type.equals("WEEKLY_TRANSFER") ? "GYING_WEEKLY" : "GYING");
        return row;
    }
    private static Map<String,Object> identity(String type, int season) {
        return new HashMap<>(Map.of("id", 8L, "movie_id", TO, "source", "GYING", "source_type", type,
                "external_id", TO, "season", season, "match_status", "AUTO"));
    }
    private static ObjectNode weekly() {
        var payload = JSON.createObjectNode(); payload.put("typeCode", "mv");
        payload.put("intervalDays", 1); payload.put("maxItemsPerSource", 20);
        payload.putArray("sources").addObject().put("source", "RECENT").put("status", "FAILED");
        payload.putArray("items").addObject().put("mid", TO).put("source", "RECENT").put("status", "ALREADY_PUBLISHED");
        return payload;
    }
    private static ObjectNode metadata() {
        var payload = JSON.createObjectNode(); payload.put("source", "UPDATES"); payload.put("maxItems", 10);
        var crawl = payload.putObject("crawl"); crawl.put("mode", "UPDATES");
        crawl.putObject("completed");
        var entry = crawl.putObject("pending").putObject(KEY);
        entry.put("source", "TIME_MOVIE"); entry.put("attempts", 0);
        entry.putObject("data").put("mid", TO).putNull("season").put("title", "Example film").put("typeCode", "mv").put("year", 2026);
        refingerprint(KEY, entry);
        return payload;
    }
    private static ObjectNode pending(ObjectNode payload) { return (ObjectNode)payload.path("crawl").path("pending"); }
    private static ObjectNode entry(ObjectNode payload) { return (ObjectNode)pending(payload).get(KEY); }
    private static ObjectNode data(ObjectNode payload) { return (ObjectNode)entry(payload).get("data"); }
    private static void refingerprint(String key, ObjectNode item) {
        item.put("fingerprint", new MetadataUpdatesCheckpoint.Candidate(item.path("source").asText(), key,
                (ObjectNode)item.get("data")).fingerprint());
    }
    private static ObjectNode sanitize(String type, ObjectNode payload) {
        return MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row(type), payload, List.of(identity("mv", 0)));
    }
    private static boolean containsExact(JsonNode node, String id) {
        if (node.isTextual()) return id.equals(node.textValue());
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) { var field = fields.next(); if (id.equals(field.getKey()) || containsExact(field.getValue(), id)) return true; }
        } else if (node.isArray()) for (JsonNode child : node) if (containsExact(child, id)) return true;
        return false;
    }

    @Test void weeklyUpstreamHistoryIsRecognizedWithoutChangingInputOrOtherReferences() {
        for (String match : List.of("AUTO", "CONFIRMED")) {
            var payload = weekly(); var items = payload.withArray("items"); items.removeAll();
            for (String source : List.of("RECENT", "WEEKLY_POPULAR")) for (String status : List.of("PUBLISHED", "ALREADY_PUBLISHED", "DUPLICATE_SKIPPED"))
                items.addObject().put("mid", TO).put("source", source).put("status", status);
            items.addObject().put("mid", FROM).put("source", "RECENT").put("status", "PUBLISHED");
            items.addObject().put("mid", "Another").put("source", "RECENT").put("status", "PUBLISHED");
            var trusted = identity("mv", 0); trusted.put("match_status", match);
            var original = payload.deepCopy();
            var safe = MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("WEEKLY_TRANSFER"), payload, List.of(trusted));
            assertFalse(containsExact(safe, TO)); assertTrue(containsExact(safe, FROM));
            assertEquals("Another", safe.path("items").get(7).path("mid").textValue());
            assertEquals(original, payload); assertNotSame(payload, safe);
            ((ObjectNode)safe.path("items").get(0)).put("status", "changed-in-copy");
            assertEquals(original, payload);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "PENDING", "UNKNOWN", "SUBMITTED", "REVIEW_REQUIRED", "NULL_STATUS", "NO_FINISH", "INVALID_FINISH", "SOURCE_ROW", "FOREIGN_ROW", "WRONG_SOURCE", "WRONG_TASK", "NO_ID", "FRACTIONAL_ID", "MIXED_MOVIE_ID"})
    void onlyFinalizedKnownTasksReceiveAnUpstreamIdentityException(String scenario) {
        var row = row("WEEKLY_TRANSFER"); var payload = weekly();
        switch (scenario) {
            case "NULL_STATUS" -> row.remove("status");
            case "NO_FINISH" -> row.remove("finished_at");
            case "INVALID_FINISH" -> row.put("finished_at", "yesterday");
            case "SOURCE_ROW" -> row.put("movie_id", FROM);
            case "FOREIGN_ROW" -> row.put("movie_id", "Another");
            case "WRONG_SOURCE" -> row.put("source", "OTHER");
            case "WRONG_TASK" -> row.put("task_type", "DISCOVER");
            case "NO_ID" -> row.remove("id");
            case "FRACTIONAL_ID" -> row.put("id", 7.5);
            case "MIXED_MOVIE_ID" -> payload.put("movieId", FROM);
            default -> row.put("status", scenario);
        }
        var original = payload.deepCopy();
        assertEquals(original, MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row, payload, List.of(identity("mv", 0))));
        assertEquals(original, payload);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_IDENTITY", "SOURCE_OWNER", "OTHER_PROVIDER", "WRONG_TYPE", "WRONG_MID", "WRONG_SEASON", "REJECTED", "PENDING", "NULL_MATCH", "NO_ID", "CONFLICTING_IDENTITY"})
    void identityRequiresTheExactTrustedTargetTypeMidAndSeason(String scenario) {
        var trusted = identity("mv", 0); var identities = new ArrayList<Map<String,Object>>(); identities.add(trusted);
        switch (scenario) {
            case "NO_IDENTITY" -> identities.clear();
            case "SOURCE_OWNER" -> trusted.put("movie_id", FROM);
            case "OTHER_PROVIDER" -> trusted.put("source", "TMDB");
            case "WRONG_TYPE" -> trusted.put("source_type", "tv");
            case "WRONG_MID" -> trusted.put("external_id", "Other");
            case "WRONG_SEASON" -> trusted.put("season", 1);
            case "NULL_MATCH" -> trusted.remove("match_status");
            case "NO_ID" -> trusted.remove("id");
            case "CONFLICTING_IDENTITY" -> { var conflicting = identity("mv", 0); conflicting.put("external_id", "Other"); identities.add(conflicting); }
            default -> trusted.put("match_status", scenario);
        }
        var payload = weekly();
        assertEquals(payload, MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("WEEKLY_TRANSFER"), payload, identities));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN_SOURCE", "FAILED", "FAILED_WITH_ERROR", "ERROR_ON_SUCCESS", "EXTRA_LOCAL_ID", "UNKNOWN_NESTED", "WRONG_TYPE", "NUMERIC_MID"})
    void weeklyItemsRequireTheKnownSuccessfulAuditShape(String scenario) {
        var payload = weekly(); var item = (ObjectNode)payload.path("items").get(0);
        switch (scenario) {
            case "UNKNOWN_SOURCE" -> item.put("source", "OTHER");
            case "FAILED" -> item.put("status", "FAILED");
            case "FAILED_WITH_ERROR" -> { item.put("status", "FAILED"); item.put("errorType", "IOException"); }
            case "ERROR_ON_SUCCESS" -> item.put("errorType", "IOException");
            case "EXTRA_LOCAL_ID" -> item.put("movieId", FROM);
            case "UNKNOWN_NESTED" -> item.putObject("unknown").put("mid", TO);
            case "WRONG_TYPE" -> payload.put("typeCode", "tv");
            case "NUMERIC_MID" -> item.put("mid", 42);
            default -> throw new AssertionError(scenario);
        }
        assertEquals(payload, sanitize("WEEKLY_TRANSFER", payload));
    }

    @Test void unknownNestedReferencesStayVisibleToTheCallersRecursiveGuard() {
        for (String type : List.of("WEEKLY_TRANSFER", "METADATA_SYNC")) {
            var payload = type.equals("WEEKLY_TRANSFER") ? weekly() : metadata();
            payload.putObject("unknown").put("target", TO).put("source", FROM);
            var safe = sanitize(type, payload);
            assertTrue(containsExact(safe, TO)); assertTrue(containsExact(safe, FROM));
            assertEquals(payload.get("unknown"), safe.get("unknown"));
            if (type.equals("WEEKLY_TRANSFER")) assertFalse(safe.path("items").get(0).has("mid"));
            else assertFalse(data(safe).has("mid"));
        }
    }

    @Test void metadataUsesTheOriginalCheckpointFingerprintAndPreservesItsEntireStoredHistory() {
        var payload = metadata(); var original = payload.deepCopy();
        var safe = sanitize("METADATA_SYNC", payload);
        assertFalse(containsExact(safe, TO)); assertFalse(data(safe).has("mid"));
        assertTrue(pending(safe).has(KEY)); assertEquals(entry(payload).get("fingerprint"), entry(safe).get("fingerprint"));
        assertEquals(original, payload);
        data(safe).put("title", "changed-in-copy"); assertEquals(original, payload);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WRONG_KEY", "WRONG_KEY_TYPE", "WRONG_KEY_SEASON", "WRONG_SOURCE", "WRONG_DATA_TYPE", "NON_NULL_MOVIE_SEASON", "STRING_SEASON", "BAD_YEAR", "STRING_YEAR", "BLANK_TITLE", "EXTRA_DATA", "EXTRA_ENTRY", "NO_DATA_KEY", "BAD_FINGERPRINT", "BAD_ATTEMPTS", "STRING_ATTEMPTS", "WRONG_MODE", "WRONG_PAYLOAD_SOURCE", "SOURCE_MID", "MIXED_MOVIE_ID"})
    void metadataRejectsSchemaDriftEvenWhenItsDataFingerprintIsRecomputed(String scenario) {
        var payload = metadata(); var pending = pending(payload); var entry = entry(payload); var data = data(payload);
        String key = KEY;
        switch (scenario) {
            case "WRONG_KEY" -> key = "mv/Another/0";
            case "WRONG_KEY_TYPE" -> key = "tv/" + TO + "/0";
            case "WRONG_KEY_SEASON" -> key = "mv/" + TO + "/1";
            case "WRONG_SOURCE" -> entry.put("source", "TIME_TV");
            case "WRONG_DATA_TYPE" -> data.put("typeCode", "movie");
            case "NON_NULL_MOVIE_SEASON" -> data.put("season", 1);
            case "STRING_SEASON" -> data.put("season", "0");
            case "BAD_YEAR" -> data.put("year", 2201);
            case "STRING_YEAR" -> data.put("year", "2026");
            case "BLANK_TITLE" -> data.put("title", " ");
            case "EXTRA_DATA" -> data.put("movieId", FROM);
            case "EXTRA_ENTRY" -> entry.putObject("unknown").put("id", TO);
            case "NO_DATA_KEY" -> data.remove("year");
            case "BAD_ATTEMPTS" -> entry.put("attempts", 4);
            case "STRING_ATTEMPTS" -> entry.put("attempts", "0");
            case "WRONG_MODE" -> ((ObjectNode)payload.get("crawl")).put("mode", "RANGE");
            case "WRONG_PAYLOAD_SOURCE" -> payload.put("source", "OTHER");
            case "SOURCE_MID" -> data.put("mid", FROM);
            case "MIXED_MOVIE_ID" -> payload.put("movieId", FROM);
            case "BAD_FINGERPRINT" -> { }
            default -> throw new AssertionError(scenario);
        }
        if (!key.equals(KEY)) { pending.remove(KEY); pending.set(key, entry); }
        refingerprint(key, entry);
        if (scenario.equals("BAD_FINGERPRINT")) entry.put("fingerprint", "0".repeat(64));
        assertEquals(payload, sanitize("METADATA_SYNC", payload), scenario);
    }

    @Test void seriesMetadataRequiresTheExactPositiveSeasonAndSourceType() {
        for (String type : List.of("tv", "ac")) {
            var payload = metadata(); var pending = pending(payload); var entry = (ObjectNode)pending.remove(KEY);
            var data = (ObjectNode)entry.get("data"); data.put("typeCode", type); data.put("season", 4);
            entry.put("source", type.equals("tv") ? "TIME_TV" : "TIME_ANIME");
            String key = type + "/" + TO + "/4"; pending.set(key, entry); refingerprint(key, entry);
            var safe = MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("METADATA_SYNC"), payload, List.of(identity(type, 4)));
            assertFalse(containsExact(safe, TO)); assertTrue(containsExact(payload, TO));
            assertEquals(payload, MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("METADATA_SYNC"), payload, List.of(identity(type, 1))));
        }
    }

    @Test void sourceAndForeignMidsInTheSameBacklogAreNeverReinterpretedAsTargetHistory() {
        var payload = metadata(); var other = entry(payload).deepCopy();
        ((ObjectNode)other.get("data")).put("mid", FROM); refingerprint("mv/" + FROM + "/0", other);
        pending(payload).set("mv/" + FROM + "/0", other);
        var safe = sanitize("METADATA_SYNC", payload);
        assertFalse(containsExact(safe, TO)); assertTrue(containsExact(safe, FROM));
        assertEquals(other, pending(safe).get("mv/" + FROM + "/0"));
    }

    @Test void malformedOrMissingContextCannotAlterAnyPayload() {
        var payload = weekly();
        assertEquals(payload, MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, null, payload, List.of()));
        assertEquals(payload, MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("WEEKLY_TRANSFER"), payload, null));
        assertEquals(payload, MovieMergeGyingPayloadIdentity.sanitizeCopy(TO, TO, row("WEEKLY_TRANSFER"), payload, List.of(identity("mv", 0))));
        assertThrows(IllegalArgumentException.class, () -> MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM, TO, row("WEEKLY_TRANSFER"), JSON.createArrayNode(), List.of()));
    }
    @Test void televisionHistoryAcceptsOnlyRecognizedItemReceiptsAndFirstSeasonIdentity() {
        var payload=weekly().put("typeCode","tv");
        var items=payload.withArray("items");
        items.addObject().put("mid",TO).put("source","RECENT").put("status","ALREADY_PUBLISHED_NEEDS_REPAIR");
        for (String error : List.of("BadGateway","ResponseStatusException"))
            items.addObject().put("mid",TO).put("source","WEEKLY_POPULAR").put("status","FAILED").put("errorType",error);
        var task=row("WEEKLY_TRANSFER"); var ids=List.of(identity("tv",1));
        assertFalse(containsExact(MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM,TO,task,payload,ids),TO));
        assertTrue(containsExact(MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM,TO,task,payload,List.of(identity("tv",2))),TO));
        ((ObjectNode)items.get(2)).put("movieId",FROM);
        assertTrue(containsExact(MovieMergeGyingPayloadIdentity.sanitizeCopy(FROM,TO,task,payload,ids),TO));
    }
}
