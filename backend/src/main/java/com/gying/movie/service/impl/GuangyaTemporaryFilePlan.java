package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.service.impl.GuangyaTemporaryTaskState.ExpectedFile;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.SearchKeywordPolicy;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** A clean folder remains intact; mixed folders contribute only safe children without name collisions. */
final class GuangyaTemporaryFilePlan {
    private static final Set<String> VIDEOS = Set.of("mp4", "mkv", "avi", "mov", "wmv", "ts", "m4v", "flv", "webm", "m2ts", "rmvb", "mpg", "mpeg", "vob", "iso");
    private static final Pattern LAUNCHER = Pattern.compile("(?i).*\\.(?:exe|msi|bat|cmd|ps1|vbs|js|lnk|url|scr|app)[. ]*$");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9]+");
    private static final Pattern AV1 = Pattern.compile("(?i)(?<![A-Za-z0-9])AV1(?![A-Za-z0-9])");
    record Entry(String id, String parentId, String name, String path, long size, boolean directory, String hash, boolean allowed) { }
    record Plan(List<String> roots, List<ExpectedFile> expected, String inventoryHash) { }
    private final GuangyaProperties properties;
    private final ObjectMapper json;
    GuangyaTemporaryFilePlan(GuangyaProperties properties, ObjectMapper json) { this.properties = properties; this.json = json; }

    Plan material(Function<String, List<JsonNode>> reader, String digest) {
        List<Entry> items = inventory(reader, "", true);
        if (items.size() != 1) throw error("SOURCE_NO_ALLOWED_FILES");
        Entry file = items.get(0);
        if (file.directory() || file.size() <= 0 || !digest.equalsIgnoreCase(file.hash())
                || !file.name().matches("(?i).+\\.(pdf|epub|mobi|azw3|txt|docx|pptx|xlsx)"))
            throw error("SOURCE_NO_ALLOWED_FILES");
        return new Plan(List.of(file.id()), List.of(new ExpectedFile(file.name(), file.size(), false, file.hash())), digest);
    }

    Plan source(Function<String, List<JsonNode>> reader) {
        List<Entry> inventory = inventory(reader, "", false);
        if (inventory.isEmpty()) throw error("SOURCE_INVALID");
        List<String> roots = new ArrayList<>(); List<ExpectedFile> expected = new ArrayList<>(); Set<String> names = new HashSet<>();
        Map<String, List<Entry>> parents = new LinkedHashMap<>();
        inventory.forEach(entry -> parents.computeIfAbsent(entry.parentId(), ignored -> new ArrayList<>()).add(entry));
        for (Entry root : parents.getOrDefault("", List.of())) select(root, inventory, parents, roots, expected, names);
        if (expected.stream().noneMatch(file -> !file.directory() && video(file.path()))) throw error("SOURCE_NO_ALLOWED_FILES");
        try { return new Plan(roots.stream().sorted().toList(), sorted(expected), ResourceHubHashUtils.sha256(json.writeValueAsString(inventory.stream().sorted(Comparator.comparing(Entry::path)).toList()))); }
        catch (IllegalStateException failure) { throw failure; }
        catch (Exception ignored) { throw error("GUANGYA_PLAN_INVALID"); }
    }

    boolean matches(Function<String, List<JsonNode>> reader, String root, List<ExpectedFile> plan, boolean subset) {
        List<Entry> actual = inventory(reader, root, true);
        Map<String, ExpectedFile> expected = new LinkedHashMap<>();
        for (ExpectedFile file : plan) if (expected.put(file.path(), file) != null) throw error("GUANGYA_PLAN_INVALID");
        for (Entry file : actual) {
            ExpectedFile wanted = expected.get(file.path());
            if (wanted == null || wanted.directory() != file.directory() || wanted.size() != file.size()
                    || wanted.hash() != null && file.hash() != null && !wanted.hash().equals(file.hash())) return false;
        }
        return subset || actual.size() == expected.size();
    }

    private void select(Entry root, List<Entry> inventory, Map<String, List<Entry>> parents,
            List<String> roots, List<ExpectedFile> expected, Set<String> names) {
        if (!root.allowed()) return;
        List<Entry> subtree = inventory.stream().filter(entry -> entry.path().equals(root.path()) || entry.path().startsWith(root.path() + "/")).toList();
        if (subtree.stream().allMatch(Entry::allowed) && subtree.stream().anyMatch(entry -> !entry.directory())) {
            if (!names.add(root.name())) throw error("GUANGYA_SAFE_ROOT_NAME_CONFLICT");
            roots.add(root.id());
            for (Entry entry : subtree) expected.add(new ExpectedFile(root.name() + entry.path().substring(root.path().length()), entry.size(), entry.directory(), entry.hash()));
        } else if (root.directory()) for (Entry child : parents.getOrDefault(root.id(), List.of())) select(child, inventory, parents, roots, expected, names);
    }

    private List<Entry> inventory(Function<String, List<JsonNode>> reader, String root, boolean requireAllowed) {
        List<Entry> result = new ArrayList<>(); Set<String> ids = new HashSet<>(); Set<String> paths = new HashSet<>();
        walk(reader, root, "", result, ids, paths, 0, requireAllowed); return result;
    }
    private void walk(Function<String, List<JsonNode>> reader, String parent, String prefix, List<Entry> result,
            Set<String> ids, Set<String> paths, int depth, boolean requireAllowed) {
        if (depth > Math.max(1, Math.min(24, properties.getMaxDepth()))) throw error("GUANGYA_TREE_LIMIT");
        List<JsonNode> rows = reader.apply(parent); if (rows == null) throw error("GUANGYA_TREE_INVALID");
        for (JsonNode row : rows) {
            String id = opaque(text(row, "fileId")); String name = text(row, "fileName");
            if (!safeName(name) || !ids.add(id)) throw error("GUANGYA_TREE_INVALID");
            // The share view root may retain an original owner parent; nested and owned children must match.
            if (!parent.isEmpty() && row.hasNonNull("parentId") && !parent.equals(row.path("parentId").asText())) throw error("GUANGYA_TREE_PARENT_CHANGED");
            boolean directory = directory(row); boolean allowed = allowed(name, directory); String path = prefix + name;
            if (!paths.add(path) || row.path("dirType").asInt(0) == 4) throw error("GUANGYA_TREE_INVALID");
            if (requireAllowed && !allowed) throw error("GUANGYA_DESTINATION_CHANGED");
            result.add(new Entry(id, parent, name, path, directory ? 0 : size(row), directory, firstText(row, "sha1", "md5"), allowed));
            if (result.size() > Math.max(1, Math.min(10000, properties.getMaxEntries()))) throw error("GUANGYA_TREE_LIMIT");
            if (directory && allowed) walk(reader, id, path + "/", result, ids, paths, depth + 1, requireAllowed);
        }
    }
    static boolean directory(JsonNode row) {
        JsonNode type = row.get("resType");
        if (type == null || !type.isIntegralNumber() || !(type.asInt() == 1 || type.asInt() == 2)) throw error("GUANGYA_FILE_TYPE_INVALID");
        return type.asInt() == 2;
    }
    static String firstText(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) return null;
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && (value.isTextual() || value.isIntegralNumber()) && !value.asText().isEmpty()) return value.asText();
        }
        return null;
    }
    static String text(JsonNode node, String field) { String value = firstText(node, field); if (value == null) throw error("GUANGYA_RESPONSE_INVALID"); return value; }
    static String opaque(String value) {
        if (value == null || value.isEmpty() || value.length() > 32768 || value.chars().anyMatch(c -> c <= 32 || c == 127)) throw error("GUANGYA_ID_INVALID");
        return value;
    }
    private static long size(JsonNode row) {
        JsonNode size = row.hasNonNull("fileSize") ? row.get("fileSize") : row.get("size");
        try {
            if (size == null || !(size.isIntegralNumber() || size.isTextual())) throw error("GUANGYA_FILE_SIZE_INVALID");
            long value = Long.parseLong(size.asText()); if (value < 0) throw error("GUANGYA_FILE_SIZE_INVALID"); return value;
        } catch (NumberFormatException ignored) { throw error("GUANGYA_FILE_SIZE_INVALID"); }
    }
    private static boolean safeName(String name) { return name != null && !name.isBlank() && name.length() <= 1024 && !name.equals(".") && !name.equals("..") && name.chars().noneMatch(c -> c < 32 || c == 127 || c == '/' || c == '\\'); }
    private static boolean allowed(String name, boolean directory) {
        if (!safeName(name)) return false; String value = Normalizer.normalize(name, Normalizer.Form.NFKC);
        if (SearchKeywordPolicy.blocked(AV1.matcher(value).replaceAll("codecAV1"), null)) return false;
        var labels = LABEL.matcher(value); while (labels.find()) if (!"AV1".equalsIgnoreCase(labels.group()) && SearchKeywordPolicy.blocked(labels.group(), null)) return false;
        return directory || !LAUNCHER.matcher(value).matches() && !value.matches("(?i).*\\.torrent[. ]*$");
    }
    private static boolean video(String path) { int dot = path.lastIndexOf('.'); return dot >= 0 && VIDEOS.contains(path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT)); }
    private static List<ExpectedFile> sorted(List<ExpectedFile> files) { return files.stream().sorted(Comparator.comparing(ExpectedFile::path)).toList(); }
    static IllegalStateException error(String code) { return new IllegalStateException(code); }
}
