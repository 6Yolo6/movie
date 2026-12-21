package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.utils.BackgroundRefreshExecutor;
import com.gying.movie.utils.BoundedTtlCache;
import com.gying.movie.utils.JsonStringListParser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Lightweight watermark-checked catalog index powering fast in-memory keyword pre-filtering
 * and sub-millisecond filter option queries without full-table LIKE/JSON cross-join scans.
 */
@Service
public class CatalogSearchIndexService {
    private static final Logger log = LoggerFactory.getLogger(CatalogSearchIndexService.class);
    private static final long WATERMARK_TTL_NANOS = 30_000_000_000L;

    private record Entry(String id, String searchText) { }

    private static final class Snapshot {
        final String watermark;
        final List<Entry> entries;
        final Map<String, Map<String, List<String>>> filtersByCategory;
        final Map<String, List<String>> seriesIdsByName;

        Snapshot(String watermark, List<Entry> entries, Map<String, Map<String, List<String>>> filtersByCategory,
                 Map<String, List<String>> seriesIdsByName) {
            this.watermark = watermark;
            this.entries = entries;
            this.filtersByCategory = filtersByCategory;
            this.seriesIdsByName = seriesIdsByName;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final BoundedTtlCache<String, List<String>> keywordCache = new BoundedTtlCache<>(Duration.ofSeconds(60), 512);
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Snapshot snapshot;
    private volatile long lastWatermarkCheckNanos;
    private volatile boolean invalidated;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CatalogSnapshotService sharedCatalog;

    public CatalogSearchIndexService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<String> findMatchingIds(String keyword) {
        if (keyword == null || keyword.isBlank()) return List.of();
        if (sharedCatalog != null) return sharedCatalog.findMatchingIds(keyword);
        String lowered = keyword.toLowerCase(Locale.ROOT);
        Snapshot current = currentSnapshot();
        if (current == null) return null;
        String cacheKey = current.watermark + "|" + lowered;
        return keywordCache.getOrCompute(cacheKey, () -> {
            List<String> matched = new ArrayList<>();
            for (Entry entry : current.entries) {
                if (entry.searchText().contains(lowered)) {
                    matched.add(entry.id());
                }
            }
            return List.copyOf(matched);
        });
    }

    public Map<String, List<String>> filterOptions(String category) {
        if (sharedCatalog != null) return sharedCatalog.filterOptions(category);
        Snapshot current = currentSnapshot();
        if (current == null) return null;
        String key = (category == null || category.isBlank()) ? "" : category.trim();
        Map<String, List<String>> found = current.filtersByCategory.get(key);
        if (found != null) return found;
        return Map.of("genres", List.of(), "regions", List.of(), "languages", List.of(), "years", List.of());
    }

    public List<String> findSeriesIds(String seriesName) {
        if (seriesName == null || seriesName.isBlank()) return List.of();
        if (sharedCatalog != null) return sharedCatalog.findSeriesIds(seriesName);
        Snapshot current = currentSnapshot();
        if (current == null) return null;
        String key = seriesName.trim().toLowerCase(Locale.ROOT);
        return current.seriesIdsByName.getOrDefault(key, List.of());
    }

    public void invalidate() {
        if (sharedCatalog != null) sharedCatalog.invalidate();
        invalidated = true;
        lastWatermarkCheckNanos = 0L;
        keywordCache.invalidateAll();
    }

    private Snapshot currentSnapshot() {
        Snapshot current = snapshot;
        long now = System.nanoTime();
        if (current != null && !invalidated && (now - lastWatermarkCheckNanos) < WATERMARK_TTL_NANOS) {
            return current;
        }
        if (current != null && !invalidated) {
            triggerBackgroundRefresh();
            return current;
        }
        return refreshSnapshotSync();
    }

    private void triggerBackgroundRefresh() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            BackgroundRefreshExecutor.shared().execute(() -> {
                try {
                    refreshSnapshotSync();
                } finally {
                    refreshing.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            refreshing.set(false);
        }
    }

    private Snapshot refreshSnapshotSync() {
        synchronized (this) {
            Snapshot current = snapshot;
            long now = System.nanoTime();
            if (current != null && !invalidated && (now - lastWatermarkCheckNanos) < WATERMARK_TTL_NANOS) {
                return current;
            }
            try {
                String watermark = readWatermark();
                if (current != null && !invalidated && watermark != null && watermark.equals(current.watermark)) {
                    lastWatermarkCheckNanos = System.nanoTime();
                    return current;
                }
                Snapshot rebuilt = loadSnapshot(watermark);
                snapshot = rebuilt;
                invalidated = false;
                lastWatermarkCheckNanos = System.nanoTime();
                keywordCache.invalidateAll();
                return rebuilt;
            } catch (Exception error) {
                log.warn("CatalogSearchIndexService refresh skipped: type={}", error.getClass().getSimpleName());
                lastWatermarkCheckNanos = System.nanoTime();
                return current;
            }
        }
    }

    private String readWatermark() {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT /*+ INDEX(movie_metadata idx_movie_status_deleted_updated) */ COUNT(*) cnt, COALESCE(MAX(updated_at), '1970-01-01') latest FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL");
        if (row == null || row.get("cnt") == null) return null;
        return row.get("cnt") + ":" + row.get("latest");
    }

    private Snapshot loadSnapshot(String watermark) {
        List<Entry> entries = new ArrayList<>(16384);
        Map<String, Set<String>> genresByCat = new HashMap<>();
        Map<String, Set<String>> regionsByCat = new HashMap<>();
        Map<String, Set<String>> langsByCat = new HashMap<>();
        Map<String, Set<String>> yearsByCat = new HashMap<>();
        Map<String, List<String>> seriesByName = new HashMap<>();

        jdbc.query("SELECT id, category, year, title_cn, title_en, series_name, directors, actors, genres, regions, languages, aliases "
                + "FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL", rs -> {
            String id = rs.getString("id");
            String category = rs.getString("category");
            Object yearObj = rs.getObject("year");
            String titleCn = rs.getString("title_cn");
            String titleEn = rs.getString("title_en");
            String seriesName = rs.getString("series_name");
            String directors = rs.getString("directors");
            String actors = rs.getString("actors");
            String genres = rs.getString("genres");
            String regions = rs.getString("regions");
            String languages = rs.getString("languages");
            String aliases = rs.getString("aliases");

            StringBuilder sb = new StringBuilder(192);
            appendLower(sb, titleCn);
            appendLower(sb, titleEn);
            appendLower(sb, directors);
            appendLower(sb, actors);
            appendLower(sb, genres);
            appendLower(sb, regions);
            appendLower(sb, aliases);
            entries.add(new Entry(id, sb.toString()));
            if (seriesName != null && !seriesName.isBlank()) {
                String seriesKey = seriesName.trim().toLowerCase(Locale.ROOT);
                seriesByName.computeIfAbsent(seriesKey, ignored -> new ArrayList<>(4)).add(id);
            }

            String catKey = category == null ? "" : category.trim();
            addJsonItems(genresByCat, "", catKey, genres);
            addJsonItems(regionsByCat, "", catKey, regions);
            addJsonItems(langsByCat, "", catKey, languages);
            if (yearObj != null) {
                String yearText = String.valueOf(yearObj);
                yearsByCat.computeIfAbsent("", k -> new TreeSet<>(Comparator.reverseOrder())).add(yearText);
                if (!catKey.isEmpty()) {
                    yearsByCat.computeIfAbsent(catKey, k -> new TreeSet<>(Comparator.reverseOrder())).add(yearText);
                }
            }
        });

        Set<String> categories = new TreeSet<>();
        categories.add("");
        categories.addAll(genresByCat.keySet());
        categories.addAll(regionsByCat.keySet());
        categories.addAll(langsByCat.keySet());
        categories.addAll(yearsByCat.keySet());

        Map<String, Map<String, List<String>>> filters = new HashMap<>(categories.size() * 2);
        for (String cat : categories) {
            Map<String, List<String>> opts = new HashMap<>(8);
            opts.put("genres", List.copyOf(genresByCat.getOrDefault(cat, Set.of())));
            opts.put("regions", List.copyOf(regionsByCat.getOrDefault(cat, Set.of())));
            opts.put("languages", List.copyOf(langsByCat.getOrDefault(cat, Set.of())));
            opts.put("years", List.copyOf(yearsByCat.getOrDefault(cat, Set.of())));
            filters.put(cat, Collections.unmodifiableMap(opts));
        }
        Map<String, List<String>> frozenSeries = new HashMap<>(Math.max(16, (int) (seriesByName.size() / 0.75f) + 1));
        seriesByName.forEach((key, ids) -> frozenSeries.put(key, List.copyOf(ids)));
        return new Snapshot(watermark, List.copyOf(entries), Collections.unmodifiableMap(filters),
                Collections.unmodifiableMap(frozenSeries));
    }

    private void addJsonItems(Map<String, Set<String>> target, String allKey, String catKey, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return;
        List<String> items = JsonStringListParser.parseLenient(rawJson, mapper, true);
        if (items.isEmpty()) return;
        Set<String> allSet = target.computeIfAbsent(allKey, k -> new TreeSet<>());
        Set<String> catSet = catKey.isEmpty() ? null : target.computeIfAbsent(catKey, k -> new TreeSet<>());
        for (String item : items) {
            if (item != null && !item.isBlank()) {
                allSet.add(item);
                if (catSet != null) catSet.add(item);
            }
        }
    }

    private static void appendLower(StringBuilder sb, String value) {
        if (value != null && !value.isEmpty()) {
            sb.append(value.toLowerCase(Locale.ROOT)).append('\0');
        }
    }
}
