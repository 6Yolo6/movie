package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class CatalogResearchSqlProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static int checks;

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 3) throw new IllegalArgumentException("Use mode context output");
        JsonNode context = MAPPER.readTree(Path.of(arguments[1]).toFile());
        String runId = context.path("runId").asText();
        check(runId.matches("[a-f0-9]{12}"), "Fixture identity");
        String database = "research_fixture_" + runId;
        String url = "jdbc:mysql://127.0.0.1:3306/" + database;
        DriverManagerDataSource source = new DriverManagerDataSource(url, "root", "");
        Properties settings = new Properties();
        settings.setProperty("connectTimeout", "3000");settings.setProperty("socketTimeout", "15000");
        settings.setProperty("connectionTimeZone", "Asia/Shanghai");source.setConnectionProperties(settings);
        JdbcTemplate jdbc = new JdbcTemplate(source);
        check(database.equals(jdbc.queryForObject("SELECT DATABASE()", String.class)), "Fixture database only");
        check(("research-sql-" + runId).equals(jdbc.queryForObject("SELECT @@hostname", String.class)), "Fixture server only");
        check(List.of("fixture_marker").equals(jdbc.queryForList("SHOW TABLES", String.class)), "Fresh fixture only");
        check(runId.equals(jdbc.queryForObject("SELECT run_id FROM fixture_marker", String.class)), "Fixture marker");
        ObjectNode evidence = MAPPER.createObjectNode();
        String version = jdbc.queryForObject("SELECT VERSION()", String.class);
        try {
            seed(jdbc);
            CatalogResearchService service = new CatalogResearchService(jdbc, MAPPER);
            ObjectNode initial = service.documents(1, 100);initial.remove("queriedAt");
            check(initial.path("total").asInt() == 4, "Inactive and soft-deleted rows excluded");
            JsonNode first = find(initial, "fixture-a"), missing = find(initial, "fixture-b");
            check(first.path("resourceCount").asInt() == 1, "Only reviewed active normal resources counted");
            check(first.path("doubanScore").asDouble(-1) == 0, "Real zero score preserved");
            for (String field : List.of("titleEn", "summary", "year", "runtimeMinutes", "doubanScore")) {
                check(!missing.has(field), "Missing SQL field stays absent: " + field);
            }
            check(!find(initial, "fixture-scalar").has("genres"), "JSON scalar stays absent");
            check(!find(initial, "fixture-scalar").has("regions"), "JSON null stays absent");
            check(find(initial, "fixture-mixed").path("actors").equals(MAPPER.readTree("[17,\"演员甲\",null,true]")), "Mixed JSON exact");
            check(first.path("fingerprint").asText().equals(CatalogResearchService.fingerprint(first.path("embeddingText").asText())), "Exact embedding fingerprint");
            evidence.set("initial", initial);
            evidence.set("sourceRating", query(service, Map.of("intent", "search", "ratingSource", "douban", "sort", "rating_desc")));
            evidence.set("topic", query(service, Map.of("intent", "search", "semanticText", "太空")));
            ObjectNode callerPage = service.documents(1, 100);
            ((ObjectNode) callerPage.path("documents").get(0)).put("summary", "caller mutation");
            check(initial.equals(withoutTime(service.documents(1, 100))), "Response mutation does not corrupt cache");
            Object before = cached(service);
            expire(service);
            check(initial.equals(withoutTime(service.documents(1, 100))) && cached(service) == before, "Unchanged refresh reuses dataset");
            try (Connection transaction = source.getConnection()) {
                transaction.setAutoCommit(false);
                try (var statement = transaction.prepareStatement("UPDATE movie_metadata SET summary=?,updated_at='2026-12-02 01:00:00' WHERE id='fixture-a'")) {
                    statement.setString(1, "rolled-back summary");statement.executeUpdate();
                }
                transaction.rollback();
            }
            expire(service);
            check(initial.equals(withoutTime(service.documents(1, 100))), "Rolled-back update never appears");
            boolean invalidRejected = false;
            try { jdbc.update("UPDATE movie_metadata SET actors='[invalid' WHERE id='fixture-a'"); }
            catch (DataAccessException expected) { invalidRejected = true; }
            check(invalidRejected, "MySQL rejects invalid JSON");
            jdbc.update("UPDATE movie_metadata SET summary='更新后的太空故事。',updated_at='2026-12-03 01:00:00' WHERE id='fixture-a'");
            jdbc.update("UPDATE resource_link SET audit_status=1,updated_at='2026-12-03 01:00:00' WHERE id=2");
            expire(service);
            ObjectNode changed = withoutTime(service.documents(1, 100));
            JsonNode changedFirst = find(changed, "fixture-a");
            check(changedFirst.path("resourceCount").asInt() == 2, "Resource approval refreshes count");
            check(changedFirst.path("summary").asText().equals("更新后的太空故事。"), "Committed metadata visible");
            check(!changedFirst.path("fingerprint").equals(first.path("fingerprint")), "Committed text invalidates fingerprint");
            check(cached(service) != before, "Committed changes replace dataset");
            ObjectNode staleBody = MAPPER.createObjectNode();staleBody.putObject("plan").put("intent", "search");
            staleBody.putArray("denseCandidates").addObject().put("id", "fixture-a").put("score", .8).put("fingerprint", first.path("fingerprint").asText());
            ObjectNode stale = withoutTime(service.query(staleBody, MAPPER.createObjectNode()));
            check(stale.path("semanticStaleCandidates").asInt() == 1, "Old dense fingerprint rejected");
            evidence.set("stale", stale);evidence.set("changed", changed);
            jdbc.update("UPDATE resource_link SET link_status='INVALID',updated_at='2026-12-04 01:00:00' WHERE id=1");
            jdbc.update("UPDATE movie_metadata SET deleted_at='2026-12-04 01:00:00',updated_at='2026-12-04 01:00:00' WHERE id='fixture-b'");
            expire(service);
            ObjectNode removed = withoutTime(service.documents(1, 100));
            check(removed.path("total").asInt() == 3 && find(removed, "fixture-a").path("resourceCount").asInt() == 1, "Invalid resource and soft deletion become visible");
            evidence.set("removed", removed);
            jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,directors,actors,regions,languages,status,updated_at) VALUES('fixture-new','新片','mv','[]','[]','[]','[]','[]','ACTIVE','2026-12-05 01:00:00')");
            expire(service);
            ObjectNode inserted = withoutTime(service.documents(1, 100));
            check(inserted.path("total").asInt() == 4 && find(inserted, "fixture-new").path("titleCn").asText().equals("新片"), "External insert refreshes dataset");
            evidence.set("inserted", inserted);
        } finally {
            check(runId.equals(jdbc.queryForObject("SELECT run_id FROM fixture_marker", String.class)), "Cleanup marker remains owned");
            jdbc.execute("DROP TABLE IF EXISTS resource_link");jdbc.execute("DROP TABLE IF EXISTS movie_metadata");
        }
        check(List.of("fixture_marker").equals(jdbc.queryForList("SHOW TABLES", String.class)), "Only fixture tables removed");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(canonical(evidence))));
        ObjectNode result = MAPPER.createObjectNode().put("sqlContractsPassed", true).put("checks", checks)
                .put("mysqlVersion", version).put("digest", digest).put("scope", "Disposable MySQL SQL/JDBC contracts only; no production database or performance claims");
        Files.writeString(Path.of(arguments[2]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(result));
    }

    private static void seed(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE movie_metadata(id VARCHAR(64) PRIMARY KEY,title_cn VARCHAR(255),title_en VARCHAR(255),year INT,category VARCHAR(8),tmdb_type VARCHAR(20),season INT,series_name VARCHAR(255),genres JSON,directors JSON,actors JSON,summary TEXT,aliases JSON,regions JSON,languages JSON,runtime VARCHAR(100),douban_score DOUBLE,imdb_score DOUBLE,tmdb_vote_average DOUBLE,tmdb_popularity DOUBLE,popularity INT,status VARCHAR(20),deleted_at DATETIME,updated_at DATETIME) CHARACTER SET utf8mb4");
        jdbc.execute("CREATE TABLE resource_link(id BIGINT PRIMARY KEY,movie_id VARCHAR(64),status VARCHAR(20),audit_status INT,deleted_at DATETIME,link_status VARCHAR(20),updated_at DATETIME)");
        for (String id : List.of("fixture-a", "fixture-b", "fixture-scalar", "fixture-mixed", "fixture-soft", "fixture-inactive")) {
            jdbc.update("INSERT INTO movie_metadata(id,title_cn,title_en,year,category,tmdb_type,genres,directors,actors,summary,aliases,regions,languages,runtime,douban_score,imdb_score,tmdb_vote_average,tmdb_popularity,popularity,status,updated_at) VALUES(?,?,?,2024,'mv','movie','[\"科幻\"]','[\"导演甲\"]','[\"演员甲\"]','宇航员探索太空。','[\"样本\"]','[\"中国\"]','[\"中文\"]','100分钟',0,9,8,10,1,'ACTIVE','2026-12-01 00:00:00')", id, "太空" + id, "Space " + id);
        }
        jdbc.update("UPDATE movie_metadata SET title_en=NULL,summary=NULL,year=NULL,runtime=NULL,douban_score=NULL WHERE id='fixture-b'");
        jdbc.update("UPDATE movie_metadata SET genres='42',regions='null' WHERE id='fixture-scalar'");
        jdbc.update("UPDATE movie_metadata SET actors='[17,\"演员甲\",null,true]' WHERE id='fixture-mixed'");
        jdbc.update("UPDATE movie_metadata SET deleted_at='2026-12-01 00:00:00' WHERE id='fixture-soft'");
        jdbc.update("UPDATE movie_metadata SET status='INACTIVE' WHERE id='fixture-inactive'");
        for (int identifier = 1; identifier <= 5; identifier++) {
            jdbc.update("INSERT INTO resource_link VALUES(?,'fixture-a',?,?,?,?,'2026-12-01 00:00:00')", identifier,
                    identifier == 4 ? "INACTIVE" : "ACTIVE", identifier == 2 ? 0 : 1,
                    identifier == 5 ? "2026-12-01 00:00:00" : null, identifier == 3 ? "INVALID" : "NORMAL");
        }
    }

    private static ObjectNode withoutTime(ObjectNode result) { result.remove("queriedAt");return result; }

    private static JsonNode find(ObjectNode page, String id) {
        for (JsonNode document : page.path("documents")) if (document.path("id").asText().equals(id)) return document;
        throw new IllegalStateException("Expected fixture row absent");
    }

    private static ObjectNode query(CatalogResearchService service, Map<String, Object> plan) {
        ObjectNode body = MAPPER.createObjectNode();body.set("plan", MAPPER.valueToTree(plan));
        return withoutTime(service.query(body, MAPPER.createObjectNode()));
    }

    private static Object cached(CatalogResearchService service) throws Exception {
        Field field = CatalogResearchService.class.getDeclaredField("cached");field.setAccessible(true);return field.get(service);
    }

    private static void expire(CatalogResearchService service) throws Exception {
        Field field = CatalogResearchService.class.getDeclaredField("refreshed");field.setAccessible(true);field.setLong(service, 0L);
    }

    private static void check(boolean passed, String contract) {
        checks++;if (!passed) throw new IllegalStateException(contract);
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            List<String> names = new ArrayList<>();node.fieldNames().forEachRemaining(names::add);names.sort(String::compareTo);
            ObjectNode result = MAPPER.createObjectNode();for (String name : names) result.set(name, canonical(node.get(name)));return result;
        }
        if (node.isArray()) { ArrayNode result = MAPPER.createArrayNode();node.forEach(value -> result.add(canonical(value)));return result; }
        return node;
    }
}
