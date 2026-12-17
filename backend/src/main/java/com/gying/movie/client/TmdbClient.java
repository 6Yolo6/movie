package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.TmdbListItem;
import com.gying.movie.dto.TmdbListPage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class TmdbClient {

    private static final String LANGUAGE = "zh-CN";
    private static final Map<String, String> LIST_ENDPOINTS = Map.of(
            "TRENDING_MOVIE_DAY", "/trending/movie/day",
            "TRENDING_TV_DAY", "/trending/tv/day",
            "POPULAR_MOVIE", "/movie/popular",
            "POPULAR_TV", "/tv/popular",
            "TOP_RATED_MOVIE", "/movie/top_rated",
            "TOP_RATED_TV", "/tv/top_rated",
            "UPCOMING_MOVIE", "/movie/upcoming"
    );

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final ResourceHubProperties properties;
    private final Object rateLimitLock = new Object();
    private long lastRequestNanos;
    private record EnglishMovieCache(JsonNode details, long validUntil) { }
    private final Map<Long, EnglishMovieCache> englishMovies = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Long, EnglishMovieCache> entry) { return size() > 64; }
            });

    @Autowired
    public TmdbClient(RestTemplateBuilder restTemplateBuilder, ObjectMapper objectMapper,
            ResourceHubProperties properties) {
        this(restTemplateBuilder.connectTimeout(Duration.ofSeconds(3))
                .readTimeout(Duration.ofSeconds(10)).build(), objectMapper, properties);
    }

    TmdbClient(RestTemplate restTemplate, ObjectMapper objectMapper, ResourceHubProperties properties) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public List<TmdbListItem> fetchList(String source, int page) {
        String normalizedSource = normalizeSource(source);
        return parseList(normalizedSource, fetchListJson(normalizedSource, page));
    }

    /** Automatic crawls require pagination evidence before treating an empty page as the end. */
    public TmdbListPage fetchListPage(String source, int page) {
        if (page < 1 || page > 500) throw new IllegalArgumentException("Invalid TMDB list page");
        String normalizedSource = normalizeSource(source);
        JsonNode root = fetchListJson(normalizedSource, page);
        if (root == null || !root.isObject() || !root.path("results").isArray()
                || !root.path("page").isIntegralNumber() || !root.path("page").canConvertToInt()
                || root.path("page").asInt() != page
                || !root.path("total_pages").isIntegralNumber() || !root.path("total_pages").canConvertToInt()
                || root.path("total_pages").asInt() < 0
                || !root.path("total_results").isIntegralNumber() || !root.path("total_results").canConvertToLong()
                || root.path("total_results").asLong() < 0) {
            throw new IllegalStateException("TMDB catalog pagination is invalid: " + normalizedSource);
        }
        int totalPages = root.path("total_pages").asInt();
        long totalResults = root.path("total_results").asLong();
        for (JsonNode item : root.path("results")) {
            if (!item.isObject() || !item.path("id").isIntegralNumber()
                    || !item.path("id").canConvertToLong() || item.path("id").asLong() <= 0) {
                throw new IllegalStateException("TMDB catalog item identity is invalid: " + normalizedSource);
            }
        }
        List<TmdbListItem> items = parseList(normalizedSource, root);
        if (items.size() != root.path("results").size()
                || (totalPages == 0) != (totalResults == 0)
                || (page <= totalPages && items.isEmpty())
                || (page > totalPages && !items.isEmpty())) {
            throw new IllegalStateException("TMDB catalog results contradict pagination: " + normalizedSource);
        }
        return new TmdbListPage(page, totalPages, totalResults, items);
    }

    private JsonNode fetchListJson(String normalizedSource, int page) {
        String endpoint = LIST_ENDPOINTS.get(normalizedSource);
        return getJson(endpoint, builder -> builder
                .queryParam("language", LANGUAGE)
                .queryParam("page", page)
                .queryParam("include_adult", false));
    }

    private List<TmdbListItem> parseList(String normalizedSource, JsonNode root) {
        List<TmdbListItem> items = new ArrayList<>();
        for (JsonNode node : root.path("results")) {
            long tmdbId = node.path("id").asLong(0L);
            String mediaType = mediaTypeForSource(normalizedSource, node.path("media_type").asText(null));
            if (tmdbId <= 0 || (!"movie".equals(mediaType) && !"tv".equals(mediaType))) {
                continue;
            }
            TmdbListItem item = new TmdbListItem();
            item.setTmdbId(tmdbId);
            item.setMediaType(mediaType);
            populateListFields(item, node, mediaType);
            items.add(item);
        }
        return items;
    }

    public JsonNode fetchDetails(String mediaType, long tmdbId) {
        if (!"movie".equals(mediaType) && !"tv".equals(mediaType)) {
            throw new IllegalArgumentException("Unsupported TMDB media type: " + mediaType);
        }
        return getJson("/" + mediaType + "/" + tmdbId, builder -> builder
                .queryParam("language", LANGUAGE)
                .queryParam("append_to_response", "credits,alternative_titles"));
    }

    /** One optional lookup by the existing movie ID. Do not run the crawler retry loop during selection. */
    public JsonNode fetchEnglishMovie(long tmdbId) {
        if (tmdbId <= 0) throw new IllegalArgumentException("Invalid TMDB movie identity");
        EnglishMovieCache cached = englishMovies.get(tmdbId);
        if (cached != null && System.nanoTime() < cached.validUntil()) {
            if (cached.details() == null) throw new IllegalStateException("TMDB English movie metadata is temporarily unavailable");
            return cached.details().deepCopy();
        }
        try {
            JsonNode details = getJson("/movie/" + tmdbId, builder -> builder.queryParam("language", "en-US"), 0);
            if (details == null || !details.isObject()) throw new IllegalStateException("TMDB English movie metadata is invalid");
            englishMovies.put(tmdbId, new EnglishMovieCache(details.deepCopy(), System.nanoTime() + Duration.ofMinutes(5).toNanos()));
            return details;
        } catch (RuntimeException unavailable) {
            englishMovies.put(tmdbId, new EnglishMovieCache(null, System.nanoTime() + Duration.ofSeconds(10).toNanos()));
            throw unavailable;
        }
    }

    /** TVmaze supplies IMDb/TVDB identities, never a TMDB ID or a title match. */
    public List<Long> findTvByExternalId(String externalId, String source) {
        if (externalId == null || !("imdb_id".equals(source) && externalId.matches("tt[0-9]{5,12}")
                || "tvdb_id".equals(source) && externalId.matches("[1-9][0-9]{0,11}"))) {
            throw new IllegalArgumentException("Invalid external TV identity");
        }
        JsonNode root = getJson("/find/" + externalId, builder -> builder
                .queryParam("external_source", source).queryParam("language", LANGUAGE));
        if (root == null || !root.isObject() || !root.path("tv_results").isArray()) {
            throw new IllegalStateException("TMDB external TV lookup is invalid");
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode show : root.path("tv_results")) {
            if (!show.path("id").isIntegralNumber() || !show.path("id").canConvertToLong()
                    || show.path("id").asLong() <= 0) {
                throw new IllegalStateException("TMDB external TV identity is invalid");
            }
            ids.add(show.path("id").asLong());
        }
        return ids.stream().distinct().toList();
    }

    public JsonNode fetchSeasonDetails(long tmdbId, int season) {
        if (tmdbId <= 0 || season < 1 || season > 99) throw new IllegalArgumentException("Invalid season identity");
        return getJson("/tv/" + tmdbId + "/season/" + season, builder -> builder.queryParam("language", LANGUAGE));
    }

    public JsonNode fetchCollection(long collectionId) {
        if (collectionId <= 0) throw new IllegalArgumentException("Invalid collection identity");
        return getJson("/collection/" + collectionId, builder -> builder.queryParam("language", LANGUAGE));
    }

    public List<TmdbListItem> searchMulti(String query, int maxResults) {
        return searchMulti(query, maxResults, false);
    }

    public List<TmdbListItem> searchMultiForSuggestion(String query, int maxResults) {
        return searchMulti(query, maxResults, true);
    }

    private List<TmdbListItem> searchMulti(String query, int maxResults, boolean interactive) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        JsonNode root = getJson("/search/multi", builder -> builder
                .queryParam("language", LANGUAGE)
                .queryParam("query", query.trim())
                .queryParam("page", 1)
                .queryParam("include_adult", false), interactive ? 0 : Math.min(Math.max(properties.getTmdb().getMaxRetries(), 0), 5));
        List<TmdbListItem> items = new ArrayList<>();
        int safeMax = Math.min(Math.max(maxResults <= 0 ? 5 : maxResults, 1), 20);
        for (JsonNode node : root.path("results")) {
            if (items.size() >= safeMax) {
                break;
            }
            String mediaType = node.path("media_type").asText(null);
            long tmdbId = node.path("id").asLong(0L);
            if (tmdbId <= 0 || (!"movie".equals(mediaType) && !"tv".equals(mediaType))) {
                continue;
            }
            TmdbListItem item = new TmdbListItem();
            item.setTmdbId(tmdbId);
            item.setMediaType(mediaType);
            populateListFields(item, node, mediaType);
            items.add(item);
        }
        return items;
    }

    public String normalizeSource(String source) {
        String normalized = source == null || source.isBlank()
                ? "TRENDING_MOVIE_DAY"
                : source.trim().toUpperCase(Locale.ROOT);
        if (!LIST_ENDPOINTS.containsKey(normalized)) {
            throw new IllegalArgumentException("Unsupported TMDB source: " + source);
        }
        return normalized;
    }

    private JsonNode getJson(String endpoint, QueryCustomizer customizer) {
        return getJson(endpoint, customizer, Math.min(Math.max(properties.getTmdb().getMaxRetries(), 0), 5));
    }

    private JsonNode getJson(String endpoint, QueryCustomizer customizer, int maxRetries) {
        requireApiKey();
        String baseUrl = properties.getTmdb().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("TMDB API base URL is not configured");
        }
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString(baseUrl.replaceAll("/+$", "") + endpoint)
                .queryParam("api_key", properties.getTmdb().getApiKey());
        customizer.customize(builder);
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            awaitRequestSlot();
            try {
                ResponseEntity<String> response = restTemplate.getForEntity(builder.toUriString(), String.class);
                return objectMapper.readTree(response.getBody());
            } catch (HttpStatusCodeException e) {
                int status = e.getStatusCode().value();
                if ((status == 429 || status >= 500) && attempt < maxRetries) {
                    sleep(retryDelayMillis(e.getResponseHeaders(), attempt));
                    continue;
                }
                throw new IllegalStateException(
                        "TMDB request failed with HTTP " + status + ": " + endpoint, e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    sleep(retryDelayMillis(null, attempt));
                    continue;
                }
                throw new IllegalStateException("TMDB request timed out or is unavailable: " + endpoint, e);
            } catch (RestClientException e) {
                throw new IllegalStateException("TMDB request failed: " + endpoint, e);
            } catch (Exception e) {
                throw new IllegalStateException("TMDB response parse failed: " + endpoint, e);
            }
        }
        throw new IllegalStateException("TMDB retry limit reached: " + endpoint);
    }

    private void awaitRequestSlot() {
        long intervalMs = Math.min(Math.max(properties.getTmdb().getRequestIntervalMs(), 0), 10000);
        if (intervalMs <= 0) {
            return;
        }
        synchronized (rateLimitLock) {
            long intervalNanos = Duration.ofMillis(intervalMs).toNanos();
            long remainingNanos = intervalNanos - (System.nanoTime() - lastRequestNanos);
            if (lastRequestNanos > 0 && remainingNanos > 0) {
                sleep(Math.max(Duration.ofNanos(remainingNanos).toMillis(), 1));
            }
            lastRequestNanos = System.nanoTime();
        }
    }

    private long retryDelayMillis(HttpHeaders headers, int attempt) {
        long fallback = Math.min(1000L * (1L << attempt), 10000L);
        String retryAfter = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (retryAfter == null || retryAfter.isBlank()) {
            return fallback;
        }
        try {
            return Math.min(Math.max(Long.parseLong(retryAfter.trim()) * 1000L, 0), 30000L);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private void sleep(long delayMillis) {
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("TMDB request interrupted", e);
        }
    }

    private void requireApiKey() {
        if (properties.getTmdb().getApiKey() == null || properties.getTmdb().getApiKey().isBlank()) {
            throw new IllegalStateException("TMDB API key is not configured");
        }
    }

    private String mediaTypeForSource(String source, String fallback) {
        if (source.contains("_MOVIE")) {
            return "movie";
        }
        if (source.contains("_TV")) {
            return "tv";
        }
        return fallback;
    }

    private void populateListFields(TmdbListItem item, JsonNode node, String mediaType) {
        item.setTitle("tv".equals(mediaType)
                ? node.path("name").asText(null)
                : node.path("title").asText(null));
        item.setOriginalTitle("tv".equals(mediaType)
                ? node.path("original_name").asText(null)
                : node.path("original_title").asText(null));
        item.setReleaseDate("tv".equals(mediaType)
                ? node.path("first_air_date").asText(null)
                : node.path("release_date").asText(null));
        item.setPopularity(node.path("popularity").isNumber()
                ? node.path("popularity").asDouble()
                : null);
    }

    @FunctionalInterface
    private interface QueryCustomizer {
        void customize(UriComponentsBuilder builder);
    }
}
