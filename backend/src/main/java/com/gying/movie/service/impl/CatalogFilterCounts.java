package com.gying.movie.service.impl;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Build both catalog-wide and per-category rankings while the existing snapshot is loaded. */
final class CatalogFilterCounts {
    private final Map<String, Map<String, Map<String, Integer>>> categories = new HashMap<>();

    void add(String category, Object year, List<String> genres, List<String> regions, List<String> languages) {
        String key = Objects.toString(category, "").trim();
        count("", year, genres, regions, languages);
        if (!key.isEmpty()) count(key, year, genres, regions, languages);
    }

    private void count(String category, Object year, List<String> genres, List<String> regions, List<String> languages) {
        var fields = categories.computeIfAbsent(category, ignored -> new HashMap<>());
        increment(fields, "genres", genres);
        increment(fields, "regions", regions);
        increment(fields, "languages", languages);
        var years = fields.computeIfAbsent("years", ignored -> new HashMap<>());
        if (year != null) years.put(year.toString(), 1);
    }

    private static void increment(Map<String, Map<String, Integer>> fields, String field, List<String> items) {
        var counts = fields.computeIfAbsent(field, ignored -> new HashMap<>());
        if (items == null) return;
        for (int i = 0; i < items.size(); i++) {
            String value = items.get(i);
            // A repeated tag within a single film is only one vote.
            if (value != null && !value.isBlank() && items.indexOf(value) == i) counts.merge(value, 1, Integer::sum);
        }
    }

    Map<String, Map<String, List<String>>> snapshot() {
        Map<String, Map<String, List<String>>> result = new HashMap<>();
        categories.forEach((category, fields) -> {
            Map<String, List<String>> filters = new HashMap<>();
            fields.forEach((field, counts) -> {
                Comparator<String> order = field.equals("years") ? Comparator.reverseOrder()
                        : Comparator.<String>comparingInt(counts::get).reversed().thenComparing(Comparator.naturalOrder());
                filters.put(field, counts.keySet().stream().sorted(order).toList());
            });
            result.put(category, Map.copyOf(filters));
        });
        return Map.copyOf(result);
    }
}
