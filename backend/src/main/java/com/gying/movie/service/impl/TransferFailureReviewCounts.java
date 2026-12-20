package com.gying.movie.service.impl;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Keeps counters and distinct record IDs, never the full diagnostic strings or event list. */
final class TransferFailureReviewCounts {
    private long total;
    private long unknown;
    private LocalDateTime latest;
    private final Map<String, Long> providers = new TreeMap<>();
    private final Map<String, Long> categories = new TreeMap<>();
    private final Map<String, Long> kinds = new TreeMap<>();
    private final Map<String, Long> days = new TreeMap<>();
    private final Map<String, Set<Long>> records = new HashMap<>();
    private final Set<String> movies = new HashSet<>();

    void add(TransferFailureReviewEvent event) {
        total++;
        providers.merge(event.provider(), 1L, Long::sum);
        categories.merge(event.category(), 1L, Long::sum);
        kinds.merge(event.kind(), 1L, Long::sum);
        records.computeIfAbsent(event.kind(), ignored -> new HashSet<>()).add(event.recordId());
        if (event.movieId() != null && !event.movieId().isBlank()) movies.add(event.movieId());
        if ("UNKNOWN".equals(event.category())) unknown++;
        LocalDateTime date = event.occurredAt() == null ? event.observedAt() : event.occurredAt();
        days.merge(date.toLocalDate().toString(), 1L, Long::sum);
        if (latest == null || date.isAfter(latest)) latest = date;
    }

    long total() { return total; }

    Map<String, Object> aggregate() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("eventCount", total);
        summary.put("distinctRecordCount", records.values().stream().mapToLong(Set::size).sum());
        summary.put("transferEventCount", count("QUARK_TASK") + count("BAIDU_TASK") + count("XUNLEI_TASK"));
        summary.put("distinctTransferTaskCount", distinct("QUARK_TASK") + distinct("BAIDU_TASK") + distinct("XUNLEI_TASK"));
        summary.put("discoveryEventCount", count("DISCOVERY"));
        summary.put("distinctDiscoveryCount", distinct("DISCOVERY"));
        summary.put("qqEventCount", count("QQ_SEARCH"));
        summary.put("distinctQqSearchCount", distinct("QQ_SEARCH"));
        summary.put("hubTaskEventCount", count("HUB_TASK"));
        summary.put("distinctHubTaskCount", distinct("HUB_TASK"));
        summary.put("distinctMovieCount", (long) movies.size());
        summary.put("unknownEventCount", unknown);
        summary.put("latestOccurredAt", latest);
        result.put("summary", summary);
        result.put("byProvider", buckets(providers, "provider"));
        result.put("byCategory", buckets(categories, "category"));
        result.put("byKind", buckets(kinds, "kind"));
        result.put("byDay", days.entrySet().stream().map(entry -> Map.<String, Object>of(
                "day", entry.getKey(), "eventCount", entry.getValue())).toList());
        return result;
    }

    private long count(String kind) { return kinds.getOrDefault(kind, 0L); }
    private long distinct(String kind) { return records.getOrDefault(kind, Set.of()).size(); }

    private List<Map<String, Object>> buckets(Map<String, Long> values, String key) {
        return values.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()))
                .map(entry -> Map.<String, Object>of(key, entry.getKey(), "eventCount", entry.getValue())).toList();
    }
}
