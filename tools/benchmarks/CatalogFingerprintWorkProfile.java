package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.MessageDigestSpi;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipFile;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CatalogFingerprintWorkProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String PROVIDER = "GYingFingerprintCounter";
    static final AtomicLong HASHES = new AtomicLong();

    public static final class CountingDigest extends MessageDigestSpi {
        private final MessageDigest delegate;

        public CountingDigest() {
            try {
                delegate = MessageDigest.getInstance("SHA-256", "SUN");
            } catch (Exception failure) {
                throw new IllegalStateException("The count-only delegate is unavailable", failure);
            }
        }

        @Override protected void engineUpdate(byte value) { delegate.update(value); }
        @Override protected void engineUpdate(byte[] values, int offset, int length) { delegate.update(values, offset, length); }
        @Override protected byte[] engineDigest() { HASHES.incrementAndGet(); return delegate.digest(); }
        @Override protected void engineReset() { delegate.reset(); }
        @Override protected int engineGetDigestLength() { return delegate.getDigestLength(); }
    }

    static final class CountingProvider extends Provider {
        CountingProvider() {
            super(PROVIDER, "1.0", "Fixture-only SHA-256 work counter with the existing SUN implementation");
            put("MessageDigest.SHA-256", CountingDigest.class.getName());
        }
    }

    static String hash(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256", "SUN").digest(content));
    }

    static ObjectNode loaded(Class<?> type, String expected, String origin) throws Exception {
        Path location = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        String name = type.getName().replace('.', '/') + ".class";
        byte[] content;
        if (Files.isDirectory(location)) {
            content = Files.readAllBytes(location.resolve(name));
        } else {
            try (ZipFile archive = new ZipFile(location.toFile()); var stream = archive.getInputStream(archive.getEntry(name))) {
                content = stream.readAllBytes();
            }
        }
        String actualOrigin = type.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        String digest = hash(content);
        if (!digest.equals(expected) || !actualOrigin.equals(origin)) {
            throw new IllegalStateException("Count-only class source or SHA differs: " + type.getName());
        }
        return MAPPER.createObjectNode().put("name", type.getName()).put("origin", actualOrigin).put("sha256", digest);
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode copy = MAPPER.createObjectNode();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(Comparator.naturalOrder());
            for (String name : names) copy.set(name, canonical(node.get(name)));
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            node.forEach(value -> copy.add(canonical(value)));
            return copy;
        }
        return node;
    }

    static void update(MessageDigest digest, ObjectNode response) throws Exception {
        ObjectNode copy = response.deepCopy();
        copy.remove("queriedAt");
        digest.update(MAPPER.writeValueAsBytes(canonical(copy)));
        digest.update((byte) '\n');
    }

    private static ObjectNode result(String name, int calls, long hashes, MessageDigest digest) {
        return MAPPER.createObjectNode().put("case", name).put("calls", calls).put("sha256Calls", hashes)
                .put("digest", HexFormat.of().formatHex(digest.digest()));
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 8) throw new IllegalArgumentException("Use class SHA/origin, helper SHA, input/SHA, output, repeats and page size");
        int repeats = Integer.parseInt(arguments[6]);
        int size = Integer.parseInt(arguments[7]);
        if (repeats != 32 || size != 200) throw new IllegalArgumentException("Use the frozen count-only work protocol");
        ObjectNode provenance = loaded(CatalogResearchService.class, arguments[0], arguments[1]);
        Class<?> helper = Class.forName("com.gying.movie.service.impl.CatalogSnapshotProfile$FrozenJdbc");
        ObjectNode helperSource = loaded(helper, arguments[2], "file:/frozen-probe/");
        Path input = Path.of(arguments[3]);
        if (!hash(Files.readAllBytes(input)).equals(arguments[4])) throw new IllegalStateException("Frozen public input differs");
        List<Map<String, Object>> rows = MAPPER.readValue(input.toFile(), new TypeReference<>() { });
        if (rows.size() != 18324) throw new IllegalArgumentException("Use the complete frozen public catalog");
        Constructor<?> constructor = helper.getDeclaredConstructor(List.class);
        constructor.setAccessible(true);
        JdbcTemplate jdbc = (JdbcTemplate) constructor.newInstance(rows);
        CatalogResearchService research = new CatalogResearchService(jdbc, MAPPER);
        if (Security.getProvider(PROVIDER) != null || Security.insertProviderAt(new CountingProvider(), 1) != 1) {
            throw new IllegalStateException("The fixture counter provider cannot be installed");
        }
        ObjectNode report = MAPPER.createObjectNode().put("mode", "fingerprint-work-counts").put("rows", rows.size())
                .put("repeats", repeats).put("pageSize", size).put("java", System.getProperty("java.version"))
                .put("processors", Runtime.getRuntime().availableProcessors()).put("maxHeapBytes", Runtime.getRuntime().maxMemory())
                .put("countOnly", true).put("productionReady", false);
        report.set("loadedClass", provenance);
        report.set("frozenJdbcClass", helperSource);
        report.set("gcNames", MAPPER.valueToTree(ManagementFactory.getGarbageCollectorMXBeans().stream().map(bean -> bean.getName()).toList()));
        ArrayNode cases = report.putArray("cases");
        try {
            if (!MessageDigest.getInstance("SHA-256").getProvider().getName().equals(PROVIDER)) {
                throw new IllegalStateException("The fixture counter is not selected");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256", "SUN");
            HASHES.set(0);
            ObjectNode documents = research.documents(1, size);
            update(digest, documents);
            cases.add(result("cold-first-page", 1, HASHES.get(), digest));
            ObjectNode first = documents.deepCopy();
            first.remove("queriedAt");
            report.set("firstPage", first);
            HASHES.set(0);
            digest = MessageDigest.getInstance("SHA-256", "SUN");
            for (int iteration = 0; iteration < repeats; iteration++) update(digest, research.documents(1, size));
            cases.add(result("warm-documents", repeats, HASHES.get(), digest));
            ObjectNode body = MAPPER.createObjectNode();
            body.putObject("plan").put("intent", "search").put("limit", 2);
            ArrayNode hits = body.putArray("denseCandidates");
            for (int index = 0; index < 20; index++) {
                JsonNode document = documents.path("documents").get(index);
                hits.addObject().put("id", document.path("id").asText()).put("fingerprint", document.path("fingerprint").asText()).put("score", .95);
            }
            HASHES.set(0);
            digest = MessageDigest.getInstance("SHA-256", "SUN");
            for (int iteration = 0; iteration < repeats; iteration++) update(digest, research.query(body, MAPPER.createObjectNode()));
            cases.add(result("warm-dense", repeats, HASHES.get(), digest));
            ObjectNode duplicates = body.deepCopy();
            ArrayNode repeated = duplicates.putArray("denseCandidates");
            for (int iteration = 0; iteration < 4; iteration++) hits.forEach(hit -> repeated.add(hit.deepCopy()));
            HASHES.set(0);
            digest = MessageDigest.getInstance("SHA-256", "SUN");
            for (int iteration = 0; iteration < repeats; iteration++) update(digest, research.query(duplicates, MAPPER.createObjectNode()));
            cases.add(result("duplicate-dense", repeats, HASHES.get(), digest));
            Field queries = helper.getDeclaredField("queries");
            queries.setAccessible(true);
            report.put("sourceQueries", ((Number) queries.get(jdbc)).longValue());
        } finally {
            Security.removeProvider(PROVIDER);
        }
        report.put("providerRemoved", Security.getProvider(PROVIDER) == null);
        report.put("scope", "Fixture-only work counts; no timings, allocation, production CPU or resource admission");
        if (!hash(Files.readAllBytes(input)).equals(arguments[4])) throw new IllegalStateException("Frozen public input changed");
        byte[] output = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(report);
        if (output.length > 4 * 1024 * 1024) throw new IllegalStateException("Count-only report exceeds the bounded output budget");
        Files.write(Path.of(arguments[5]), output);
        System.out.println(MAPPER.writeValueAsString(cases));
    }
}
