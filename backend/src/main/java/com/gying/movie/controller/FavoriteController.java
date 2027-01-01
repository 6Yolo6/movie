package com.gying.movie.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.dto.MovieCardDTO;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.UserFavorite;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.mapper.UserFavoriteMapper;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IUserFavoriteService;
import com.gying.movie.service.IUserFavoriteService.FavoriteState;
import com.gying.movie.service.impl.MovieMergeAliasResolver;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.BoundedTtlCache;
import com.gying.movie.utils.PosterUrlUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/favorites")
public class FavoriteController {

    private final IUserFavoriteService favoriteService;
    private final IMovieMetadataService movieService;
    private final UserFavoriteMapper favoriteMapper;
    private final AuthHelper authHelper;
    private record Ranking(String period, int limit, boolean card) { }
    private final BoundedTtlCache<Ranking, List<Map<String, Object>>> rankings =
            new BoundedTtlCache<>(Duration.ofSeconds(60), 48);

    @Autowired(required = false)
    private MovieMergeAliasResolver mergeAliases;

    @Value("${minio.url-prefix}")
    private String minioUrlPrefix;

    public FavoriteController(IUserFavoriteService favoriteService,
                              IMovieMetadataService movieService,
                              UserFavoriteMapper favoriteMapper,
                              AuthHelper authHelper) {
        this.favoriteService = favoriteService;
        this.movieService = movieService;
        this.favoriteMapper = favoriteMapper;
        this.authHelper = authHelper;
    }

    private String canonicalId(String movieId) {
        if (mergeAliases != null) return mergeAliases.resolve(movieId);
        MovieMetadata movie = movieService.getById(movieId);
        return movie == null ? movieId : movie.getId();
    }

    @PostMapping("/toggle")
    public FavoriteState toggle(@RequestHeader("Authorization") String token,
                                @RequestParam String movieId,
                                @RequestParam(required = false) Boolean favorited) {
        AuthUser user = authHelper.requireUser(token);
        if (movieId == null || movieId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "movieId is required");
        }
        FavoriteState state = favoriteService.setFavorite(user.getId(), canonicalId(movieId), favorited);
        rankings.invalidateAll();
        return state;
    }

    /** One private lookup for a shelf or page, with no per-card requests. */
    @PostMapping("/selected")
    public List<String> selected(@RequestHeader(value = "Authorization", required = false) String token,
                                 @RequestBody List<String> movieIds) {
        AuthUser user = authHelper.requireUser(token);
        if (movieIds.size() > 100 || movieIds.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 64)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid movie selection");
        }
        if (movieIds.isEmpty()) return List.of();
        Map<String, String> canonical = new LinkedHashMap<>();
        for (String id : movieIds) {
            canonical.put(id, mergeAliases == null ? id : mergeAliases.resolve(id));
        }
        Set<String> saved = favoriteMapper.selectedMovieIds(user.getId(), new LinkedHashSet<>(canonical.values()));
        return canonical.keySet().stream().filter(id -> saved.contains(canonical.get(id))).toList();
    }

    @GetMapping("/check")
    public FavoriteState check(@RequestHeader("Authorization") String token, @RequestParam String movieId) {
        AuthUser user = authHelper.requireUser(token);
        Map<String, Number> counts = favoriteMapper.favoriteState(user.getId(), canonicalId(movieId));
        return new FavoriteState(counts.get("owned").longValue() > 0, counts.get("cnt").longValue());
    }

    @GetMapping("/count")
    public Map<String, Object> getCount(@RequestParam String movieId) {
        long count = favoriteService.count(new LambdaQueryWrapper<UserFavorite>()
                .eq(UserFavorite::getMovieId, canonicalId(movieId)));
        return Map.of("count", count);
    }

    private static boolean cardView(String view) {
        if ("card".equals(view)) return true;
        if ("full".equals(view)) return false;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown movie list view");
    }

    private Map<String, MovieMetadata> moviesById(List<String> movieIds, boolean card) {
        List<MovieMetadata> movies = card
                ? movieService.list(new LambdaQueryWrapper<MovieMetadata>().select(MovieMetadataMapper.CARD_COLUMNS)
                        .in(MovieMetadata::getId, movieIds))
                : movieService.listByIds(movieIds);
        return movies.stream().collect(Collectors.toMap(MovieMetadata::getId, Function.identity()));
    }

    private Object movieView(MovieMetadata movie, boolean card) {
        if (movie.getPosterUrl() != null) {
            movie.setPosterUrl(PosterUrlUtils.toPublicUrl(movie.getPosterUrl(), minioUrlPrefix));
        }
        return card ? MovieCardDTO.from(movie, false) : movie;
    }

    @GetMapping("/hot")
    public List<Map<String, Object>> hot(
            @RequestParam(defaultValue = "all") String period,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "full") String view) {
        String normalized = period.toLowerCase(Locale.ROOT);
        if (!Set.of("day", "week", "month").contains(normalized)) normalized = "all";
        Ranking key = new Ranking(normalized, Math.min(Math.max(limit, 1), 60), cardView(view));
        return rankings.getOrCompute(key, () -> loadFavorites(key));
    }

    private List<Map<String, Object>> loadFavorites(Ranking key) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime since = switch (key.period()) {
            case "day" -> now.minusDays(1);
            case "week" -> now.minusWeeks(1);
            case "month" -> now.minusMonths(1);
            default -> null;
        };
        List<Map<String, Object>> stats = since == null ? favoriteMapper.countByMovieAll(key.limit())
                : favoriteMapper.countByMovieSince(since.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), key.limit());
        if (stats.isEmpty()) return List.of();

        List<String> ids = stats.stream().map(row -> (String) row.get("movie_id")).toList();
        Map<String, MovieMetadata> movies = moviesById(ids, key.card());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> stat : stats) {
            MovieMetadata movie = movies.get(stat.get("movie_id"));
            if (movie != null) {
                result.add(Map.of("movie", movieView(movie, key.card()), "favoriteCount", stat.get("cnt")));
            }
        }
        return result;
    }

    public List<Map<String, Object>> tmdbHot(int limit) {
        return tmdbHot(limit, "full");
    }

    @GetMapping("/tmdb-hot")
    public List<Map<String, Object>> tmdbHot(@RequestParam(defaultValue = "30") int limit,
                                             @RequestParam(defaultValue = "full") String view) {
        Ranking key = new Ranking("tmdb", Math.min(Math.max(limit, 1), 60), cardView(view));
        return rankings.getOrCompute(key, () -> {
            var movies = movieService.list(new LambdaQueryWrapper<MovieMetadata>()
                    .select(key.card(), MovieMetadataMapper.CARD_COLUMNS)
                    .eq(MovieMetadata::getStatus, "ACTIVE")
                    .isNull(MovieMetadata::getDeletedAt)
                    .isNotNull(MovieMetadata::getTmdbPopularity)
                    .orderByDesc(MovieMetadata::getTmdbPopularity)
                    .orderByDesc(MovieMetadata::getTmdbLastSyncAt)
                    .orderByAsc(MovieMetadata::getId)
                    .last("LIMIT " + key.limit()));
            return movies.stream().map(movie -> Map.of("movie", movieView(movie, key.card()),
                    "favoriteCount", movie.getTmdbPopularity(), "rankSource", "TMDB")).toList();
        });
    }

    public Page<Map<String, Object>> mine(String token, int page, int size) {
        return mine(token, page, size, "full");
    }

    @GetMapping("/mine")
    public Page<Map<String, Object>> mine(
            @RequestHeader("Authorization") String token,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "full") String view) {
        AuthUser user = authHelper.requireUser(token);
        boolean card = cardView(view);
        Page<UserFavorite> favPage = new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 60));
        LambdaQueryWrapper<UserFavorite> wrapper = new LambdaQueryWrapper<UserFavorite>()
                .eq(UserFavorite::getUserId, user.getId())
                .orderByDesc(UserFavorite::getCreatedAt)
                .orderByDesc(UserFavorite::getId);
        Page<UserFavorite> paged = favoriteService.page(favPage, wrapper);
        Page<Map<String, Object>> result = new Page<>(paged.getCurrent(), paged.getSize(), paged.getTotal());
        if (paged.getRecords().isEmpty()) return result;

        List<String> movieIds = paged.getRecords().stream().map(UserFavorite::getMovieId).distinct().toList();
        Map<String, MovieMetadata> movies = moviesById(movieIds, card);
        // The private shelf only shows the save date. Full responses still include aggregate counts.
        Map<String, Long> counts = card ? Map.of() : favoriteMapper.countByMovieIds(movieIds).stream()
                .collect(Collectors.toMap(row -> (String) row.get("movie_id"), row -> ((Number) row.get("cnt")).longValue()));
        List<Map<String, Object>> records = new ArrayList<>();
        for (UserFavorite fav : paged.getRecords()) {
            MovieMetadata movie = movies.get(fav.getMovieId());
            if (movie == null) continue;
            Map<String, Object> item = new HashMap<>();
            item.put("movie", movieView(movie, card));
            if (!card) item.put("favoriteCount", counts.getOrDefault(fav.getMovieId(), 0L));
            item.put("favoritedAt", fav.getCreatedAt());
            records.add(item);
        }
        result.setRecords(records);
        return result;
    }
}
