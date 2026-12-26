package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

public final class CatalogResearchWorkProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile Object retained;
    private record Case(String name, ObjectNode body, ObjectNode context) { }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length < 5 || arguments.length > 6) throw new IllegalArgumentException("Use catalog.json output-directory samples warmup-rounds profile [case-names]");
        Path output = Path.of(arguments[1]);
        int samples = Integer.parseInt(arguments[2]), warmups = Integer.parseInt(arguments[3]);
        boolean profile = Boolean.parseBoolean(arguments[4]);
        if (samples < 10 || samples > 1000 || warmups < 1 || warmups > 30) throw new IllegalArgumentException("Unbounded workload");
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!threads.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters unavailable");
        threads.setThreadAllocatedMemoryEnabled(true);
        List<Map<String, Object>> rows = MAPPER.readValue(Path.of(arguments[0]).toFile(), new TypeReference<>() { });
        var service = new CatalogResearchService(new FrozenJdbc(rows), MAPPER);
        if (service.documents(1, 200).path("total").asInt() != rows.size()) throw new IllegalStateException("Catalog projection lost rows");
        List<Case> cases = cases(rows, service);
        if (arguments.length == 6) {
            List<String> selected = List.of(arguments[5].split(","));
            var available = cases.stream().map(Case::name).collect(java.util.stream.Collectors.toSet());
            if (selected.isEmpty() || selected.stream().distinct().count() != selected.size()
                    || selected.stream().anyMatch(name -> !available.contains(name)))
                throw new IllegalArgumentException("Unknown or repeated workload case");
            cases = cases.stream().filter(test -> selected.contains(test.name())).toList();
        }
        for (int warmup = 0; warmup < warmups; warmup++) for (Case test : cases) retained = service.query(test.body(), test.context());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows.size());
        result.put("java", System.getProperty("java.version"));
        result.put("samples", samples);
        result.put("warmupRounds", warmups);
        result.put("requests", cases.stream().map(test -> Map.of("case", test.name(), "body", test.body(), "context", test.context())).toList());
        List<Map<String, Object>> timings = new ArrayList<>();
        try (Recording recording = new Recording()) {
            if (profile) {
                recording.setMaxSize(32 * 1024 * 1024);
                recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(20)).withStackTrace();
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "500/s").withStackTrace();
                recording.start();
            }
            result.put("before", metrics(threads));
            for (Case test : cases) {
                Map<String, Object> before = metrics(threads);
                double[] times = new double[samples];
                ObjectNode last = null;
                ObjectNode expected = null;
                for (int index = 0; index < samples; index++) {
                    long started = System.nanoTime();
                    last = service.query(test.body(), test.context());
                    times[index] = (System.nanoTime() - started) / 1_000_000D;
                    last.remove("queriedAt");
                    if (expected == null) expected = last;
                    else if (!expected.equals(last)) throw new IllegalStateException("Response changed within case: " + test.name());
                    retained = last;
                }
                Map<String, Object> after = metrics(threads);
                java.util.Arrays.sort(times);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("case", test.name());
                row.put("samples", samples);
                row.put("latenciesMs", times);
                row.put("medianMs", (times[(samples - 1) / 2] + times[samples / 2]) / 2);
                row.put("p95Ms", times[(int) Math.ceil(samples * .95) - 1]);
                row.put("p99Ms", times[(int) Math.ceil(samples * .99) - 1]);
                row.put("before", before);
                row.put("after", after);
                row.put("threadAllocatedBytesPerRequest", delta(before, after, "threadAllocatedBytes") / (double) samples);
                row.put("threadCpuMsPerRequest", delta(before, after, "threadCpuNanos") / 1_000_000D / samples);
                row.put("processCpuMsPerRequest", delta(before, after, "processCpuNanos") / 1_000_000D / samples);
                row.put("gcMillis", delta(before, after, "gcMillis"));
                row.put("compilationMillis", delta(before, after, "compilationMillis"));
                ObjectNode cleaned = last.deepCopy();
                cleaned.remove("queriedAt");
                row.put("responseDigest", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(canonical(cleaned)))));
                row.put("total", last.path("total").asInt());
                row.put("returned", last.path("movies").size());
                row.put("successful", samples);
                row.put("failures", 0);
                row.put("responsesChecked", samples);
                timings.add(row);
                System.out.println(MAPPER.writeValueAsString(Map.of("case", test.name(), "samples", samples, "medianMs", row.get("medianMs"), "allocatedBytesPerRequest", row.get("threadAllocatedBytesPerRequest"))));
            }
            result.put("after", metrics(threads));
            if (profile) {
                recording.stop();
                recording.dump(output.resolve("profile.jfr"));
            }
        }
        result.put("cases", timings);
        result.put("complete", true);
        Files.writeString(output.resolve("result.json"), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
    }

    private static List<Case> cases(List<Map<String, Object>> rows, CatalogResearchService service) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (String topic : List.of("太空", "时间循环", "纪录片")) cases.add(test("topic:" + topic, MAPPER.createObjectNode().put("intent", "search").put("semanticText", topic).put("limit", 20)));
        cases.add(test("unconstrained", MAPPER.createObjectNode().put("intent", "search").put("sort", "rating_desc")));
        cases.add(test("documentary-genre", (ObjectNode) MAPPER.readTree("{\"intent\":\"search\",\"genresAny\":[\"紀錄片\"],\"sort\":\"year_asc\"}")));
        cases.add(test("combined-filters", (ObjectNode) MAPPER.readTree("{\"intent\":\"search\",\"category\":\"mv\",\"genresAny\":[\"科幻\",\"悬疑\"],\"yearFrom\":2000,\"minRating\":6,\"ratingSource\":\"douban\",\"maxRuntime\":150,\"regionsAny\":[\"美国\"],\"languagesAny\":[\"英语\"],\"excludedLanguages\":[\"粤语\"]}")));
        int seedIndex = -1;
        for (int index = 0; index < rows.size(); index++) if ("星际穿越".equals(rows.get(index).get("title_cn"))) { seedIndex = index; break; }
        if (seedIndex < 0) throw new IllegalStateException("Representative seed absent");
        JsonNode seed = service.documents(seedIndex / 200 + 1, 200).path("documents").get(seedIndex % 200);
        ObjectNode people = MAPPER.createObjectNode().put("intent", "search");
        for (String field : List.of("actors", "directors")) {
            String name = seed.path(field).path(0).asText();
            if (name.isBlank()) throw new IllegalStateException("Representative person absent");
            people.putArray(field).add(name);
        }
        cases.add(test("people", people));
        ObjectNode title = MAPPER.createObjectNode().put("intent", "search");
        title.putArray("titles").add("星际穿越");
        cases.add(test("title", title));
        ObjectNode previous = MAPPER.createObjectNode();
        var ids = previous.putArray("candidateIds");
        for (Map<String, Object> row : rows.subList(0, Math.min(32, rows.size()))) ids.add(row.get("id").toString());
        cases.add(new Case("previous-results", MAPPER.createObjectNode().set("plan", MAPPER.createObjectNode().put("intent", "search").put("scope", "previousResults").put("sort", "year_desc")), previous));
        cases.add(test("similar", MAPPER.createObjectNode().put("intent", "similar").put("seedTitle", "星际穿越")));
        Case dense = test("dense", MAPPER.createObjectNode().put("intent", "search").put("semanticText", "无法匹配的主题样本"));
        var hits = dense.body().putArray("denseCandidates");
        hits.addObject().put("id", seed.path("id").asText()).put("score", .8).put("fingerprint", seed.path("fingerprint").asText());
        hits.addObject().put("id", rows.get(0).get("id").toString()).put("score", .9).put("fingerprint", "0".repeat(64));
        cases.add(dense);
        ObjectNode details = MAPPER.createObjectNode().put("intent", "details");
        details.putArray("titles").add("星际穿越");
        cases.add(test("details-title", details));
        return List.copyOf(cases);
    }

    private static Case test(String name, ObjectNode plan) {
        return new Case(name, MAPPER.createObjectNode().set("plan", plan), MAPPER.createObjectNode());
    }

    private static long delta(Map<String, Object> before, Map<String, Object> after, String key) {
        long change = ((Number) after.get(key)).longValue() - ((Number) before.get(key)).longValue();
        if (change < 0) throw new IllegalStateException("Counter moved backwards: " + key);
        return change;
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode out = MAPPER.createObjectNode();
            List<String> fields = new ArrayList<>();
            node.fieldNames().forEachRemaining(fields::add);
            fields.sort(String::compareTo);
            for (String field : fields) out.set(field, canonical(node.get(field)));
            return out;
        }
        if (node.isArray()) {
            var out = MAPPER.createArrayNode();
            for (JsonNode item : node) out.add(canonical(item));
            return out;
        }
        return node;
    }

    private static Map<String, Object> metrics(com.sun.management.ThreadMXBean threads) throws Exception {
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("heapUsedBytes", heap.getUsed());
        metrics.put("heapCommittedBytes", heap.getCommitted());
        metrics.put("threadAllocatedBytes", threads.getThreadAllocatedBytes(Thread.currentThread().getId()));
        metrics.put("threadCpuNanos", threads.getCurrentThreadCpuTime());
        metrics.put("processCpuNanos", ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime());
        metrics.put("gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum());
        metrics.put("gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum());
        metrics.put("compilationMillis", ManagementFactory.getCompilationMXBean().getTotalCompilationTime());
        metrics.put("cgroupMemoryBytes", Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/memory.current")).trim()));
        metrics.put("cgroupPeakBytes", Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/memory.peak")).trim()));
        String status = Files.readString(Path.of("/proc/self/status"));
        var rss = java.util.regex.Pattern.compile("(?m)^VmRSS:\\s+(\\d+)").matcher(status);
        if (!rss.find()) throw new IllegalStateException("Process RSS unavailable");
        metrics.put("rssBytes", Long.parseLong(rss.group(1)) * 1024);
        return metrics;
    }

    private static final class FrozenJdbc extends JdbcTemplate {
        private final List<Map<String, Object>> rows;
        FrozenJdbc(List<Map<String, Object>> rows) { this.rows = rows; }
        @Override public Map<String, Object> queryForMap(String sql) { return Map.of("c", rows.size(), "u", "frozen"); }
        @Override public <Result> List<Result> query(String sql, RowMapper<Result> mapper) {
            List<Result> results = new ArrayList<>();
            try {
                for (int index = 0; index < rows.size(); index++) {
                    Map<String, Object> values = rows.get(index);
                    ResultSet row = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (proxy, method, arguments) -> {
                        Object value = values.get(arguments[0].toString());
                        return switch (method.getName()) {
                            case "getString" -> value == null ? null : new String(value.toString().toCharArray());
                            case "getObject" -> value;
                            case "getDouble" -> value == null ? 0D : ((Number) value).doubleValue();
                            case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                            default -> throw new UnsupportedOperationException(method.getName());
                        };
                    });
                    results.add(mapper.mapRow(row, index));
                }
            } catch (Exception failure) { throw new IllegalStateException(failure); }
            return results;
        }
    }
}
