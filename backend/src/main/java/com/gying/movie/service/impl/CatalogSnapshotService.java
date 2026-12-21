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
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "app.catalog.shared-snapshot.enabled", havingValue = "true")
public class CatalogSnapshotService {
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };
    private static final long CHECK_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int AI_LIMIT = 50000;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final LongSupplier ticker;
    private volatile Snapshot cached;
    private volatile long checkedAt;
    private long attemptedAt;
    private RuntimeException lastFailure;
    private volatile boolean invalidated;

    public record Entry(Film film, Integer season, String tmdbType, Double doubanScore, Double imdbScore,
                        Double tmdbVoteAverage, Map<String, JsonNode> arrays, String searchText) { }
    private record Row(String id, String titleCn, String titleEn, Integer year, String category, String posterUrl,
                       Integer season, String tmdbType, String seriesName, String genres, String directors,
                       String actors, String summary, String aliases, String regions, String languages, String runtime,
                       Double doubanScore, Double imdbScore, Double tmdbVoteAverage, double heat, int resources) { }

    public final class Snapshot {
        private final List<Entry> entries;
        private final Map<String, Row> rows;
        private final List<Film> films;
        private final Map<String, Film> filmById;
        private final Map<String, Map<String, List<String>>> filters;
        private final Map<String, List<String>> seriesIdsByName;
        private final long generation;
        private volatile CatalogTextIndex text;
        private volatile FeatureIndex features;
        private volatile List<ObjectNode> documents;
        private volatile List<Film> researchFilms;
        private volatile Map<String, Film> researchFilmById;
        private volatile CatalogTextIndex researchText;
        private CatalogAiService.Snapshot aiView;
        private CatalogResearchService.Dataset researchView;
        private final BoundedTtlCache<String, List<String>> keywords = new BoundedTtlCache<>(Duration.ofSeconds(60), 512);

        Snapshot(List<Entry> entries, Map<String, Row> rows) {
            this.entries = List.copyOf(entries);
            this.rows = Map.copyOf(rows);
            this.films = entries.stream().limit(AI_LIMIT).map(Entry::film).toList();
            Map<String, Film> ids = new HashMap<>();
            for (Film film : films) ids.put(film.id(), film);
            this.filmById = Map.copyOf(ids);
            this.filters = buildFilters(entries);
            this.seriesIdsByName = buildSeriesIndex(entries);
            this.generation = System.currentTimeMillis();
        }

        public List<Film> films() { return films; }
        public Map<String, Film> filmById() { return filmById; }
        public long generation() { return generation; }

        synchronized CatalogAiService.Snapshot aiView() {
            if (aiView == null) aiView = new CatalogAiService.Snapshot(this);
            return aiView;
        }

        synchronized CatalogResearchService.Dataset researchView() {
            if (researchView == null) researchView = new CatalogResearchService.Dataset(this);
            return researchView;
        }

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

        public synchronized List<Film> researchFilms() {
            if (researchFilms == null) {
                List<Film> selected = new ArrayList<>(films.size());
                List<ObjectNode> exported = documents();
                for (int index = 0; index < films.size(); index++) {
                    Film original = films.get(index);
                    ObjectNode document = exported.get(index);
                    Film view = new Film(original.id(), document.path("titleCn").asText(), document.path("titleEn").asText(),
                            original.year(), document.path("category").asText(), null, document.path("seriesName").asText(),
                            strings(document, "genres"), strings(document, "directors"), strings(document, "actors"),
                            Math.max(document.path("doubanScore").asDouble(-1), Math.max(document.path("imdbScore").asDouble(-1),
                                    document.path("tmdbVoteAverage").asDouble(-1))), original.popularity(), original.resources(),
                            document.path("summary").asText(), document.path("aliases").asText(), strings(document, "regions"),
                            strings(document, "languages"), original.runtimeMinutes());
                    selected.add(original.equals(view) ? original : view);
                }
                researchFilms = List.copyOf(selected);
            }
            return researchFilms;
        }

        public synchronized Map<String, Film> researchFilmById() {
            if (researchFilmById == null) {
                Map<String, Film> ids = new HashMap<>();
                for (Film film : researchFilms()) ids.put(film.id(), film);
                researchFilmById = Map.copyOf(ids);
            }
            return researchFilmById;
        }

        public synchronized CatalogTextIndex researchText() {
            if (researchText == null) {
                boolean usable = films.stream().allMatch(film -> film.genres() != null && film.directors() != null && film.actors() != null);
                researchText = usable ? text().forCatalogView(researchFilms()) : new CatalogTextIndex(researchFilms());
            }
            return researchText;
        }
    }

    @Autowired
    public CatalogSnapshotService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this(jdbc, mapper, System::nanoTime);
    }

    CatalogSnapshotService(JdbcTemplate jdbc, ObjectMapper mapper, LongSupplier ticker) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.ticker = ticker;
    }

    public Snapshot current() {
        Snapshot observed = cached;
        if (observed != null && !invalidated && ticker.getAsLong() - checkedAt < CHECK_NANOS) return observed;
        synchronized (this) {
            long now = ticker.getAsLong();
            if (cached != null && !invalidated && now - checkedAt < CHECK_NANOS) return cached;
            if (lastFailure != null && !invalidated && now - attemptedAt < CHECK_NANOS) throw lastFailure;
            Snapshot previous = cached;
            Map<String, Entry> priorEntries = new HashMap<>();
            if (previous != null) for (Entry entry : previous.entries) priorEntries.put(entry.film().id(), entry);
            Map<String, Row> rows = new HashMap<>();
            try {
                List<Entry> entries = jdbc.query("SELECT m.id,m.title_cn,m.title_en,m.year,m.category,m.poster_url,m.season,m.tmdb_type,"
                        + "m.series_name,m.genres,m.directors,m.actors,m.summary,m.aliases,m.regions,m.languages,m.runtime,"
                        + "m.douban_score,m.imdb_score,m.tmdb_vote_average,"
                        + "COALESCE(m.tmdb_popularity,0)+COALESCE(m.popularity,0) heat,COALESCE(rc.cnt,0) resources "
                        + "FROM movie_metadata m LEFT JOIN (SELECT /*+ INDEX(resource_link idx_resource_link_active_movie_cover) */ movie_id,COUNT(*) cnt FROM resource_link "
                        + "WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL' GROUP BY movie_id) rc "
                        + "ON rc.movie_id=m.id WHERE m.status='ACTIVE' AND m.deleted_at IS NULL ORDER BY m.id", (result, index) -> {
                    Row raw = row(result);
                    Row prior = previous == null ? null : previous.rows.get(raw.id());
                    boolean unchanged = raw.equals(prior);
                    rows.put(raw.id(), unchanged ? prior : raw);
                    return unchanged ? priorEntries.get(raw.id()) : entry(raw);
                });
                if (cached == null || !cached.rows.equals(rows)) cached = new Snapshot(entries, rows);
                checkedAt = ticker.getAsLong();
                attemptedAt = checkedAt;
                lastFailure = null;
                invalidated = false;
                return cached;
            } catch (RuntimeException error) {
                attemptedAt = ticker.getAsLong();
                lastFailure = error;
                invalidated = false;
                throw error;
            }
        }
    }

    public synchronized void invalidate() {
        invalidated = true;
        if (cached != null) cached.keywords.invalidateAll();
    }

    public List<String> findMatchingIds(String keyword) {
        if (keyword == null || keyword.isBlank()) return List.of();
        Snapshot snapshot = currentOrPrevious();
        if (snapshot == null) return null;
        String lowered = keyword.toLowerCase(Locale.ROOT);
        return snapshot.keywords.getOrCompute(lowered, () -> snapshot.entries.stream()
                .filter(entry -> entry.searchText().contains(lowered)).map(entry -> entry.film().id()).toList());
    }

    public Map<String, List<String>> filterOptions(String category) {
        String key = category == null || category.isBlank() ? "" : category.trim();
        Snapshot snapshot = currentOrPrevious();
        if (snapshot == null) return null;
        return snapshot.filters.getOrDefault(key,
                Map.of("genres", List.of(), "regions", List.of(), "languages", List.of(), "years", List.of()));
    }

    public List<String> findSeriesIds(String seriesName) {
        if (seriesName == null || seriesName.isBlank()) return List.of();
        Snapshot snapshot = currentOrPrevious();
        if (snapshot == null) return null;
        return snapshot.seriesIdsByName.getOrDefault(seriesName.trim().toLowerCase(Locale.ROOT), List.of());
    }

    private Snapshot currentOrPrevious() {
        try { return current(); }
        catch (org.springframework.dao.DataAccessException error) { return cached; }
    }

    private Row row(ResultSet row) throws SQLException {
        return new Row(row.getString("id"), row.getString("title_cn"), row.getString("title_en"), (Integer) row.getObject("year"),
                row.getString("category"), row.getString("poster_url"), (Integer) row.getObject("season"), row.getString("tmdb_type"),
                row.getString("series_name"), row.getString("genres"), row.getString("directors"), row.getString("actors"),
                row.getString("summary"), row.getString("aliases"), row.getString("regions"), row.getString("languages"), row.getString("runtime"),
                number(row, "douban_score"), number(row, "imdb_score"), number(row, "tmdb_vote_average"), row.getDouble("heat"), row.getInt("resources"));
    }

    private static List<String> strings(JsonNode document, String field) {
        List<String> result = new ArrayList<>();
        for (JsonNode item : document.path(field)) if (item.isTextual()) result.add(item.asText());
        return List.copyOf(result);
    }

    private Entry entry(Row row) {
        Map<String, JsonNode> arrays = new HashMap<>();
        Map<String, List<String>> values = new HashMap<>();
        StringBuilder search = new StringBuilder(192);
        for (String raw : new String[]{row.titleCn(), row.titleEn(), row.directors(), row.actors(), row.genres(), row.regions(), row.aliases()}) {
            if (raw != null && !raw.isEmpty()) search.append(raw.toLowerCase(Locale.ROOT)).append('\0');
        }
        for (String field : List.of("genres", "directors", "actors", "regions", "languages")) {
            String raw = switch (field) {
                case "genres" -> row.genres();
                case "directors" -> row.directors();
                case "actors" -> row.actors();
                case "regions" -> row.regions();
                default -> row.languages();
            };
            try {
                JsonNode array = mapper.readTree(Objects.toString(raw, "[]"));
                if (array != null && array.isArray()) arrays.put(field, array);
            } catch (Exception error) {
                arrays.put(field, mapper.createArrayNode());
            }
            try {
                List<String> strings = raw == null ? List.of() : mapper.readValue(raw, STRING_LIST);
                values.put(field, strings == null ? List.of() : Collections.unmodifiableList(strings));
            } catch (Exception error) {
                values.put(field, List.of());
            }
        }
        Double douban = row.doubanScore(), imdb = row.imdbScore(), tmdb = row.tmdbVoteAverage();
        double rating = Math.max(Objects.requireNonNullElse(douban, 0D),
                Math.max(Objects.requireNonNullElse(imdb, 0D), Objects.requireNonNullElse(tmdb, 0D)));
        Film film = new Film(row.id(), row.titleCn(), row.titleEn(), row.year(), row.category(), row.posterUrl(), row.seriesName(),
                values.get("genres"), values.get("directors"), values.get("actors"), rating, row.heat(),
                row.resources(), row.summary(), row.aliases(), values.get("regions"),
                values.get("languages"), NaturalMovieQuery.runtimeMinutes(row.runtime()));
        return new Entry(film, row.season(), row.tmdbType(), douban, imdb, tmdb,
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
                    List<String> items = switch (field) {
                        case "genres" -> film.genres();
                        case "regions" -> film.regions();
                        default -> film.languages();
                    };
                    if (items != null) for (String value : items) {
                        if (value != null && !value.isBlank()) values.add(value);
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

    private static Map<String, List<String>> buildSeriesIndex(List<Entry> entries) {
        Map<String, List<String>> grouped = new HashMap<>();
        for (Entry entry : entries) {
            String seriesName = entry.film().seriesName();
            if (seriesName != null && !seriesName.isBlank()) {
                grouped.computeIfAbsent(seriesName.trim().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>(4))
                        .add(entry.film().id());
            }
        }
        Map<String, List<String>> frozen = new HashMap<>(Math.max(16, (int) (grouped.size() / 0.75f) + 1));
        grouped.forEach((key, ids) -> frozen.put(key, List.copyOf(ids)));
        return Collections.unmodifiableMap(frozen);
    }
}
