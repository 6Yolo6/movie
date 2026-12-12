package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.Security;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import static com.gying.movie.service.impl.CatalogFingerprintWorkProfile.*;

public final class CatalogFingerprintMemoProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class MissingWatermarkJdbc extends JdbcTemplate {
        private final JdbcTemplate delegate;
        MissingWatermarkJdbc(JdbcTemplate delegate) { this.delegate = delegate; }
        @Override public Map<String, Object> queryForMap(String sql) { throw new IllegalStateException("Fixture unavailable watermark"); }
        @Override public <Result> List<Result> query(String sql, RowMapper<Result> mapper) { return delegate.query(sql, mapper); }
    }

    private static Object cached(CatalogResearchService service) throws Exception {
        Field field = CatalogResearchService.class.getDeclaredField("cached");
        field.setAccessible(true);
        return field.get(service);
    }

    private static void expire(CatalogResearchService service) throws Exception {
        Field field = CatalogResearchService.class.getDeclaredField("refreshed");
        field.setAccessible(true);
        field.setLong(service, 0);
    }

    private static int cacheSize(CatalogResearchService service) throws Exception {
        Object dataset = cached(service);
        try {
            Field field = dataset.getClass().getDeclaredField("fingerprints");
            field.setAccessible(true);
            return ((Map<?, ?>) field.get(dataset)).size();
        } catch (NoSuchFieldException absent) {
            return -1;
        }
    }

    private static long heap() throws Exception {
        for (int iteration = 0; iteration < 3; iteration++) { System.gc(); Thread.sleep(100); }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static void warm(Constructor<?> constructor, List<Map<String, Object>> rows) throws Exception {
        JdbcTemplate delegate = (JdbcTemplate) constructor.newInstance(rows.subList(0, 1));
        new CatalogResearchService(new MissingWatermarkJdbc(delegate), MAPPER).documents(1, 200);
    }

    private static String export(CatalogResearchService service) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256", "SUN");
        int total = 18324, size = 200;
        for (int page = 1; page <= (total + size - 1) / size; page++) update(digest, service.documents(page, size));
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Map<String, Object> concurrent(Constructor<?> constructor, List<Map<String, Object>> rows, int generation, String expectedDigest) throws Exception {
        JdbcTemplate delegate = (JdbcTemplate) constructor.newInstance(rows);
        Method change = delegate.getClass().getDeclaredMethod("changeSummary", int.class);
        change.setAccessible(true);
        change.invoke(delegate, generation);
        CatalogResearchService service = new CatalogResearchService(new MissingWatermarkJdbc(delegate), MAPPER);
        Method dataset = CatalogResearchService.class.getDeclaredMethod("dataset");
        dataset.setAccessible(true);
        dataset.invoke(service);
        HASHES.set(0);
        var executor = Executors.newFixedThreadPool(8);
        boolean equal = true;
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int iteration = 0; iteration < 8; iteration++) tasks.add(executor.submit(() -> {
                MessageDigest digest = MessageDigest.getInstance("SHA-256", "SUN");
                update(digest, service.documents(1, 200));
                return HexFormat.of().formatHex(digest.digest());
            }));
            for (var task : tasks) equal &= task.get(30, TimeUnit.SECONDS).equals(expectedDigest);
        } finally {
            executor.shutdownNow();
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture tasks did not terminate");
        }
        return Map.of("calls", 8, "sha256Calls", HASHES.get(), "responsesEqual", equal, "cacheSize", cacheSize(service));
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 8 || !arguments[6].equals("32") || !arguments[7].equals("200"))
            throw new IllegalArgumentException("Use the reviewed memo contract protocol");
        ObjectNode provenance = loaded(CatalogResearchService.class, arguments[0], arguments[1]);
        Class<?> helper = Class.forName("com.gying.movie.service.impl.CatalogSnapshotProfile$FrozenJdbc");
        ObjectNode helperSource = loaded(helper, arguments[2], "file:/frozen-probe/");
        Path input = Path.of(arguments[3]);
        if (!hash(Files.readAllBytes(input)).equals(arguments[4])) throw new IllegalStateException("Frozen input differs");
        List<Map<String, Object>> rows = MAPPER.readValue(input.toFile(), new TypeReference<>() { });
        if (rows.size() != 18324) throw new IllegalArgumentException("Use the complete public input");
        Constructor<?> constructor = helper.getDeclaredConstructor(List.class);
        constructor.setAccessible(true);
        JdbcTemplate delegate = (JdbcTemplate) constructor.newInstance(rows);
        CatalogResearchService service = new CatalogResearchService(new MissingWatermarkJdbc(delegate), MAPPER);
        if (Security.getProvider(PROVIDER) != null || Security.insertProviderAt(new CountingProvider(), 1) != 1)
            throw new IllegalStateException("Counter provider unavailable");
        ObjectNode report = MAPPER.createObjectNode().put("mode", "fingerprint-memo-contract").put("rows", rows.size())
                .put("repeats", 32).put("pageSize", 200).put("countOnly", true).put("productionReady", false)
                .put("processors", Runtime.getRuntime().availableProcessors()).put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.set("loadedClass", provenance);
        report.set("frozenJdbcClass", helperSource);
        report.set("gcNames", MAPPER.valueToTree(ManagementFactory.getGarbageCollectorMXBeans().stream().map(bean -> bean.getName()).toList()));
        try {
            warm(constructor, rows);
            long baselineHeap = heap();
            HASHES.set(0);
            ObjectNode page = service.documents(1, 200);
            report.put("coldFirstPageHashes", HASHES.get());
            String id = page.path("documents").get(0).path("id").asText();
            String fingerprint = page.path("documents").get(0).path("fingerprint").asText();
            MessageDigest digest = MessageDigest.getInstance("SHA-256", "SUN");
            update(digest, page);
            report.put("firstPageDigest", HexFormat.of().formatHex(digest.digest()));
            page = null;
            HASHES.set(0);
            for (int iteration = 0; iteration < 32; iteration++) service.documents(1, 200);
            report.put("warmDocumentHashes", HASHES.get());
            HASHES.set(0);
            report.put("fullDocumentDigest", export(service));
            report.put("fullExportHashes", HASHES.get()).put("cacheSizeAfterFullExport", cacheSize(service));
            long indexedHeap = heap();
            report.put("baselineHeapBytes", baselineHeap).put("indexedHeapBytes", indexedHeap)
                    .put("retainedCatalogBytes", indexedHeap - baselineHeap);
            Object previous = cached(service);
            HASHES.set(0);
            expire(service);
            service.documents(1, 200);
            report.put("unchangedSnapshotReused", previous == cached(service)).put("unchangedRefreshHashes", HASHES.get())
                    .put("cacheSizeAfterUnchangedRefresh", cacheSize(service));
            WeakReference<Object> old = new WeakReference<>(previous);
            Method change = helper.getDeclaredMethod("changeSummary", int.class);
            change.setAccessible(true);
            int generation = 1;
            change.invoke(delegate, generation);
            HASHES.set(0);
            expire(service);
            ObjectNode changed = service.documents(1, 200);
            report.put("changedSnapshotReplaced", previous != cached(service))
                    .put("changedRefreshHashes", HASHES.get()).put("cacheSizeAfterChangedRefresh", cacheSize(service));
            String updated = changed.path("documents").get(0).path("fingerprint").asText();
            report.put("fingerprintChanged", !fingerprint.equals(updated));
            digest = MessageDigest.getInstance("SHA-256", "SUN");
            update(digest, changed);
            String updatedDigest = HexFormat.of().formatHex(digest.digest());
            report.put("changedPageDigest", updatedDigest);
            ObjectNode request = MAPPER.createObjectNode();
            request.putObject("plan").put("intent", "search").put("limit", 2);
            request.putArray("denseCandidates").addObject().put("id", id).put("fingerprint", fingerprint).put("score", .95);
            report.put("staleDenseRejected", service.query(request, MAPPER.createObjectNode()).path("semanticStaleCandidates").asInt());
            previous = null;
            changed = null;
            heap();
            report.put("oldDatasetReleased", old.get() == null);
            report.set("concurrent", MAPPER.valueToTree(concurrent(constructor, rows, generation, updatedDigest)));
            Field queries = helper.getDeclaredField("queries");
            queries.setAccessible(true);
            report.put("sourceQueries", ((Number) queries.get(delegate)).longValue());
        } finally {
            Security.removeProvider(PROVIDER);
        }
        report.put("providerRemoved", Security.getProvider(PROVIDER) == null)
                .put("scope", "Full cache population and refresh/ownership contract; retained Java heap is not production RSS or a performance gate");
        if (!hash(Files.readAllBytes(input)).equals(arguments[4])) throw new IllegalStateException("Frozen input changed");
        Files.writeString(Path.of(arguments[5]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
        System.out.println(MAPPER.writeValueAsString(report));
    }
}
