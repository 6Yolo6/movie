package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.utils.BoundedTtlCache;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "app.catalog.shared-snapshot.enabled", havingValue = "true")
public class CatalogSnapshotService {
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };
    private static final long CHECK_NANOS = Duration.ofSeconds(30).toNanos();
    private static final long RECONCILE_NANOS = Duration.ofMinutes(5).toNanos();
    private static final int AI_LIMIT = 50000;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final BoundedTtlCache<String, List<String>> keywords = new BoundedTtlCache<>(Duration.ofSeconds(60), 512);
    private volatile Snapshot cached;
    private long checkedAt;
    private long loadedAt;
    private String observedWatermark;

    public record Entry(Film film, Integer season, String tmdbType, Double doubanScore, Double imdbScore,
                        Double tmdbVoteAverage, Map<String, JsonNode> arrays, String searchText) { }

    public final class Snapshot {
        private final List<Entry> entries;
        private final List<Film> films;
        private final Map<String, Film> filmById;
        private final Map<String, Map<String, List<String>>> filters;
        private final long generation;
        private volatile CatalogTextIndex text;
        private volatile FeatureIndex features;
        private volatile List<ObjectNode> documents;

        Snapshot(List<Entry> entries) {
            this.entries = List.copyOf(entries);
            this.films = entries.stream().limit(AI_LIMIT).map(Entry::film).toList();
            Map<String, Film> ids = new HashMap<>();
            for (Film film : films) ids.put(film.id(), film);
            this.filmById = Map.copyOf(ids);
            this.filters = buildFilters(entries);
            this.generation = System.currentTimeMillis();
        }

        public List<Film> films() { return films; }
        public Map<String, Film> filmById() { return filmById; }
        public long generation() { return generation; }

        public synchronized CatalogTextIndex text() {
            if (text == null) text = new CatalogTextIndex(films);
            return text;
        }

        public synchronized FeatureIndex features() {
            if (features == null) features = new FeatureIndex(films);
            return features;
        }

        public synchronized List<ObjectNode> documents() {
            if (documents == null) documents = entries.stream().limit(AI_LIMIT).map(CatalogSnapshotService.this::document).toList();
            return documents;
        }
    }

    public CatalogSnapshotService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public synchronized Snapshot current() {
        long now = System.nanoTime();
        if (cached != null && now - checkedAt < CHECK_NANOS) return cached;
        Map<String, Object> watermark = jdbc.queryForMap("SELECT "
                + "(SELECT COUNT(*) FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL) movies, "
                + "(SELECT MAX(updated_at) FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL) movie_updated, "
                + "(SELECT COUNT(*) FROM resource_link WHERE status='ACTIVE' AND audit_status=1 "
                + "AND deleted_at IS NULL AND link_status='NORMAL') resources, "
                + "(SELECT MAX(updated_at) FROM resource_link WHERE status='ACTIVE' AND audit_status=1 "
                + "AND deleted_at IS NULL AND link_status='NORMAL') resource_updated");
        String nextWatermark = watermark.toString();
        if (cached != null && Objects.equals(observedWatermark, nextWatermark) && now - loadedAt < RECONCILE_NANOS) {
            checkedAt = now;
            return cached;
        }
        List<Entry> entries = jdbc.query("SELECT m.id,m.title_cn,m.title_en,m.year,m.category,m.poster_url,m.season,m.tmdb_type,"
                + "m.series_name,m.genres,m.directors,m.actors,m.summary,m.aliases,m.regions,m.languages,m.runtime,"
                + "m.douban_score,m.imdb_score,m.tmdb_vote_average,"
                + "COALESCE(m.tmdb_popularity,0)+COALESCE(m.popularity,0) heat,COALESCE(rc.cnt,0) resources "
                + "FROM movie_metadata m LEFT JOIN (SELECT movie_id,COUNT(*) cnt FROM resource_link "
                + "WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL' GROUP BY movie_id) rc "
                + "ON rc.movie_id=m.id WHERE m.status='ACTIVE' AND m.deleted_at IS NULL ORDER BY m.id", this::entry);
        if (cached == null || !cached.entries.equals(entries)) {
            cached = new Snapshot(entries);
            keywords.invalidateAll();
        }
        observedWatermark = nextWatermark;
        checkedAt = System.nanoTime();
        loadedAt = checkedAt;
        return cached;
    }

    public synchronized void invalidate() {
        checkedAt = 0;
        observedWatermark = null;
        keywords.invalidateAll();
    }

    public List<String> findMatchingIds(String keyword) {
        if (keyword == null || keyword.isBlank()) return List.of();
        Snapshot snapshot = currentOrPrevious();
        if (snapshot == null) return null;
        String lowered = keyword.toLowerCase(Locale.ROOT);
        String cacheKey = snapshot.generation() + "|" + lowered;
        return keywords.getOrCompute(cacheKey, () -> snapshot.entries.stream()
                .filter(entry -> entry.searchText().contains(lowered)).map(entry -> entry.film().id()).toList());
    }

    public Map<String, List<String>> filterOptions(String category) {
        String key = category == null || category.isBlank() ? "" : category.trim();
        Snapshot snapshot = currentOrPrevious();
        if (snapshot == null) return null;
        return snapshot.filters.getOrDefault(key,
                Map.of("genres", List.of(), "regions", List.of(), "languages", List.of(), "years", List.of()));
    }

    private Snapshot currentOrPrevious() {
        try { return current(); }
        catch (org.springframework.dao.DataAccessException error) { return cached; }
    }

    private Entry entry(ResultSet row, int index) throws SQLException {
        Map<String, JsonNode> arrays = new HashMap<>();
        Map<String, List<String>> values = new HashMap<>();
        StringBuilder search = new StringBuilder(192);
        for (String field : List.of("title_cn", "title_en", "directors", "actors", "genres", "regions", "aliases")) {
            String raw = row.getString(field);
            if (raw != null && !raw.isEmpty()) search.append(raw.toLowerCase(Locale.ROOT)).append('\0');
        }
        for (String field : List.of("genres", "directors", "actors", "regions", "languages")) {
            String raw = row.getString(field);
            try {
                JsonNode array = mapper.readTree(Objects.toString(raw, "[]"));
                if (array != null && array.isArray()) arrays.put(field, array);
                List<String> strings = raw == null ? List.of() : mapper.readValue(raw, STRING_LIST);
                values.put(field, strings == null ? List.of() : List.copyOf(strings));
            } catch (Exception error) {
                arrays.put(field, mapper.createArrayNode());
                values.put(field, List.of());
            }
        }
        Double douban = number(row, "douban_score"), imdb = number(row, "imdb_score"), tmdb = number(row, "tmdb_vote_average");
        double rating = Math.max(Objects.requireNonNullElse(douban, 0D),
                Math.max(Objects.requireNonNullElse(imdb, 0D), Objects.requireNonNullElse(tmdb, 0D)));
        Film film = new Film(row.getString("id"), row.getString("title_cn"), row.getString("title_en"),
                (Integer) row.getObject("year"), row.getString("category"), row.getString("poster_url"), row.getString("series_name"),
                values.get("genres"), values.get("directors"), values.get("actors"), rating, row.getDouble("heat"),
                row.getInt("resources"), row.getString("summary"), row.getString("aliases"), values.get("regions"),
                values.get("languages"), NaturalMovieQuery.runtimeMinutes(row.getString("runtime")));
        return new Entry(film, (Integer) row.getObject("season"), row.getString("tmdb_type"), douban, imdb, tmdb,
                Collections.unmodifiableMap(arrays), search.toString());
    }

    private static Double number(ResultSet row, String column) throws SQLException {
        return row.getObject(column) == null ? null : row.getDouble(column);
    }

    private ObjectNode document(Entry entry) {
        Film film = entry.film();
        ObjectNode document = mapper.createObjectNode();
        Map<String, String> strings = new HashMap<>();
        strings.put("id", film.id());
        strings.put("titleCn", film.titleCn());
        strings.put("titleEn", film.titleEn());
        strings.put("category", film.category());
        strings.put("seriesName", film.seriesName());
        strings.put("summary", film.summary());
        strings.put("aliases", film.aliases());
        strings.put("tmdbType", entry.tmdbType());
        strings.forEach((key, value) -> { if (value != null) document.put(key, value); });
        if (film.year() != null) document.put("year", film.year());
        if (entry.season() != null) document.put("season", entry.season());
        entry.arrays().forEach((key, value) -> document.set(key, value));
        if (entry.doubanScore() != null) document.put("doubanScore", entry.doubanScore());
        if (entry.imdbScore() != null) document.put("imdbScore", entry.imdbScore());
        if (entry.tmdbVoteAverage() != null) document.put("tmdbVoteAverage", entry.tmdbVoteAverage());
        if (film.runtimeMinutes() != null) document.put("runtimeMinutes", film.runtimeMinutes());
        document.put("popularity", film.popularity()).put("resourceCount", film.resources());
        String embedding = String.join("\n", document.path("titleCn").asText(), document.path("titleEn").asText(),
                document.path("aliases").asText(), document.path("seriesName").asText(), document.path("genres").toString(),
                document.path("directors").toString(), document.path("actors").toString(), document.path("summary").asText());
        if (embedding.length() > 2200) embedding = embedding.substring(0, 2200);
        document.put("embeddingText", embedding).put("fingerprint", CatalogResearchService.fingerprint(embedding));
        document.set("mediaIdentity", CatalogMediaIdentity.describe(document, mapper));
        return document;
    }

    private Map<String, Map<String, List<String>>> buildFilters(List<Entry> entries) {
        Map<String, Map<String, Set<String>>> categories = new HashMap<>();
        for (Entry entry : entries) {
            Film film = entry.film();
            String category = Objects.toString(film.category(), "").trim();
            for (String key : category.isEmpty() ? List.of("") : List.of("", category)) {
                Map<String, Set<String>> filters = categories.computeIfAbsent(key, ignored -> new HashMap<>());
                for (String field : List.of("genres", "regions", "languages")) {
                    Set<String> values = filters.computeIfAbsent(field, ignored -> new TreeSet<>());
                    for (JsonNode value : entry.arrays().getOrDefault(field, mapper.createArrayNode())) {
                        if (value.isTextual() && !value.asText().isBlank()) values.add(value.asText());
                    }
                }
                Set<String> years = filters.computeIfAbsent("years", ignored -> new TreeSet<>(Comparator.reverseOrder()));
                if (film.year() != null) years.add(film.year().toString());
            }
        }
        Map<String, Map<String, List<String>>> result = new HashMap<>();
        categories.forEach((category, fields) -> {
            Map<String, List<String>> filters = new HashMap<>();
            fields.forEach((field, values) -> filters.put(field, List.copyOf(values)));
            result.put(category, Collections.unmodifiableMap(filters));
        });
        return Collections.unmodifiableMap(result);
    }
}
