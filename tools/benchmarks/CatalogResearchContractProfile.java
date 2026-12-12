package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

public final class CatalogResearchContractProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 3 || !List.of("standalone", "shared").contains(arguments[0])) {
            throw new IllegalArgumentException("Use standalone/shared input output");
        }
        boolean sharedMode = arguments[0].equals("shared");
        MutableJdbc jdbc = new MutableJdbc();
        CatalogResearchService service = new CatalogResearchService(jdbc, MAPPER);
        CatalogSnapshotService shared = sharedMode ? new CatalogSnapshotService(jdbc, MAPPER) : null;
        if (shared != null) field(service, "sharedCatalog").set(service, shared);
        ObjectNode evidence = MAPPER.createObjectNode();
        ArrayNode initial = documents(service);
        check(initial.size() == 10, "Complete synthetic dataset");
        if (!sharedMode) {
            check(initial.get(0).path("genres").isArray(), "SQL null remains an empty array");
            for (int index : List.of(2, 3, 4, 5)) check(!initial.get(index).has("genres"), "Non-array JSON stays absent");
            check(initial.get(6).path("genres").isArray() && initial.get(6).path("genres").isEmpty(), "Invalid JSON yields an empty array");
            check(initial.get(7).path("genres").equals(MAPPER.readTree(MutableJdbc.ARRAYS.get(7))), "Mixed array values remain exact");
        }
        for (String name : List.of("titleCn", "summary", "doubanScore", "year", "season", "runtimeMinutes")) {
            check(!initial.get(8).has(name), "Missing scalar fields stay absent: " + name);
        }
        check(initial.get(9).path("embeddingText").asText().length() == 2200, "Embedding truncation boundary");
        for (JsonNode document : initial) {
            check(document.path("fingerprint").asText().equals(CatalogResearchService.fingerprint(document.path("embeddingText").asText())), "Fingerprint matches embedding text");
        }
        evidence.set("initialDocuments", initial);
        Object cached = field(service, "cached").get(service);
        check(field(cached, "lexical").get(cached) == null, "Documents do not build lexical index");
        check(field(cached, "actors").get(cached) == null && field(cached, "directors").get(cached) == null, "Documents do not build people dictionaries");
        check(documents(service).equals(initial), "Repeated pages preserve all fields");
        ObjectNode changedPage = (ObjectNode) service.documents(1, 2).path("documents").get(0);
        changedPage.put("titleCn", "caller mutation");
        ((ArrayNode) changedPage.path("genres")).add("caller mutation");
        check(documents(service).equals(initial), "Caller mutation does not alter canonical data");
        check(service.documents(100, 2).path("documents").isEmpty(), "Beyond-final page stays empty");
        check(service.documents(1, 0).path("documents").size() == 1, "Page size lower bound");
        check(service.documents(1, 1000).path("documents").size() == 10, "Page size upper bound");
        ArrayNode queries = evidence.putArray("queries");
        queries.add(query(service, plan("search"), MAPPER.createObjectNode()));
        ObjectNode genre = plan("search");genre.putArray("genresAny").add("科幻");
        queries.add(query(service, genre, MAPPER.createObjectNode()));
        queries.add(query(service, plan("search").put("ratingSource", "douban").put("maxRating", 8), MAPPER.createObjectNode()));
        queries.add(query(service, plan("search").put("yearFrom", 2020).put("maxRuntime", 110), MAPPER.createObjectNode()));
        for (String sort : List.of("rating_desc", "year_asc", "year_desc", "popularity_desc")) {
            queries.add(query(service, plan("search").put("sort", sort), MAPPER.createObjectNode()));
        }
        ObjectNode previous = MAPPER.createObjectNode();previous.putArray("candidateIds").add("fixture-07").add("fixture-01").add("gone");
        queries.add(query(service, plan("search").put("scope", "previousResults"), previous));
        queries.add(query(service, plan("details").put("movieId", "fixture-01"), MAPPER.createObjectNode()));
        queries.add(query(service, plan("search").put("semanticText", "太空"), MAPPER.createObjectNode()));
        ObjectNode denseBody = MAPPER.createObjectNode();denseBody.set("plan", plan("search"));
        denseBody.putArray("denseCandidates").addObject().put("id", "fixture-01").put("score", .8).put("fingerprint", initial.get(1).path("fingerprint").asText());
        ObjectNode dense = service.query(denseBody, MAPPER.createObjectNode());dense.remove("queriedAt");queries.add(dense);
        ObjectNode actor = plan("search");actor.putArray("actors").add("演员甲");
        queries.add(query(service, actor, MAPPER.createObjectNode()));
        ObjectNode title = plan("search");title.putArray("titles").add("太空样本1");
        queries.add(query(service, title, MAPPER.createObjectNode()));
        queries.add(query(service, plan("similar").put("seedTitle", "太空样本1"), MAPPER.createObjectNode()));
        Object beforeRefresh = field(service, "cached").get(service);
        expire(service, shared);
        check(documents(service).equals(initial), "Unchanged refresh preserves all document values");
        check(field(service, "cached").get(service) == beforeRefresh, "Unchanged refresh reuses the same dataset");
        jdbc.change();expire(service, shared);
        ArrayNode refreshed = documents(service);
        check(refreshed.size() == 9, "External deletion changes the next visible snapshot");
        check(refreshed.get(0).path("summary").asText().equals("更新后的太空故事。"), "Metadata update is visible after refresh");
        check(!refreshed.get(0).path("fingerprint").equals(initial.get(0).path("fingerprint")), "Changed text invalidates fingerprint");
        check(field(service, "cached").get(service) != beforeRefresh, "Changed refresh replaces dataset");
        evidence.set("refreshedDocuments", refreshed);
        ((ObjectNode) denseBody.path("denseCandidates").get(0)).put("id", "fixture-00").put("fingerprint", initial.get(0).path("fingerprint").asText());
        ObjectNode stale = service.query(denseBody, MAPPER.createObjectNode());
        check(stale.path("semanticStaleCandidates").asInt() == 1, "Old text fingerprint is rejected after refresh");
        stale.remove("queriedAt");evidence.set("staleQuery", stale);
        WeakReference<Object> previousDataset = new WeakReference<>(beforeRefresh);
        cached = null;beforeRefresh = null;
        for (int attempt = 0; attempt < 6 && previousDataset.get() != null; attempt++) { System.gc(); Thread.sleep(50); }
        check(previousDataset.get() == null, "Old dataset is not retained by its service");
        byte[] canonical = MAPPER.writeValueAsBytes(canonical(evidence));
        ObjectNode result = MAPPER.createObjectNode().put("mode", arguments[0]).put("contractPassed", true)
                .put("syntheticRows", 10).put("queryCases", queries.size()).put("oldDatasetReleased", true)
                .put("digest", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)))
                .put("scope", "Synthetic JDBC contracts only; no performance measurements or production access");
        Files.writeString(Path.of(arguments[2]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(result));
    }

    private static ObjectNode plan(String intent) { return MAPPER.createObjectNode().put("intent", intent).put("limit", 20); }

    private static ObjectNode query(CatalogResearchService service, ObjectNode plan, ObjectNode context) {
        ObjectNode body = MAPPER.createObjectNode();body.set("plan", plan);
        ObjectNode result = service.query(body, context);result.remove("queriedAt");return result;
    }

    private static ArrayNode documents(CatalogResearchService service) {
        ArrayNode documents = MAPPER.createArrayNode();
        for (int page = 1; ; page++) {
            ObjectNode result = service.documents(page, 2);
            result.path("documents").forEach(documents::add);
            if (page * 2 >= result.path("total").asInt()) return documents;
        }
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode result = MAPPER.createObjectNode();List<String> names = new ArrayList<>();node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);for (String name : names) result.set(name, canonical(node.get(name)));return result;
        }
        if (node.isArray()) { ArrayNode result = MAPPER.createArrayNode();node.forEach(value -> result.add(canonical(value)));return result; }
        return node;
    }

    private static void expire(CatalogResearchService service, CatalogSnapshotService shared) throws Exception {
        field(service, "refreshed").setLong(service, 0L);
        if (shared != null) shared.invalidate();
    }

    private static Field field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);field.setAccessible(true);return field;
    }

    private static void check(boolean passed, String contract) {
        if (!passed) throw new IllegalStateException(contract);
    }

    private static final class MutableJdbc extends JdbcTemplate {
        static final List<String> ARRAYS = java.util.Arrays.asList(null, "[]", "null", "42", "{}", "true", "[invalid",
                "[\"科幻\",null,42,true,{\"label\":\"source\"},[\"nested\"]]", "[\"剧情\"]", "[\"科幻\"]");
        private final List<Map<String, Object>> rows = new ArrayList<>();
        private int generation;

        MutableJdbc() {
            for (int index = 0; index < 10; index++) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", String.format(java.util.Locale.ROOT, "fixture-%02d", index));
                row.put("title_cn", "太空样本" + index);row.put("title_en", "Space Fixture " + index);
                row.put("category", "mv");row.put("series_name", "太空系列");row.put("tmdb_type", "movie");
                row.put("poster_url", "mv/fixture.jpg");row.put("year", 2020 + index);row.put("season", index % 2);
                row.put("summary", index == 9 ? "宇航员探索太空。".repeat(400) : "宇航员探索太空，寻找回家的航线。");
                row.put("aliases", "样本/fixture");row.put("genres", ARRAYS.get(index));row.put("directors", "[\"导演甲\"]");
                row.put("actors", "[\"演员甲\"]");row.put("regions", "[\"中国\"]");row.put("languages", "[\"中文\"]");
                if (index < 8) for (String name : List.of("genres", "directors", "actors", "regions", "languages")) row.put(name, ARRAYS.get(index));
                if (index == 1) row.put("tmdb_type", "tv");
                row.put("runtime", "100分钟");row.put("douban_score", index == 3 ? -1D : 8D);
                row.put("imdb_score", 7D);row.put("tmdb_vote_average", 6D);row.put("heat", (double) index);row.put("resources", index % 3);
                if (index == 8) for (String name : List.of("title_cn", "summary", "douban_score", "year", "season", "runtime", "tmdb_type")) row.put(name, null);
                rows.add(row);
            }
        }

        void change() { rows.remove(rows.size() - 1);rows.get(0).put("summary", "更新后的太空故事。");generation++; }

        @Override
        public Map<String, Object> queryForMap(String sql) { return Map.of("c", rows.size(), "u", generation, "cnt", rows.size(), "latest", generation); }

        @Override
        public <Value> List<Value> query(String sql, RowMapper<Value> mapper) {
            List<Value> values = new ArrayList<>();
            for (int index = 0; index < rows.size(); index++) {
                Map<String, Object> row = rows.get(index);
                ResultSet result = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (proxy, method, arguments) -> {
                    Object value = row.get(arguments[0].toString());
                    return switch (method.getName()) {
                        case "getString" -> value == null ? null : value.toString();
                        case "getObject" -> value;
                        case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                        case "getDouble" -> value == null ? 0D : ((Number) value).doubleValue();
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
                try { values.add(mapper.mapRow(result, index)); } catch (Exception error) { throw new IllegalStateException(error); }
            }
            return values;
        }
    }
}
