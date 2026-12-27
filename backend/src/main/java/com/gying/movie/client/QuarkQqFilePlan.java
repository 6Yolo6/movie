package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.utils.SearchKeywordPolicy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** One QQ transfer attempt. Recognition sees the permitted subset, the helper verifies the full inventory. */
final class QuarkQqFilePlan {
    private static final String INVALID = "QUARK_FILE_PLAN_INVALID";
    private static final String FILTERED = "QUARK_FILE_PLAN_FILTERED";
    private static final String SOURCE = "QUARK_FILE_PLAN_SOURCE";
    private static final String LIMIT = "QUARK_FILE_PLAN_LIMIT";
    private static final Pattern FID = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    private static final Pattern FOLDER = Pattern.compile("/list/share/([a-zA-Z0-9_-]{1,128})/?");
    private static final Pattern LABEL = Pattern.compile("[a-zA-Z0-9]+");
    private static final Pattern AV1_CODEC = Pattern.compile("(?i)(?<![a-z0-9])av1(?![a-z0-9])");
    private static final Pattern UNSAFE = Pattern.compile("[/\\\\\\x00-\\x1f\\x7f]|%[0-9a-fA-F]{2}");
    private static final Pattern LAUNCHER = Pattern.compile(
            "(?i)\\.(?:exe|com|bat|cmd|msi|msp|msix|scr|pif|reg|ps1|psm1|vbs|vbe|js|jse|wsf|wsh|hta|jar|apk|"
                    + "sh|bash|command|app|dmg|lnk|url|webloc|website|desktop|html?|mht)[. ]*$");

    private record Item(String fid, boolean directory, long size, String name, boolean allowed) { }
    private record Directory(List<Item> items, String digest) { }

    private final Function<String, JsonNode> rawReader;
    private final String blockedKeywords;
    private final boolean torrentAllowed;
    private final MaterialFiles materials;
    private final List<MaterialFiles.Entry> expected = new ArrayList<>();
    private final Map<String, Directory> cache = new HashMap<>();
    private final Set<String> allowedFolders = new HashSet<>();
    private final Set<String> seen = new HashSet<>();
    private String baseUrl;
    private boolean blockedVideo;
    private boolean allowedVideo;

    QuarkQqFilePlan(Function<String, JsonNode> rawReader, String blockedKeywords, boolean torrentAllowed) {
        this(rawReader, blockedKeywords, torrentAllowed, null);
    }

    QuarkQqFilePlan(Function<String, JsonNode> rawReader, String blockedKeywords, boolean torrentAllowed, MaterialFiles materials) {
        this.materials = materials;
        this.rawReader = rawReader;
        this.blockedKeywords = blockedKeywords;
        this.torrentAllowed = torrentAllowed;
    }

    boolean allVideosFiltered() {
        return blockedVideo && !allowedVideo;
    }

    JsonNode read(String shareUrl) {
        String folder = scope(shareUrl);
        Directory previous = cache.get(folder);
        if (previous == null && cache.size() >= 64) throw new IllegalStateException(LIMIT);
        JsonNode data = rawReader.apply(shareUrl);
        if (!(data instanceof ObjectNode object) || !data.path("list").isArray()) throw new IllegalStateException(SOURCE);
        checkAncestors(data.path("paths"), "name");
        checkAncestors(data.path("full_path"), "file_name");
        JsonNode list = data.path("list");
        if (list.size() > 512 || previous == null && seen.size() - 1 + list.size() > 2048) {
            throw new IllegalStateException(LIMIT);
        }
        ObjectNode result = object.deepCopy();
        JsonNode copied = result.path("list");
        var permitted = result.putArray("list");
        List<Item> items = new ArrayList<>(list.size());
        for (JsonNode entry : copied) {
            String fid = entry.path("fid").asText("");
            String name = entry.path("file_name").asText("");
            if (!entry.path("fid").isTextual() || !FID.matcher(fid).matches() || fid.equals("0")
                    || !entry.path("file_name").isTextual() || name.isEmpty() || !entry.path("dir").isBoolean()
                    || name.indexOf('\0') >= 0 || name.contains("\r") || name.contains("\n")) {
                throw new IllegalStateException(SOURCE);
            }
            boolean directory = entry.path("dir").asBoolean();
            boolean allowed = permitted(name, directory, blockedKeywords, torrentAllowed);
            items.add(new Item(fid, directory, size(entry), name, allowed));
            if (allowed) permitted.add(entry);
        }
        items.sort(Comparator.comparing(Item::fid));
        String digest = digest(items);
        if (previous != null) {
            if (!digest.equals(previous.digest())) throw new IllegalStateException("QUARK_FILE_PLAN_CHANGED");
            return result;
        }
        for (Item item : items) {
            if (!seen.add(item.fid())) throw new IllegalStateException(INVALID);
            if (item.directory()) {
                if (item.allowed()) allowedFolders.add(item.fid());
            } else if (QuarkAutoSaveClient.isVideoFile(item.name())) {
                if (item.allowed()) allowedVideo = true;
                else blockedVideo = true;
            }
        }
        cache.put(folder, new Directory(items, digest));
        return result;
    }

    Map<String, String> build(String selectedShareUrl, boolean recursive) {
        Map<String, String> plan = new LinkedHashMap<>();
        if (!collect(selectedShareUrl, recursive, 0, plan, "")) throw new IllegalStateException(FILTERED);
        return plan;
    }

    MaterialFiles.Plan buildMaterials(String url) {
        if (materials == null || !expected.isEmpty()) throw new IllegalStateException(INVALID);
        Map<String, String> selection = build(url, true);
        return new MaterialFiles.Plan(Map.copyOf(selection), List.copyOf(expected));
    }

    private boolean collect(String url, boolean recursive, int depth, Map<String, String> plan, String prefix) {
        if (depth > 6) throw new IllegalStateException(LIMIT);
        if (materials != null) materials.checkBudget(cache.size());
        String folder = scope(url);
        if (!cache.containsKey(folder)) read(url);
        Directory directory = cache.get(folder);
        StringBuilder bits = new StringBuilder();
        Set<String> names = new HashSet<>();
        boolean matched = false;
        for (Item item : directory.items()) {
            String path = prefix + item.name();
            boolean select = item.allowed();
            if (select && item.directory()) {
                if (recursive && (materials == null || materials.acceptDirectory(path))) {
                    matched |= collect(baseUrl + "#/list/share/" + item.fid(), true, depth + 1, plan, path + "/");
                }
                select = plan.containsKey(item.fid());
            } else if (select && materials != null) {
                select = materials.accept(path, item.size());
                matched |= select;
            } else if (select) {
                matched |= QuarkAutoSaveClient.isVideoFile(item.name());
            }
            if (select && materials != null) {
                expected.add(new MaterialFiles.Entry(path, item.directory(), item.directory() ? 0 : item.size()));
            }
            if (select && !names.add(item.name())) throw new IllegalStateException(INVALID);
            bits.append(select ? '1' : '0');
        }
        // Keep subtitle-only branches when a sibling contains the video, but omit empty branches entirely.
        if (!names.isEmpty()) plan.put(folder, directory.digest() + ":" + bits);
        return matched;
    }

    private String scope(String url) {
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalStateException(INVALID);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"pan.quark.cn".equalsIgnoreCase(uri.getRawAuthority())
                || !uri.getRawPath().matches("/s/[a-zA-Z0-9_-]{1,128}/?")) throw new IllegalStateException(INVALID);
        String fragment = uri.getRawFragment();
        String base = fragment == null ? url : url.substring(0, url.indexOf('#'));
        String folder = "0";
        if (fragment != null && !Set.of("", "/", "/list/share", "/list/share/").contains(fragment)) {
            var match = FOLDER.matcher(fragment);
            if (!match.matches()) throw new IllegalStateException(INVALID);
            folder = match.group(1);
        }
        if (baseUrl == null) {
            baseUrl = base;
            seen.add(folder);
            allowedFolders.add(folder);
        }
        if (!baseUrl.equals(base) || !allowedFolders.contains(folder)) throw new IllegalStateException(INVALID);
        return folder;
    }

    private void checkAncestors(JsonNode paths, String field) {
        for (JsonNode path : paths) {
            String name = path.path(field).asText("");
            // The helper can supply a nameless placeholder for a fragment or a synthetic root marker.
            if (!name.isBlank() && !(name.equals("/") && path.path("fid").asText().equals("0"))
                    && !permitted(name, true, blockedKeywords, torrentAllowed)) throw new IllegalStateException(FILTERED);
        }
    }

    static boolean permitted(String original, boolean directory, String blockedKeywords, boolean torrentAllowed) {
        String name = Normalizer.normalize(original, Normalizer.Form.NFKC).strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || UNSAFE.matcher(original).find()
                || UNSAFE.matcher(name).find()) return false;
        // Give the codec an alphabetic boundary so the built-in AV token does not match AV1.
        // Preserve AV1 itself for administrators who explicitly block that substring.
        if (SearchKeywordPolicy.blocked(AV1_CODEC.matcher(name).replaceAll("codecAV1"), blockedKeywords)) return false;
        // The policy removes punctuation. Also check standalone labels such as Movie.NSFW.Copy.mp4.
        var labels = LABEL.matcher(name);
        while (labels.find()) {
            String label = labels.group();
            if (!"AV1".equalsIgnoreCase(label) && SearchKeywordPolicy.blocked(label, null)) return false;
        }
        return directory || !LAUNCHER.matcher(name).find()
                && (torrentAllowed || !name.matches("(?i).*\\.torrent[. ]*$"));
    }

    private static long size(JsonNode node) {
        String value = node.path("size").asText("");
        if (value.isEmpty()) return 0;
        try {
            long size = Long.parseLong(value);
            if (size >= 0) return size;
        } catch (NumberFormatException invalid) {
            // Do not include the provider response in task errors.
        }
        throw new IllegalStateException(SOURCE);
    }

    /** Identical to quark_account_routing._selected_tree, including untrimmed names and the last newline. */
    private static String digest(List<Item> items) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Item item : items) {
                String line = item.fid() + '\0' + (item.directory() ? 'D' : 'F') + '\0' + item.size() + '\0' + item.name() + '\n';
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(INVALID, impossible);
        }
    }
}
