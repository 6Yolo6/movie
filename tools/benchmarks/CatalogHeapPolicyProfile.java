package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.sql.ResultSet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowCallbackHandler;

public final class CatalogHeapPolicyProfile {
    private static Object retained;
    private static Object transientPressure;

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 4) throw new IllegalArgumentException("Use frozen-catalog.json output.json warmup-rounds idle-step-millis");
        int warmupRounds = Integer.parseInt(arguments[2]);
        long idleStepMillis = Long.parseLong(arguments[3]);
        if (warmupRounds < 1 || warmupRounds > 30) throw new IllegalArgumentException("Warmup budget must be 1–30 rounds");
        if (idleStepMillis < 2000 || idleStepMillis > 61000) throw new IllegalArgumentException("Idle step budget must be 2–61 seconds");
        ObjectMapper mapper = new ObjectMapper();
        List<Map<String, Object>> rows = mapper.readValue(Path.of(arguments[0]).toFile(), new TypeReference<>() { });
        Path output = Path.of(arguments[1]);
        var jdbc = new FrozenJdbc(rows);
        var search = new CatalogSearchIndexService(jdbc, mapper);
        search.findMatchingIds("太空");
        var expected = mapper.writeValueAsString(search.filterOptions("mv"));
        retained = search;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows.size());
        result.put("java", System.getProperty("java.version"));
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("afterSearch", metrics());
        List<byte[]> pressure = new ArrayList<>();
        for (int blockIndex = 0; blockIndex < 768; blockIndex++) {
            byte[] block = new byte[256 * 1024];
            for (int page = 0; page < block.length; page += 4096) block[page] = (byte) blockIndex;
            pressure.add(block);
        }
        transientPressure = pressure;
        result.put("afterTransientPressure", metrics());
        pressure = null;
        transientPressure = null;
        List<Map<String, Object>> idle = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            Thread.sleep(idleStepMillis);
            Map<String, Object> snapshot = metrics();
            idle.add(snapshot);
            if (index == 0) result.put("firstIdleAfterPressure", snapshot);
            System.out.println(mapper.writeValueAsString(Map.of("idleRound", index + 1, "metrics", snapshot)));
        }
        result.put("idleAfterPressure", idle);
        result.put("searchDigestMatches", expected.equals(mapper.writeValueAsString(search.filterOptions("mv"))));
        var ai = new CatalogAiService(jdbc, mapper);
        var research = new CatalogResearchService(jdbc, mapper);
        List<Object> roots = new ArrayList<>(List.of(ai, research, search));
        search = null;
        retained = roots;
        var snapshotMethod = CatalogAiService.class.getDeclaredMethod("snapshot");
        snapshotMethod.setAccessible(true);
        Object snapshot = snapshotMethod.invoke(ai);
        var featuresMethod = snapshot.getClass().getDeclaredMethod("features");
        featuresMethod.setAccessible(true);
        featuresMethod.invoke(snapshot);
        research.documents(1, 200);
        result.put("documentsTotal", research.documents(1, 200).path("total").asInt());
        for (int warmupIndex = 0; warmupIndex < warmupRounds; warmupIndex++) workload(roots, mapper);
        result.put("beforeActiveWorkload", metrics());
        List<Map<String, Object>> timings = new ArrayList<>();
        for (int index = 0; index < 7; index++) {
            long started = System.nanoTime();
            workload(roots, mapper);
            timings.add(Map.of("millis", (System.nanoTime() - started) / 1_000_000D));
        }
        result.put("activeWorkload", timings);
        result.put("afterActiveWorkload", metrics());
        result.put("digest", digest(roots, mapper));
        result.put("afterAllCatalogFeatures", metrics());
        if (!Boolean.TRUE.equals(result.get("searchDigestMatches"))) throw new IllegalStateException("Search result changed across idle collection");
        if (research.documents(1, 200).path("total").asInt() != rows.size()) throw new IllegalStateException("Frozen catalog rows were not all projected");
        Files.writeString(output, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(mapper.writeValueAsString(Map.of("complete", true, "digest", result.get("digest"))));
    }

    private static ObjectNode workload(List<Object> roots, ObjectMapper mapper) {
        ObjectNode result = mapper.createObjectNode();
        var ai = (CatalogAiService) roots.get(0);
        var research = (CatalogResearchService) roots.get(1);
        var search = (CatalogSearchIndexService) roots.get(2);
        for (String query : List.of("太空", "星际穿越", "高分科幻电影", "时间循环", "一家人", "悬疑", "动画", "纪录片")) {
            result.set("ai:" + query, ai.naturalSearch(query, 1, 20));
            result.set("search:" + query, mapper.valueToTree(search.findMatchingIds(query)));
            ObjectNode request = mapper.createObjectNode();
            request.putObject("plan").put("intent", "search").put("semanticText", query).put("limit", 20);
            result.set("research:" + query, research.query(request, mapper.createObjectNode()));
        }
        for (String category : List.of("", "mv", "tv", "ac")) result.set("filters:" + category, mapper.valueToTree(search.filterOptions(category)));
        clean(result);
        return result;
    }

    private static String digest(List<Object> roots, ObjectMapper mapper) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(mapper.writeValueAsBytes(canonical(workload(roots, mapper), mapper)));
        var research = (CatalogResearchService) roots.get(1);
        for (int page = 1; ; page++) {
            ObjectNode response = research.documents(page, 200);
            for (JsonNode document : response.path("documents")) digest.update(mapper.writeValueAsBytes(canonical(document, mapper)));
            if (page * 200 >= response.path("total").asInt()) break;
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static JsonNode canonical(JsonNode node, ObjectMapper mapper) {
        if (node.isObject()) {
            ObjectNode ordered = mapper.createObjectNode();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            for (String name : names) ordered.set(name, canonical(node.get(name), mapper));
            return ordered;
        }
        if (node.isArray()) {
            var array = mapper.createArrayNode();
            for (JsonNode value : node) array.add(canonical(value, mapper));
            return array;
        }
        return node;
    }

    private static void clean(JsonNode node) {
        if (node instanceof ObjectNode object) object.remove(List.of("queriedAt", "indexGeneration"));
        if (node.isContainerNode()) node.forEach(CatalogHeapPolicyProfile::clean);
    }

    private static final class FrozenJdbc extends JdbcTemplate {
        private final List<Map<String, Object>> rows;

        FrozenJdbc(List<Map<String, Object>> rows) { this.rows = rows; }

        @Override
        public <Result> List<Result> query(String sql, RowMapper<Result> mapper) {
            List<Result> result = new ArrayList<>();
            try {
                int count = sql.contains("LIMIT 50000") ? Math.min(rows.size(), 50000) : rows.size();
                for (int index = 0; index < count; index++) result.add(mapper.mapRow(row(rows.get(index)), index));
            } catch (Exception failure) { throw new IllegalStateException(failure); }
            return result;
        }

        @Override
        public void query(String sql, RowCallbackHandler handler) {
            try {
                for (Map<String, Object> values : rows) handler.processRow(row(values));
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }

        @Override
        public Map<String, Object> queryForMap(String sql) {
            return Map.of("c", rows.size(), "cnt", rows.size(), "u", "frozen", "latest", "frozen");
        }

        private ResultSet row(Map<String, Object> values) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (proxy, method, arguments) -> {
                String name = method.getName();
                if (!List.of("getString", "getObject", "getInt", "getDouble").contains(name)) throw new UnsupportedOperationException(name);
                String column = arguments[0].toString();
                Object value = values.get(column);
                if (column.equals("rating")) value = Math.max(number(values.get("douban_score")), Math.max(number(values.get("imdb_score")), number(values.get("tmdb_vote_average"))));
                if (name.equals("getString")) return value == null ? null : new String(value.toString().toCharArray());
                if (name.equals("getDouble")) return number(value);
                if (name.equals("getInt")) return (int) number(value);
                return value;
            });
        }

        private static double number(Object value) { return value == null ? 0D : ((Number) value).doubleValue(); }
    }

    private static Map<String, Object> metrics() throws Exception {
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("heapUsedBytes", heap.getUsed());
        values.put("heapCommittedBytes", heap.getCommitted());
        values.put("processCpuNanos", ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime());
        values.put("gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum());
        values.put("gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum());
        values.put("gcCollectors", ManagementFactory.getGarbageCollectorMXBeans().stream().map(bean -> Map.of("name", bean.getName(), "count", Math.max(0, bean.getCollectionCount()), "millis", Math.max(0, bean.getCollectionTime()))).toList());
        values.put("compilationMillis", ManagementFactory.getCompilationMXBean().getTotalCompilationTime());
        String memory = Files.readString(Path.of("/sys/fs/cgroup/memory.current")).trim();
        values.put("cgroupMemoryBytes", Long.parseLong(memory));
        values.put("cgroupPeakBytes", Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/memory.peak")).trim()));
        return values;
    }
}
