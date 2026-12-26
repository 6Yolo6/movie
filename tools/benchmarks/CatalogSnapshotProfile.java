package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

public final class CatalogSnapshotProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> QUERIES = List.of("太空", "星际穿越", "高分科幻电影", "时间循环", "一家人", "悬疑", "动画", "纪录片");
    private static List<Object> retained;

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 3 || !List.of("legacy", "shared", "search-legacy", "search-shared",
                "ai-legacy", "ai-shared", "research-legacy", "research-shared").contains(arguments[0])) {
            throw new IllegalArgumentException("Use a reviewed catalog ownership mode with input.json output.json");
        }
        List<Map<String, Object>> rows = MAPPER.readValue(Path.of(arguments[1]).toFile(), new TypeReference<>() { });
        if (rows.isEmpty()) throw new IllegalArgumentException("Public catalog input is empty");
        if (arguments[0].contains("-")) {
            consumerOwnership(arguments, rows);
            return;
        }
        CatalogResearchService.key("预热");
        CatalogTextIndex.tokens("宇航员太空冒险");
        warm(new FrozenJdbc(rows.subList(0, 1)), false, new AtomicLong(1));
        retained = null;
        long baseline = heap();
        List<Object> roots = services(new FrozenJdbc(rows), arguments[0].equals("shared"), new AtomicLong(1));
        FrozenJdbc jdbc = (FrozenJdbc) roots.get(0);
        AtomicLong clock = (AtomicLong) roots.get(1);
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) pool.resetPeakUsage();
        long allocation = allocated();
        long started = System.nanoTime();
        initialize(roots);
        double initializeMillis = millis(started);
        long initializeAllocation = allocated() - allocation;
        retained = roots;
        long warmedHeap = heap();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", arguments[0]);
        result.put("rows", rows.size());
        result.put("java", System.getProperty("java.version"));
        result.put("processors", Runtime.getRuntime().availableProcessors());
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("baselineHeapBytes", baseline);
        result.put("warmedHeapBytes", warmedHeap);
        result.put("retainedCatalogBytes", warmedHeap - baseline);
        result.put("initializeMillis", initializeMillis);
        result.put("initializeAllocatedBytes", initializeAllocation);
        result.put("catalogQueries", jdbc.queries);
        result.put("digest", digest(roots));
        List<Map<String, Object>> refreshes = new ArrayList<>();
        for (int iteration = 0; iteration < 3; iteration++) {
            expire(roots, clock);
            allocation = allocated();
            started = System.nanoTime();
            initialize(roots);
            refreshes.add(Map.of("millis", millis(started), "allocatedBytes", allocated() - allocation));
        }
        result.put("unchangedRefresh", refreshes);
        List<Map<String, Object>> timings = new ArrayList<>();
        for (int iteration = 0; iteration < 5; iteration++) {
            started = System.nanoTime();
            workload(roots);
            timings.add(Map.of("millis", millis(started)));
        }
        result.put("warmWorkload", timings);
        CatalogSnapshotService shared = (CatalogSnapshotService) roots.get(5);
        if (shared != null) {
            List<WeakReference<CatalogSnapshotService.Snapshot>> previous = new ArrayList<>();
            for (int iteration = 0; iteration < 4; iteration++) {
                previous.add(new WeakReference<>(shared.current()));
                jdbc.changeSummary(iteration);
                shared.invalidate();
                shared.current();
            }
            heap();
            result.put("retainedPreviousGenerations", previous.stream().filter(reference -> reference.get() != null).count());
            result.put("idleAiOwnsSnapshot", field(roots.get(2), "cached") != null);
            result.put("idleResearchOwnsSnapshot", field(roots.get(3), "cached") != null);
        }
        Files.writeString(Path.of(arguments[2]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(result));
    }

    private static void consumerOwnership(String[] arguments, List<Map<String, Object>> rows) throws Exception {
        String usage = arguments[0].split("-", 2)[0];
        boolean enabled = arguments[0].endsWith("-shared");
        List<Object> warm = services(new FrozenJdbc(rows.subList(0, 1)), enabled, new AtomicLong(1));
        consumerWorkload(warm, usage);
        warm = null;
        long baseline = heap();
        List<Object> roots = services(new FrozenJdbc(rows), enabled, new AtomicLong(1));
        var process = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long allocation = allocated();
        long cpu = process.getProcessCpuTime();
        long started = System.nanoTime();
        ObjectNode results = consumerWorkload(roots, usage);
        double elapsed = millis(started);
        long usedCpu = process.getProcessCpuTime() - cpu;
        long usedAllocation = allocated() - allocation;
        retained = roots;
        long warmedHeap = heap();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", arguments[0]);
        result.put("rows", rows.size());
        result.put("java", System.getProperty("java.version"));
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("processors", Runtime.getRuntime().availableProcessors());
        result.put("baselineHeapBytes", baseline);
        result.put("warmedHeapBytes", warmedHeap);
        result.put("retainedCatalogBytes", warmedHeap - baseline);
        result.put("initializeAllocatedBytes", usedAllocation);
        result.put("initializeMillis", elapsed);
        result.put("initializeProcessCpuMillis", usedCpu / 1_000_000D);
        result.put("sourceQueries", ((FrozenJdbc) roots.get(0)).queries);
        result.put("digest", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(MAPPER.writeValueAsBytes(canonical(results)))));
        result.put("aiOwnsSnapshot", field(roots.get(2), "cached") != null);
        result.put("researchOwnsSnapshot", field(roots.get(3), "cached") != null);
        CatalogSnapshotService shared = (CatalogSnapshotService) roots.get(5);
        Object sharedSnapshot = shared == null ? null : field(shared, "cached");
        result.put("sharedLoaded", sharedSnapshot != null);
        result.put("aiViewMaterialized", sharedSnapshot != null && field(sharedSnapshot, "aiView") != null);
        result.put("researchViewMaterialized", sharedSnapshot != null && field(sharedSnapshot, "researchView") != null);
        result.put("documentsMaterialized", sharedSnapshot != null && field(sharedSnapshot, "documents") != null);
        result.put("scope", usage + "-only object ownership; frozen JDBC excludes SQL, connections and revision reads");
        Files.writeString(Path.of(arguments[2]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(result));
    }

    private static ObjectNode consumerWorkload(List<Object> roots, String usage) {
        if (usage.equals("search")) return searchWorkload((CatalogSearchIndexService) roots.get(4));
        ObjectNode result = MAPPER.createObjectNode();
        for (String query : QUERIES) {
            ObjectNode response;
            if (usage.equals("ai")) {
                response = ((CatalogAiService) roots.get(2)).naturalSearch(query, 1, 20);
            } else {
                ObjectNode request = MAPPER.createObjectNode();
                request.putObject("plan").put("intent", "search").put("semanticText", query).put("limit", 20);
                response = ((CatalogResearchService) roots.get(3)).query(request, MAPPER.createObjectNode());
            }
            clean(response);
            result.set(query, response);
        }
        return result;
    }

    private static ObjectNode searchWorkload(CatalogSearchIndexService search) {
        ObjectNode result = MAPPER.createObjectNode();
        for (String query : QUERIES) result.set("ids:" + query, MAPPER.valueToTree(search.findMatchingIds(query)));
        for (String category : List.of("", "mv", "tv", "ac")) {
            result.set("filters:" + category, MAPPER.valueToTree(search.filterOptions(category)));
        }
        return result;
    }

    private static void warm(FrozenJdbc jdbc, boolean shared, AtomicLong clock) throws Exception {
        List<Object> roots = services(jdbc, shared, clock);
        initialize(roots);
        digest(roots);
    }

    private static List<Object> services(FrozenJdbc jdbc, boolean enabled, AtomicLong clock) throws Exception {
        CatalogAiService ai = new CatalogAiService(jdbc, MAPPER);
        CatalogResearchService research = new CatalogResearchService(jdbc, MAPPER);
        CatalogSearchIndexService search = new CatalogSearchIndexService(jdbc, MAPPER);
        CatalogSnapshotService shared = enabled ? new CatalogSnapshotService(jdbc, MAPPER, clock::get) : null;
        List<Object> roots = new ArrayList<>(List.of(jdbc, clock, ai, research, search));
        roots.add(shared);
        if (shared != null) for (Object service : roots.subList(2, 5)) setField(service, "sharedCatalog", shared);
        return roots;
    }

    private static void initialize(List<Object> roots) throws Exception {
        CatalogAiService ai = (CatalogAiService) roots.get(2);
        CatalogResearchService research = (CatalogResearchService) roots.get(3);
        CatalogSearchIndexService search = (CatalogSearchIndexService) roots.get(4);
        search.findMatchingIds("太空");
        search.filterOptions("mv");
        ai.naturalSearch("太空", 1, 20);
        Method method = CatalogAiService.class.getDeclaredMethod("snapshot");
        method.setAccessible(true);
        Object snapshot = method.invoke(ai);
        Method feature = snapshot.getClass().getDeclaredMethod("features");
        feature.setAccessible(true);
        feature.invoke(snapshot);
        ObjectNode request = MAPPER.createObjectNode().put("message", "寻找太空冒险电影");
        request.putObject("plan").put("intent", "search").put("semanticText", "太空").put("limit", 20);
        research.query(request, MAPPER.createObjectNode());
        research.documents(1, 200);
    }

    private static ObjectNode workload(List<Object> roots) {
        CatalogAiService ai = (CatalogAiService) roots.get(2);
        CatalogResearchService research = (CatalogResearchService) roots.get(3);
        CatalogSearchIndexService search = (CatalogSearchIndexService) roots.get(4);
        ObjectNode result = MAPPER.createObjectNode();
        for (String query : QUERIES) {
            ObjectNode natural = ai.naturalSearch(query, 1, 20);
            clean(natural);
            result.set("ai:" + query, natural);
            result.set("search:" + query, MAPPER.valueToTree(search.findMatchingIds(query)));
            ObjectNode request = MAPPER.createObjectNode();
            request.putObject("plan").put("intent", "search").put("semanticText", query).put("limit", 20);
            ObjectNode found = research.query(request, MAPPER.createObjectNode());
            clean(found);
            result.set("research:" + query, found);
        }
        for (String category : List.of("", "mv", "tv", "ac")) result.set("filters:" + category, MAPPER.valueToTree(search.filterOptions(category)));
        return result;
    }

    private static String digest(List<Object> roots) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var stream = new DigestOutputStream(OutputStream.nullOutputStream(), hash);
             var writer = MAPPER.createGenerator(stream)) {
            writer.writeStartObject();
            writer.writeFieldName("workload");
            MAPPER.writeValue(writer, canonical(workload(roots)));
            writer.writeArrayFieldStart("aiFilms");
            Method method = CatalogAiService.class.getDeclaredMethod("snapshot");
            method.setAccessible(true);
            List<?> films = (List<?>) field(method.invoke(roots.get(2)), "films");
            for (Object film : films) MAPPER.writeValue(writer, canonical(MAPPER.valueToTree(film)));
            writer.writeEndArray();
            writer.writeArrayFieldStart("documents");
            CatalogResearchService research = (CatalogResearchService) roots.get(3);
            for (int page = 1; ; page++) {
                ObjectNode response = research.documents(page, 200);
                for (JsonNode document : response.path("documents")) MAPPER.writeValue(writer, canonical(document));
                if (page * 200 >= response.path("total").asInt()) break;
            }
            writer.writeEndArray();
            writer.writeEndObject();
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode ordered = MAPPER.createObjectNode();
            List<String> fields = new ArrayList<>();
            node.fieldNames().forEachRemaining(fields::add);
            fields.sort(String::compareTo);
            for (String field : fields) ordered.set(field, canonical(node.get(field)));
            return ordered;
        }
        if (node.isArray()) {
            ArrayNode ordered = MAPPER.createArrayNode();
            for (JsonNode element : node) ordered.add(canonical(element));
            return ordered;
        }
        return node;
    }

    private static void clean(JsonNode node) {
        if (node instanceof ObjectNode object) object.remove(List.of("queriedAt", "indexGeneration"));
        if (node.isContainerNode()) node.forEach(CatalogSnapshotProfile::clean);
    }

    private static void expire(List<Object> roots, AtomicLong clock) throws Exception {
        if (roots.get(5) != null) clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        else {
            setField(roots.get(2), "refreshed", 0L);
            setField(roots.get(3), "refreshed", 0L);
            setField(roots.get(4), "lastWatermarkCheckNanos", 0L);
        }
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void setField(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private static long heap() throws Exception {
        for (int iteration = 0; iteration < 3; iteration++) {
            System.gc();
            Thread.sleep(150);
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static long allocated() {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Thread allocation counters unavailable");
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        return bean.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static double millis(long started) { return (System.nanoTime() - started) / 1_000_000D; }

    private static final class FrozenJdbc extends JdbcTemplate {
        private final List<Map<String, Object>> rows;
        private int queries;
        private String changedSummary;

        FrozenJdbc(List<Map<String, Object>> rows) { this.rows = rows; }
        void changeSummary(int generation) { changedSummary = "离线刷新验证" + generation; }

        @Override
        public <Result> List<Result> query(String sql, RowMapper<Result> mapper) {
            queries++;
            List<Result> result = new ArrayList<>();
            try {
                int limit = sql.contains("LIMIT 50000") ? Math.min(50000, rows.size()) : rows.size();
                for (int index = 0; index < limit; index++) result.add(mapper.mapRow(resultSet(rows.get(index), index), index));
            } catch (Exception error) { throw new IllegalStateException(error); }
            return result;
        }

        @Override
        public void query(String sql, RowCallbackHandler callback) {
            queries++;
            try {
                for (int index = 0; index < rows.size(); index++) callback.processRow(resultSet(rows.get(index), index));
            } catch (Exception error) { throw new IllegalStateException(error); }
        }

        @Override
        public Map<String, Object> queryForMap(String sql) {
            return Map.of("c", rows.size(), "cnt", rows.size(), "u", "frozen", "latest", "frozen");
        }

        private ResultSet resultSet(Map<String, Object> row, int index) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                String name = method.getName();
                if (!List.of("getString", "getObject", "getDouble", "getInt").contains(name)) throw new UnsupportedOperationException(name);
                String column = args[0].toString();
                Object value = index == 0 && column.equals("summary") && changedSummary != null ? changedSummary : row.get(column);
                if (column.equals("rating")) value = Math.max(number(row.get("douban_score")), Math.max(number(row.get("imdb_score")), number(row.get("tmdb_vote_average"))));
                if (name.equals("getString")) return value == null ? null : new String(value.toString().toCharArray());
                if (name.equals("getDouble")) return number(value);
                if (name.equals("getInt")) return (int) number(value);
                return value;
            });
        }

        private static double number(Object value) { return value == null ? 0D : ((Number) value).doubleValue(); }
    }
}
