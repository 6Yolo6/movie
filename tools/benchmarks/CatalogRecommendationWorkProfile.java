package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jdk.jfr.Recording;
import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

public final class CatalogRecommendationWorkProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() { };
    private static volatile Object retained;
    private record Workload(String name, Map<String, Double> profile, Set<String> excluded,
                            List<Interaction> interactions, Constraints constraints, int limit) { }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length < 5 || arguments.length > 7) throw new IllegalArgumentException("Use catalog.json output-directory samples warmup-rounds profile [case-names] or equivalence baseline.jar candidate-classes");
        Path output = Path.of(arguments[1]);
        int samples = Integer.parseInt(arguments[2]), warmups = Integer.parseInt(arguments[3]);
        boolean profile = Boolean.parseBoolean(arguments[4]);
        if (samples < 10 || samples > 1000 || warmups < 1 || warmups > 30) throw new IllegalArgumentException("Unbounded workload");
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!threads.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters unavailable");
        threads.setThreadAllocatedMemoryEnabled(true);
        List<Map<String, Object>> rows = MAPPER.readValue(Path.of(arguments[0]).toFile(), new TypeReference<>() { });
        List<Film> films = rows.stream().map(CatalogRecommendationWorkProfile::film).toList();
        List<Workload> workloads = workloads(films);
        if (arguments[4].equals("equivalence")) {
            if (arguments.length != 7) throw new IllegalArgumentException("Equivalence needs both isolated implementations");
            verifySameProcess(films, workloads, Path.of(arguments[5]), Path.of(arguments[6]), output);
            return;
        }
        if (arguments.length > 6) throw new IllegalArgumentException("Unexpected workload arguments");
        FeatureIndex index = new FeatureIndex(films);
        if (arguments.length == 6) {
            List<String> selected = List.of(arguments[5].split(","));
            Set<String> available = workloads.stream().map(Workload::name).collect(java.util.stream.Collectors.toSet());
            if (selected.isEmpty() || selected.size() != selected.stream().distinct().count() || selected.stream().anyMatch(name -> !available.contains(name)))
                throw new IllegalArgumentException("Unknown or repeated workload case");
            workloads = workloads.stream().filter(workload -> selected.contains(workload.name())).toList();
        }
        for (int warmup = 0; warmup < warmups; warmup++) for (Workload workload : workloads) retained = query(index, workload);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows.size());
        result.put("java", System.getProperty("java.version"));
        result.put("samples", samples);
        result.put("warmupRounds", warmups);
        result.put("requests", requestDescriptions(workloads));
        List<Map<String, Object>> timings = new ArrayList<>();
        try (Recording recording = new Recording()) {
            if (profile) {
                recording.setMaxSize(32 * 1024 * 1024);
                recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(20)).withStackTrace();
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "500/s").withStackTrace();
                recording.start();
            }
            result.put("before", metrics(threads));
            for (Workload workload : workloads) {
                Map<String, Object> before = metrics(threads);
                double[] times = new double[samples];
                long allocated = 0, cpuNanos = 0;
                String expectedDigest = null;
                int expectedBytes = -1, returned = -1;
                JsonNode firstOutput = null;
                for (int sample = 0; sample < samples; sample++) {
                    long allocatedBefore = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
                    long cpuBefore = threads.getCurrentThreadCpuTime();
                    long started = System.nanoTime();
                    List<Ranked> ranked = query(index, workload);
                    times[sample] = (System.nanoTime() - started) / 1_000_000D;
                    long allocatedAfter = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
                    long cpuAfter = threads.getCurrentThreadCpuTime();
                    if (allocatedAfter < allocatedBefore || cpuAfter < cpuBefore) throw new IllegalStateException("Thread counter moved backwards");
                    allocated += allocatedAfter - allocatedBefore;
                    cpuNanos += cpuAfter - cpuBefore;
                    byte[] encoded = MAPPER.writeValueAsBytes(canonical(MAPPER.valueToTree(ranked)));
                    String digest = hex(MessageDigest.getInstance("SHA-256").digest(encoded));
                    if (expectedDigest == null) {
                        expectedDigest = digest;
                        expectedBytes = encoded.length;
                        returned = ranked.size();
                        firstOutput = canonical(MAPPER.valueToTree(ranked));
                    } else if (!expectedDigest.equals(digest) || expectedBytes != encoded.length || returned != ranked.size()) {
                        throw new IllegalStateException("Recommendation output changed within case: " + workload.name());
                    }
                    retained = ranked;
                }
                Map<String, Object> after = metrics(threads);
                Arrays.sort(times);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("case", workload.name());
                row.put("samples", samples);
                row.put("latenciesMs", times);
                row.put("medianMs", (times[(samples - 1) / 2] + times[samples / 2]) / 2);
                row.put("p95Ms", times[(int) Math.ceil(samples * .95) - 1]);
                row.put("p99Ms", times[(int) Math.ceil(samples * .99) - 1]);
                row.put("before", before);
                row.put("after", after);
                row.put("threadAllocatedBytesPerRequest", allocated / (double) samples);
                row.put("threadCpuMsPerRequest", cpuNanos / 1_000_000D / samples);
                row.put("processCpuMsPerRequest", delta(before, after, "processCpuNanos") / 1_000_000D / samples);
                row.put("gcMillis", delta(before, after, "gcMillis"));
                row.put("compilationMillis", delta(before, after, "compilationMillis"));
                row.put("responseDigest", expectedDigest);
                row.put("responseBytes", expectedBytes);
                row.put("returned", returned);
                row.put("firstOutput", firstOutput);
                row.put("successful", samples);
                row.put("failures", 0);
                row.put("responsesChecked", samples);
                timings.add(row);
                System.out.println(MAPPER.writeValueAsString(Map.of("case", workload.name(), "samples", samples,
                        "medianMs", row.get("medianMs"), "allocatedBytesPerRequest", row.get("threadAllocatedBytesPerRequest"))));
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

    private static List<Workload> workloads(List<Film> films) {
        if (films.size() < 40) throw new IllegalArgumentException("Representative recommendation catalog is too small");
        List<String> seeds = films.subList(0, Math.min(8, films.size())).stream().map(Film::id).toList();
        Map<String, Double> profile = new LinkedHashMap<>();
        for (int index = 0; index < seeds.size(); index++) profile.put(seeds.get(index), 3D - index * .2D);
        Set<String> excluded = Set.copyOf(seeds);
        List<Interaction> interactions = new ArrayList<>();
        for (int user = 0; user < 240; user++) {
            String name = "fixture-user-" + user;
            interactions.add(new Interaction(name, seeds.get(user % seeds.size())));
            interactions.add(new Interaction(name, films.get((user * 37 + 17) % films.size()).id()));
            interactions.add(new Interaction(name, films.get((user * 71 + 31) % films.size()).id()));
        }
        for (int index = 0; index < 48000; index++) interactions.add(new Interaction("fixture-noise-" + (index % 1300), films.get((index * 97 + 11) % films.size()).id()));
        Set<String> genres = films.stream().filter(film -> film.genres() != null).flatMap(film -> film.genres().stream()).filter(value -> value.contains("科幻")).findFirst().map(value -> Set.of(value)).orElse(Set.of());
        return List.of(
                new Workload("cold-start", Map.of(), Set.of(), List.of(), Constraints.none(), 12),
                new Workload("personalized", profile, excluded, List.copyOf(interactions), Constraints.none(), 12),
                new Workload("personalized-constrained", profile, excluded, List.copyOf(interactions), new Constraints(genres, "mv", null, 6), 12),
                new Workload("personalized-wide", profile, excluded, List.copyOf(interactions), Constraints.none(), 30),
                new Workload("empty", profile, excluded, List.copyOf(interactions), new Constraints(Set.of(), "fixture-no-such-category", null, 0), 30));
    }

    private static List<Ranked> query(FeatureIndex index, Workload workload) {
        UserFeatures features = index.features(workload.profile());
        return index.recommend(features, workload.excluded(), workload.interactions(), workload.constraints(), workload.limit());
    }

    private static Film film(Map<String, Object> row) {
        return new Film(text(row, "id"), text(row, "title_cn"), text(row, "title_en"), row.get("year") == null ? null : integer(row, "year"), text(row, "category"),
                text(row, "poster_url"), text(row, "series_name"), strings(row.get("genres")), strings(row.get("directors")), strings(row.get("actors")),
                Math.max(number(row, "douban_score"), Math.max(number(row, "imdb_score"), number(row, "tmdb_vote_average"))), number(row, "heat"), integer(row, "resources"),
                text(row, "summary"), text(row, "aliases"), strings(row.get("regions")), strings(row.get("languages")), NaturalMovieQuery.runtimeMinutes(text(row, "runtime")));
    }

    private static String text(Map<String, Object> row, String key) { return row.get(key) == null ? null : row.get(key).toString(); }
    private static int integer(Map<String, Object> row, String key) { return row.get(key) instanceof Number value ? value.intValue() : 0; }
    private static double number(Map<String, Object> row, String key) { return row.get(key) instanceof Number value ? value.doubleValue() : 0D; }
    private static List<String> strings(Object value) {
        if (value == null || value.toString().isBlank()) return List.of();
        try { return MAPPER.readValue(value.toString(), STRINGS); } catch (Exception error) { return List.of(); }
    }
    private static long delta(Map<String, Object> before, Map<String, Object> after, String key) {
        long change = ((Number) after.get(key)).longValue() - ((Number) before.get(key)).longValue();
        if (change < 0) throw new IllegalStateException("Counter moved backwards: " + key);
        return change;
    }
    private static Map<String, Object> metrics(com.sun.management.ThreadMXBean threads) throws Exception {
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("heapUsedBytes", heap.getUsed());
        result.put("heapCommittedBytes", heap.getCommitted());
        result.put("threadAllocatedBytes", threads.getThreadAllocatedBytes(Thread.currentThread().getId()));
        result.put("threadCpuNanos", threads.getCurrentThreadCpuTime());
        result.put("processCpuNanos", ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime());
        result.put("gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum());
        result.put("gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum());
        result.put("compilationMillis", ManagementFactory.getCompilationMXBean().getTotalCompilationTime());
        result.put("cgroupMemoryBytes", Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/memory.current")).trim()));
        result.put("cgroupPeakBytes", Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/memory.peak")).trim()));
        var rss = java.util.regex.Pattern.compile("(?m)^VmRSS:\\s+(\\d+)").matcher(Files.readString(Path.of("/proc/self/status")));
        if (!rss.find()) throw new IllegalStateException("Process RSS unavailable");
        result.put("rssBytes", Long.parseLong(rss.group(1)) * 1024);
        return result;
    }
    private static String hex(byte[] value) { return java.util.HexFormat.of().formatHex(value); }
    private static List<Map<String, Object>> requestDescriptions(List<Workload> workloads) throws Exception {
        List<Map<String, Object>> descriptions = new ArrayList<>();
        for (Workload workload : workloads) {
            Map<String, Object> description = new LinkedHashMap<>();
            description.put("case", workload.name());
            description.put("profile", new TreeMap<>(workload.profile()));
            description.put("excluded", workload.excluded().stream().sorted().toList());
            description.put("interactionsSha256", hex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(canonical(MAPPER.valueToTree(workload.interactions()))))));
            description.put("interactionSize", workload.interactions().size());
            description.put("constraints", canonical(MAPPER.valueToTree(workload.constraints())));
            description.put("limit", workload.limit());
            descriptions.add(description);
        }
        return descriptions;
    }
    private static void verifySameProcess(List<Film> films, List<Workload> workloads, Path baseline, Path candidate, Path output) throws Exception {
        List<Map<String, Object>> comparisons = new ArrayList<>();
        try (EngineMirror original = new EngineMirror(new URL[]{baseline.toUri().toURL()}, films);
             EngineMirror changed = new EngineMirror(new URL[]{candidate.toUri().toURL(), baseline.toUri().toURL()}, films)) {
            for (Workload workload : workloads) {
                JsonNode expected = null;
                for (int replay = 0; replay < 3; replay++) {
                    JsonNode before = canonical(MAPPER.valueToTree(original.query(workload)));
                    JsonNode after = canonical(MAPPER.valueToTree(changed.query(workload)));
                    if (!before.equals(after) || expected != null && !expected.equals(before)) {
                        Files.writeString(output.resolve("equivalence-difference.json"), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("case", workload.name(), "baseline", before, "candidate", after)));
                        throw new IllegalStateException("Bit-exact algorithm comparison failed: " + workload.name());
                    }
                    expected = before;
                }
                comparisons.add(Map.of("case", workload.name(), "replays", 3, "bitExact", true, "returned", expected.size(),
                        "responseDigest", hex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(expected)))));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("complete", true);
        result.put("bitExactSameProcessPassed", true);
        result.put("java", System.getProperty("java.version"));
        result.put("rows", films.size());
        result.put("requests", requestDescriptions(workloads));
        result.put("comparisons", comparisons);
        result.put("sharedJvmCollectionSalt", true);
        Files.writeString(output.resolve("equivalence.json"), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(Map.of("bitExactSameProcessPassed", true, "cases", comparisons.size(), "rows", films.size())));
    }
    private static final class EngineMirror implements AutoCloseable {
        private static final String PREFIX = "com.gying.movie.service.impl.CatalogRecommendationEngine$";
        private final URLClassLoader loader;
        private final Constructor<?> interactionConstructor, constraintsConstructor;
        private final Method features, recommend;
        private final Object index;
        EngineMirror(URL[] locations, List<Film> films) throws Exception {
            loader = new URLClassLoader(locations, ClassLoader.getPlatformClassLoader());
            Class<?> filmClass = loader.loadClass(PREFIX + "Film"), indexClass = loader.loadClass(PREFIX + "FeatureIndex");
            Constructor<?> filmConstructor = filmClass.getConstructor(String.class, String.class, String.class, Integer.class, String.class,
                    String.class, String.class, List.class, List.class, List.class, double.class, double.class, int.class,
                    String.class, String.class, List.class, List.class, Integer.class);
            List<Object> mirrored = new ArrayList<>();
            for (Film movie : films) mirrored.add(filmConstructor.newInstance(movie.id(), movie.titleCn(), movie.titleEn(), movie.year(), movie.category(),
                    movie.posterUrl(), movie.seriesName(), movie.genres(), movie.directors(), movie.actors(), movie.rating(), movie.popularity(), movie.resources(),
                    movie.summary(), movie.aliases(), movie.regions(), movie.languages(), movie.runtimeMinutes()));
            index = indexClass.getConstructor(List.class).newInstance(mirrored);
            interactionConstructor = loader.loadClass(PREFIX + "Interaction").getConstructor(String.class, String.class);
            Class<?> constraintsClass = loader.loadClass(PREFIX + "Constraints");
            constraintsConstructor = constraintsClass.getConstructor(Set.class, String.class, Integer.class, double.class, Integer.class, Integer.class,
                    Integer.class, Set.class, Set.class, Set.class, Set.class, Set.class);
            features = indexClass.getMethod("features", Map.class);
            recommend = indexClass.getMethod("recommend", loader.loadClass(PREFIX + "UserFeatures"), Set.class, List.class, constraintsClass, int.class);
        }
        Object query(Workload workload) throws Exception {
            List<Object> interactions = new ArrayList<>();
            for (Interaction interaction : workload.interactions()) interactions.add(interactionConstructor.newInstance(interaction.user(), interaction.movie()));
            Constraints filter = workload.constraints();
            Object constraints = constraintsConstructor.newInstance(filter.genres(), filter.category(), filter.year(), filter.minRating(), filter.yearFrom(),
                    filter.yearTo(), filter.maxRuntime(), filter.excludedGenres(), filter.directors(), filter.actors(), filter.regions(), filter.languages());
            return recommend.invoke(index, features.invoke(index, workload.profile()), workload.excluded(), interactions, constraints, workload.limit());
        }
        public void close() throws Exception { loader.close(); }
    }
    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var result = MAPPER.createObjectNode();
            List<String> names = new ArrayList<>(); node.fieldNames().forEachRemaining(names::add); names.sort(Comparator.naturalOrder());
            for (String name : names) result.set(name, canonical(node.get(name)));
            return result;
        }
        if (node.isArray()) { var result = MAPPER.createArrayNode(); for (JsonNode item : node) result.add(canonical(item)); return result; }
        return node;
    }
}
