package com.gying.movie.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fast parser for simple JSON string arrays (e.g. ["剧情","科幻"]) with automatic fallback
 * to Jackson ObjectMapper whenever escapes or non-plain syntax appear, preserving exact output.
 */
public final class JsonStringListParser {
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final int CANONICAL_POOL_MAX = 4096;
    private static final ConcurrentHashMap<String, String> CANONICAL_VOCAB = new ConcurrentHashMap<>(512);

    private JsonStringListParser() {
    }

    public static List<String> parseLenient(String raw, ObjectMapper mapper, boolean canonicalize) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> fast = tryFastParse(raw, canonicalize);
        if (fast != null) return fast;
        try {
            List<String> parsed = mapper.readValue(raw, STRING_LIST_TYPE);
            if (parsed == null || parsed.isEmpty()) return List.of();
            return canonicalize ? canonicalizeList(parsed) : Collections.unmodifiableList(parsed);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public static List<String> parseStrict(String raw, ObjectMapper mapper, boolean canonicalize) throws IOException {
        if (raw == null) return null;
        List<String> fast = tryFastParse(raw, canonicalize);
        if (fast != null) return fast;
        List<String> parsed = mapper.readValue(raw, STRING_LIST_TYPE);
        if (parsed == null) return null;
        if (parsed.isEmpty()) return List.of();
        return canonicalize ? canonicalizeList(parsed) : Collections.unmodifiableList(parsed);
    }

    public static ArrayNode parseToArrayNode(String raw, ObjectMapper mapper, boolean canonicalize) {
        if (raw == null || raw.isEmpty()) return mapper.createArrayNode();
        List<String> fast = tryFastParse(raw, canonicalize);
        if (fast != null) {
            ArrayNode array = mapper.createArrayNode();
            for (String item : fast) {
                array.add(item);
            }
            return array;
        }
        try {
            JsonNode node = mapper.readTree(raw);
            if (node != null && node.isArray()) {
                return (ArrayNode) node;
            }
        } catch (Exception ignored) {
        }
        return mapper.createArrayNode();
    }

    public static String canonicalize(String value) {
        if (value == null || value.isEmpty() || value.length() > 64) return value;
        String existing = CANONICAL_VOCAB.get(value);
        if (existing != null) return existing;
        if (CANONICAL_VOCAB.size() >= CANONICAL_POOL_MAX) return value;
        String prior = CANONICAL_VOCAB.putIfAbsent(value, value);
        return prior != null ? prior : value;
    }

    private static List<String> canonicalizeList(List<String> items) {
        List<String> result = new ArrayList<>(items.size());
        for (String item : items) {
            result.add(canonicalize(item));
        }
        return Collections.unmodifiableList(result);
    }

    static List<String> tryFastParse(String raw, boolean canonicalize) {
        int len = raw.length();
        int pos = skipWs(raw, 0, len);
        if (pos >= len || raw.charAt(pos) != '[') return null;
        pos = skipWs(raw, pos + 1, len);
        if (pos >= len) return null;
        if (raw.charAt(pos) == ']') {
            return skipWs(raw, pos + 1, len) == len ? List.of() : null;
        }

        String first = null;
        String second = null;
        List<String> list = null;
        while (true) {
            if (pos >= len || raw.charAt(pos) != '"') return null;
            int start = ++pos;
            while (pos < len) {
                char ch = raw.charAt(pos);
                if (ch == '"') break;
                if (ch == '\\' || ch < 0x20) return null;
                pos++;
            }
            if (pos >= len) return null;
            String token = raw.substring(start, pos);
            if (canonicalize) token = canonicalize(token);
            if (first == null && list == null) {
                first = token;
            } else if (second == null && list == null) {
                second = token;
            } else {
                if (list == null) {
                    list = new ArrayList<>(4);
                    list.add(first);
                    list.add(second);
                }
                list.add(token);
            }
            pos = skipWs(raw, pos + 1, len);
            if (pos >= len) return null;
            char next = raw.charAt(pos);
            if (next == ']') {
                if (skipWs(raw, pos + 1, len) != len) return null;
                if (list != null) return List.copyOf(list);
                return second == null ? List.of(first) : List.of(first, second);
            }
            if (next != ',') return null;
            pos = skipWs(raw, pos + 1, len);
        }
    }

    private static int skipWs(String s, int pos, int len) {
        while (pos < len) {
            char ch = s.charAt(pos);
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
                pos++;
            } else {
                break;
            }
        }
        return pos;
    }
}
