package com.gying.movie.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.MovieDetailDTO;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.CatalogSearchIndexService;
import com.gying.movie.utils.BoundedTtlCache;
import com.gying.movie.utils.PosterUrlUtils;
import com.gying.movie.service.impl.MonitoringService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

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

    @org.springframework.beans.factory.annotation.Value("${minio.url-prefix}")
    private String minioUrlPrefix;

    private final BoundedTtlCache<String, Page<MovieMetadata>> listCache = new BoundedTtlCache<>(Duration.ofSeconds(30), 512);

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
        int currentPage = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 60);
        String cacheKey = catalogSearchIndexService == null ? null : String.join("|",
                Integer.toString(currentPage),
                Integer.toString(pageSize),
                category == null ? "" : category,
                keyword == null ? "" : keyword,
                genre == null ? "" : genre,
                region == null ? "" : region,
                language == null ? "" : language,
                year == null ? "" : year.toString(),
                sort == null ? "" : sort);
        if (cacheKey != null) {
            Page<MovieMetadata> cached = listCache.get(cacheKey);
            if (cached != null) {
                if (keyword != null && !keyword.isBlank()) {
                    monitoringService.search(keyword, cached.getTotal(), request);
                }
                return cached;
            }
        }
        Page<MovieMetadata> pageParam = new Page<>(currentPage, pageSize);
        var query = movieService.lambdaQuery()
                .eq(MovieMetadata::getStatus, "ACTIVE")
                .eq(category != null && !category.isEmpty(), MovieMetadata::getCategory, category);

        if (keyword != null && !keyword.isEmpty()) {
            List<String> matchedIds = catalogSearchIndexService != null
                    ? catalogSearchIndexService.findMatchingIds(keyword)
                    : null;
            if (matchedIds != null && matchedIds.isEmpty()) {
                pageParam.setTotal(0);
                pageParam.setRecords(List.of());
                if (cacheKey != null) listCache.put(cacheKey, pageParam);
                if (!keyword.isBlank()) {
                    monitoringService.search(keyword, 0, request);
                }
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

        if ("featured".equalsIgnoreCase(sort) || "recent_hot".equalsIgnoreCase(sort)) {
            // Keep recently refreshed titles ahead of the archive, then rank by
            // site/TMDB heat and finally by the best available score.
            query.last("ORDER BY CASE WHEN COALESCE((SELECT MAX(rl.updated_at) FROM resource_link rl "
                    + "WHERE rl.movie_id = movie_metadata.id AND rl.status = 'ACTIVE' AND rl.deleted_at IS NULL "
                    + "AND COALESCE(rl.link_status, 'NORMAL') <> 'INVALID'), updated_at, created_at) "
                    + ">= DATE_SUB(NOW(), INTERVAL 30 DAY) THEN 0 ELSE 1 END, "
                    + "COALESCE(popularity, 0) DESC, COALESCE(tmdb_popularity, 0) DESC, "
                    + "GREATEST(COALESCE(douban_score, 0), COALESCE(imdb_score, 0), COALESCE(tmdb_vote_average, 0)) DESC, "
                    + "COALESCE((SELECT MAX(rl.updated_at) FROM resource_link rl WHERE rl.movie_id = movie_metadata.id "
                    + "AND rl.status = 'ACTIVE' AND rl.deleted_at IS NULL AND COALESCE(rl.link_status, 'NORMAL') <> 'INVALID'), "
                    + "updated_at, created_at) DESC, created_at DESC");
        } else if ("rating".equals(sort)) {
            query.orderByDesc(MovieMetadata::getDoubanScore)
                    .orderByDesc(MovieMetadata::getTmdbVoteAverage);
        } else if ("popular".equals(sort)) {
            query.orderByDesc(MovieMetadata::getPopularity);
        } else {
            query.orderByDesc(MovieMetadata::getCreatedAt);
        }

        Page<MovieMetadata> result = query.page(pageParam);
        result.getRecords().forEach(this::processMovieUrl);
        if (cacheKey != null) {
            listCache.put(cacheKey, result);
        }
        if (keyword != null && !keyword.isBlank()) {
            monitoringService.search(keyword, result.getTotal(), request);
        }
        return result;
    }

    @GetMapping("/series")
    public List<MovieMetadata> getSeriesList(@RequestParam String name) {
        if (name == null || name.isEmpty())
            return List.of();

        List<MovieMetadata> list = movieService.lambdaQuery()
                .eq(MovieMetadata::getSeriesName, name)
                .eq(MovieMetadata::getStatus, "ACTIVE")
                .isNull(MovieMetadata::getDeletedAt)
                .orderByAsc(MovieMetadata::getSeason)
                .list();
        list.forEach(this::processMovieUrl);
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
    public Map<String, List<String>> getFilterOptions(@RequestParam(required = false) String category) {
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
