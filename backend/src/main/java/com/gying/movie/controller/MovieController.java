package com.gying.movie.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.MovieDetailDTO;
import com.gying.movie.dto.MovieCardDTO;
import com.gying.movie.dto.MovieHomeDTO;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.CatalogSearchIndexService;
import com.gying.movie.utils.BackgroundRefreshExecutor;
import com.gying.movie.utils.BoundedTtlCache;
import com.gying.movie.utils.PosterUrlUtils;
import com.gying.movie.service.impl.MonitoringService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/movies")
public class MovieController {

    @Autowired
    private IMovieMetadataService movieService;

    @Autowired
    private IResourceLinkService resourceService;

    @Autowired
    private MonitoringService monitoringService;

    @Autowired(required = false)
    private CatalogSearchIndexService catalogSearchIndexService;
    @Autowired
    private com.gying.movie.service.impl.MovieHomeService movieHomeService;

    @org.springframework.beans.factory.annotation.Value("${minio.url-prefix}")
    private String minioUrlPrefix;

    private enum ListView { FULL, CARD }
    private record ListKey(int page, int size, String category, String keyword, String genre,
                           String region, String language, Integer year, String sort, ListView view) { }
    static final String HOME_CACHE_CONTROL = "public, max-age=30, stale-while-revalidate=60";
    static final String FILTERS_CACHE_CONTROL = "public, max-age=60, stale-while-revalidate=120";
    private static final Duration LIST_CACHE_MAX_STALE = Duration.ofMinutes(2);
    private static final Duration SERIES_CACHE_MAX_STALE = Duration.ofMinutes(2);
    private final BoundedTtlCache<ListKey, Page<?>> listCache = new BoundedTtlCache<>(Duration.ofSeconds(30), 512);
    private record SeriesKey(String name, boolean seasonsOnly) { }
    private final BoundedTtlCache<SeriesKey, List<MovieMetadata>> seriesCache = new BoundedTtlCache<>(Duration.ofSeconds(30), 256);

    private void processMovieUrl(MovieMetadata movie) {
        if (movie != null && movie.getPosterUrl() != null) {
            movie.setPosterUrl(PosterUrlUtils.toPublicUrl(movie.getPosterUrl(), minioUrlPrefix));
        }
    }

    @GetMapping("/hot-searches")
    public List<Map<String, Object>> getHotSearches(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "10") int limit) {
        return monitoringService.hotKeywords(days, limit);
    }

    @GetMapping("/list")
    public Page<?> movieList(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String genre,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "full") String view,
            HttpServletRequest request) {
        if (!List.of("full", "card").contains(view)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown movie list view");
        }
        return movieList(page, size, category, keyword, genre, region, language, year, sort,
                "card".equals(view) ? ListView.CARD : ListView.FULL, request);
    }

    @GetMapping("/home")
    public MovieHomeDTO home(HttpServletRequest request, HttpServletResponse response) {
        MovieHomeDTO dto = movieHomeService.home();
        if (response != null) {
            response.setHeader("Cache-Control", HOME_CACHE_CONTROL);
        }
        return dto;
    }

    private Page<MovieCardDTO> cards(Page<MovieMetadata> source, boolean includeSummary) {
        Page<MovieCardDTO> result = new Page<>(source.getCurrent(), source.getSize(), source.getTotal());
        result.setRecords(source.getRecords().stream().map(movie -> MovieCardDTO.from(movie, includeSummary)).toList());
        return result;
    }

    public Page<MovieMetadata> getMovieList(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String genre,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) String sort,
            HttpServletRequest request) {
        @SuppressWarnings("unchecked")
        Page<MovieMetadata> result = (Page<MovieMetadata>) movieList(
                page, size, category, keyword, genre, region, language, year, sort, ListView.FULL, request);
        return result;
    }

    private Page<?> movieList(int page, int size, String category, String keyword, String genre,
                              String region, String language, Integer year, String sort, ListView view,
                              HttpServletRequest request) {
        int currentPage = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 60);
        // Only the first unfiltered featured page matches the home shelf's order and fields.
        if (view == ListView.CARD && currentPage == 1 && pageSize == 30 && movieHomeService != null
                && ("featured".equalsIgnoreCase(sort) || "recent_hot".equalsIgnoreCase(sort))
                && !StringUtils.hasLength(keyword) && !StringUtils.hasLength(genre) && !StringUtils.hasLength(region)
                && !StringUtils.hasLength(language) && year == null) {
            Page<MovieCardDTO> shelf = movieHomeService.cachedShelf(category);
            if (shelf != null) return shelf;
        }
        ListKey cacheKey = catalogSearchIndexService == null ? null : new ListKey(currentPage, pageSize,
                category, keyword, genre, region, language, year, sort, view);
        Page<?> result = cacheKey != null
                ? listCache.getOrComputeAsyncRefresh(cacheKey, LIST_CACHE_MAX_STALE, () -> loadMovieListView(
                        currentPage, pageSize, category, keyword, genre, region, language, year, sort, view),
                        BackgroundRefreshExecutor.shared())
                : loadMovieListView(currentPage, pageSize, category, keyword, genre, region, language, year, sort, view);
        if (keyword != null && !keyword.isBlank()) {
            monitoringService.search(keyword, result.getTotal(), request);
        }
        return result;
    }

    private Page<?> loadMovieListView(int currentPage, int pageSize, String category, String keyword,
                                      String genre, String region, String language, Integer year,
                                      String sort, ListView view) {
        Page<MovieMetadata> result = loadMovieList(currentPage, pageSize, category, keyword, genre, region,
                language, year, sort, view);
        return view == ListView.CARD ? cards(result, false) : result;
    }

    private Page<MovieMetadata> loadMovieList(int currentPage, int pageSize, String category, String keyword,
                                              String genre, String region, String language, Integer year,
                                              String sort, ListView view) {
        Page<MovieMetadata> pageParam = new Page<>(currentPage, pageSize);
        var query = movieService.lambdaQuery()
                .eq(MovieMetadata::getStatus, "ACTIVE")
                .eq(category != null && !category.isEmpty(), MovieMetadata::getCategory, category);
        query.select(view == ListView.CARD, MovieMetadataMapper.CARD_COLUMNS);

        if (keyword != null && !keyword.isEmpty()) {
            List<String> matchedIds = catalogSearchIndexService != null
                    ? catalogSearchIndexService.findMatchingIds(keyword)
                    : null;
            if (matchedIds != null && matchedIds.isEmpty()) {
                pageParam.setTotal(0);
                pageParam.setRecords(List.of());
                return pageParam;
            }
            if (matchedIds != null && matchedIds.size() <= 500) {
                query.in(MovieMetadata::getId, matchedIds);
            } else {
                query.and(w -> w
                        .like(MovieMetadata::getTitleCn, keyword)
                        .or()
                        .like(MovieMetadata::getTitleEn, keyword)
                        .or()
                        .like(MovieMetadata::getDirectors, keyword)
                        .or()
                        .like(MovieMetadata::getActors, keyword)
                        .or()
                        .like(MovieMetadata::getGenres, keyword)
                        .or()
                        .like(MovieMetadata::getRegions, keyword)
                        .or()
                        .like(MovieMetadata::getAliases, keyword));
            }
        }

        query.like(genre != null && !genre.isEmpty(), MovieMetadata::getGenres, genre)
                .like(region != null && !region.isEmpty(), MovieMetadata::getRegions, region)
                .like(language != null && !language.isEmpty(), MovieMetadata::getLanguages, language)
                .eq(year != null, MovieMetadata::getYear, year);

        // Only fixed expressions can reach ORDER BY. Always break ties before pagination.
        String mode = sort == null ? "" : sort.toLowerCase(java.util.Locale.ROOT);
        Page<MovieMetadata> result;
        switch (mode) {
            case "featured", "recent_hot" -> {
                query.last("ORDER BY " + MovieMetadataMapper.FEATURED_ORDER);
                result = movieService.getFeaturedPage(pageParam, query.getWrapper());
            }
            case "updated", "disk", "magnet" -> {
                String key = switch (mode) {
                    case "disk" -> "COALESCE(link_stats.disk_count, 0)";
                    case "magnet" -> "COALESCE(link_stats.magnet_count, 0)";
                    default -> "COALESCE(link_stats.last_update, updated_at, created_at)";
                };
                query.last("ORDER BY " + key + " DESC, created_at DESC, movie_metadata.id ASC");
                result = movieService.getResourceRankedPage(pageParam, query.getWrapper());
            }
            default -> {
                String prefix = switch (mode) {
                    case "release" -> MovieMetadataMapper.RELEASE_ORDER + ", ";
                    case "popular" -> "GREATEST(COALESCE(popularity, 0), COALESCE(tmdb_popularity, 0)) DESC, ";
                    case "rating" -> "douban_score DESC, tmdb_vote_average DESC, ";
                    case "imdb" -> "imdb_score DESC, ";
                    default -> "";
                };
                query.last("ORDER BY " + prefix + "created_at DESC, movie_metadata.id ASC");
                result = query.page(pageParam);
            }
        }
        result.getRecords().forEach(this::processMovieUrl);
        return result;
    }

    public record Season(String id, Integer season, String titleCn, String titleEn) { }

    @GetMapping("/series")
    public List<?> seriesView(@RequestParam String name, @RequestParam(defaultValue = "full") String view) {
        if (!"seasons".equals(view)) return getSeriesList(name);
        return series(new SeriesKey(name, true)).stream()
                .map(movie -> new Season(movie.getId(), movie.getSeason(), movie.getTitleCn(), movie.getTitleEn()))
                .toList();
    }

    public List<MovieMetadata> getSeriesList(String name) {
        return series(new SeriesKey(name, false));
    }

    private List<MovieMetadata> series(SeriesKey key) {
        if (!StringUtils.hasLength(key.name())) return List.of();
        if (catalogSearchIndexService == null) return loadSeriesList(key);
        return seriesCache.getOrComputeAsyncRefresh(key, SERIES_CACHE_MAX_STALE,
                () -> loadSeriesList(key), BackgroundRefreshExecutor.shared());
    }

    @Scheduled(fixedDelay = 300_000L, initialDelay = 300_000L)
    void purgeExpiredCaches() {
        listCache.purgeExpired(LIST_CACHE_MAX_STALE);
        seriesCache.purgeExpired(SERIES_CACHE_MAX_STALE);
    }

    private List<MovieMetadata> loadSeriesList(SeriesKey key) {
        String name = key.name();
        var query = movieService.lambdaQuery()
                .select(key.seasonsOnly(), MovieMetadata::getId, MovieMetadata::getSeason,
                        MovieMetadata::getTitleCn, MovieMetadata::getTitleEn)
                .eq(MovieMetadata::getSeriesName, name)
                .eq(MovieMetadata::getStatus, "ACTIVE")
                .isNull(MovieMetadata::getDeletedAt)
                .orderByAsc(MovieMetadata::getSeason, MovieMetadata::getId);
        if (catalogSearchIndexService != null) {
            List<String> candidateIds = catalogSearchIndexService.findSeriesIds(name);
            if (candidateIds != null && candidateIds.isEmpty()) {
                return List.of();
            }
            if (candidateIds != null && candidateIds.size() <= 500) {
                query.in(MovieMetadata::getId, candidateIds);
            }
        }
        List<MovieMetadata> list = query.list();
        if (!key.seasonsOnly()) list.forEach(this::processMovieUrl);
        return list;
    }

    @GetMapping("/{id}")
    public MovieDetailDTO getMovieDetail(@PathVariable String id, HttpServletRequest request) {
        MovieMetadata movie = movieService.getById(id);
        if (movie == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        }
        processMovieUrl(movie);

        List<ResourceLink> links = resourceService.getResourcesByMovieId(movie.getId());

        MovieDetailDTO dto = new MovieDetailDTO();
        dto.setMovie(movie);
        dto.setResources(links);
        monitoringService.resourceOperation(movie.getId(), null, "VIEW", null, "SUCCESS", null, request);

        return dto;
    }

    @GetMapping("/filters")
    public Map<String, List<String>> getFilterOptions(
            @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "false") boolean compact,
            HttpServletResponse response) {
        if (response != null) response.setHeader("Cache-Control", FILTERS_CACHE_CONTROL);
        var options = loadFilterOptions(category);
        if (!compact) return options;
        String currentYear = Integer.toString(java.time.Year.now().getValue());
        Map<String, List<String>> common = new HashMap<>();
        options.forEach((key, items) -> {
            // Mixed imports can otherwise spend most of the first line on long English aliases.
            // Stable ordering preserves the category frequency within each group.
            var ranked = "years".equals(key)
                    ? items.stream().filter(year -> year.compareTo(currentYear) <= 0)
                    : items.stream().sorted(Comparator.comparing(item -> item.codePoints()
                            .noneMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)));
            common.put(key, ranked.limit(20).toList());
        });
        return common;
    }

    private Map<String, List<String>> loadFilterOptions(String category) {
        if (catalogSearchIndexService != null) {
            Map<String, List<String>> cached = catalogSearchIndexService.filterOptions(category);
            if (cached != null) return cached;
        }
        Map<String, List<String>> result = new HashMap<>();
        result.put("genres", movieService.getDistinctStrings("genres", category));
        result.put("regions", movieService.getDistinctStrings("regions", category));
        result.put("languages", movieService.getDistinctStrings("languages", category));
        result.put("years", movieService.getDistinctYears(category));
        return result;
    }
}
