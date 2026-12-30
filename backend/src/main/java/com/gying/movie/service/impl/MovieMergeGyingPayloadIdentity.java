package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Recognizes immutable upstream GYING IDs for validation only; never rewrites stored history. */
final class MovieMergeGyingPayloadIdentity {
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELED", "CANCELLED", "IGNORED");
    private static final Set<String> WEEKLY_STATUSES = Set.of("PUBLISHED", "ALREADY_PUBLISHED", "DUPLICATE_SKIPPED");
    private static final Set<String> WEEKLY_SOURCES = Set.of("RECENT", "WEEKLY_POPULAR");
    private static final Set<String> ITEM_KEYS = Set.of("mid", "source", "status");
    private static final Set<String> ENTRY_KEYS = Set.of("attempts", "data", "fingerprint", "source");
    private static final Set<String> DATA_KEYS = Set.of("mid", "season", "title", "typeCode", "year");
    private MovieMergeGyingPayloadIdentity() { }

    static ObjectNode sanitizeCopy(String fromMovieId, String toMovieId, Map<String,Object> row,
            JsonNode payload, List<Map<String,Object>> identities) {
        if (!(payload instanceof ObjectNode object)) throw new IllegalArgumentException("Expected object task payload");
        ObjectNode safe = object.deepCopy();
        if (fromMovieId == null || toMovieId == null || fromMovieId.equals(toMovieId)
                || !toMovieId.matches("[A-Za-z0-9]{1,100}") || row == null || identities == null
                || !positive(row.get("id"))
                || !(row.get("status") instanceof String status) || !TERMINAL.contains(status) || !finished(row.get("finished_at"))
                || row.get("movie_id") != null && !toMovieId.equals(row.get("movie_id"))
                || object.has("movieId")) return safe;
        if ("WEEKLY_TRANSFER".equals(row.get("task_type")) && "GYING_WEEKLY".equals(row.get("source")))
            sanitizeWeekly(safe, toMovieId, identities);
        else if ("METADATA_SYNC".equals(row.get("task_type")) && "GYING".equals(row.get("source")))
            sanitizeMetadata(safe, toMovieId, identities);
        return safe;
    }

    private static void sanitizeWeekly(ObjectNode safe, String target, List<Map<String,Object>> identities) {
        String type = safe.path("typeCode").asText("");
        if (!safe.path("items").isArray() || !Set.of("mv", "tv", "ac").contains(type)
                || !trustedIdentity(identities, target, type, type.equals("mv") ? 0 : 1)) return;
        for (JsonNode item : safe.path("items")) {
            if (!(item instanceof ObjectNode object) || !text(item.get("mid"), target)
                    || !WEEKLY_SOURCES.contains(item.path("source").asText(""))) continue;
            String status = item.path("status").asText("");
            boolean known = exactKeys(object, ITEM_KEYS) && (WEEKLY_STATUSES.contains(status)
                    || status.equals("ALREADY_PUBLISHED_NEEDS_REPAIR"));
            boolean failed = status.equals("FAILED") && exactKeys(object, Set.of("mid", "source", "status", "errorType"))
                    && Set.of("BadGateway", "ResponseStatusException").contains(item.path("errorType").asText(""));
            if (known || failed) object.remove("mid");
        }
    }

    private static void sanitizeMetadata(ObjectNode safe, String target, List<Map<String,Object>> identities) {
        if (!text(safe.get("source"), "UPDATES") || !safe.path("crawl").isObject()
                || !text(safe.path("crawl").get("mode"), "UPDATES") || !safe.path("crawl").path("pending").isObject()) return;
        var entries = safe.path("crawl").path("pending").fields();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (!(entry.getValue() instanceof ObjectNode item) || !exactKeys(item, ENTRY_KEYS)
                    || !(item.get("data") instanceof ObjectNode data) || !exactKeys(data, DATA_KEYS)
                    || !text(data.get("mid"), target) || !data.path("typeCode").isTextual()
                    || !data.path("title").isTextual() || data.path("title").textValue().isBlank()
                    || !integer(item.get("attempts"), 0, 3) || !item.path("source").isTextual()) continue;
            String type = data.path("typeCode").textValue();
            int season;
            if (type.equals("mv") && data.path("season").isNull()) season = 0;
            else if (Set.of("tv", "ac").contains(type) && integer(data.get("season"), 1, 99)) season = data.path("season").intValue();
            else continue;
            if (!(data.path("year").isNull() || integer(data.get("year"), 1800, 2200))
                    || !entry.getKey().equals(type + "/" + target + "/" + season)
                    || !sourceType(item.path("source").textValue(), type)
                    || !trustedIdentity(identities, target, type, season)) continue;
            TreeMap<String,JsonNode> sorted = new TreeMap<>();
            data.fields().forEachRemaining(field -> sorted.put(field.getKey(), field.getValue()));
            String fingerprint = ResourceHubHashUtils.sha256(sorted.toString());
            if (text(item.get("fingerprint"), fingerprint)) data.remove("mid");
        }
    }

    private static boolean trustedIdentity(List<Map<String,Object>> identities, String target, String type, int season) {
        boolean found = false;
        for (Map<String,Object> identity : identities) {
            if (identity == null || !target.equals(identity.get("movie_id")) || !"GYING".equals(identity.get("source"))
                    || !(identity.get("match_status") instanceof String match) || !Set.of("AUTO", "CONFIRMED").contains(match)
                    || !type.equals(identity.get("source_type")) || !number(identity.get("season"), season)) continue;
            if (!positive(identity.get("id"))
                    || !target.equals(identity.get("external_id"))) return false;
            found = true;
        }
        return found;
    }

    private static boolean sourceType(String source, String type) {
        return switch (type) {
            case "mv" -> Set.of("HITS_MOVIE", "CSCORE_MOVIE", "TIME_MOVIE", "SCORE_MOVIE").contains(source);
            case "tv" -> Set.of("HITS_TV", "CSCORE_TV", "TIME_TV", "SCORE_TV").contains(source);
            case "ac" -> Set.of("HITS_ANIME", "CSCORE_ANIME", "TIME_ANIME", "SCORE_ANIME").contains(source);
            default -> false;
        };
    }
    private static boolean exactKeys(ObjectNode node, Set<String> keys) {
        Set<String> actual = new HashSet<>(); node.fieldNames().forEachRemaining(actual::add); return actual.equals(keys);
    }
    private static boolean text(JsonNode value, String expected) { return value != null && value.isTextual() && expected.equals(value.textValue()); }
    private static boolean integer(JsonNode value, int low, int high) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= low && value.intValue() <= high;
    }
    private static boolean number(Object value, int expected) {
        return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                ? ((Number)value).longValue() == expected : false;
    }
    private static boolean positive(Object value) {
        return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                ? ((Number)value).longValue() > 0 : false;
    }
    private static boolean finished(Object value) { return value instanceof LocalDateTime || value instanceof Timestamp; }
}
