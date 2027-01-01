package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.dto.MovieCardDTO;
import com.gying.movie.dto.MovieHomeDTO;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.utils.BackgroundRefreshExecutor;
import com.gying.movie.utils.BoundedTtlCache;
import com.gying.movie.utils.JsonStringListParser;
import com.gying.movie.utils.PosterUrlUtils;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class MovieHomeService {
    private final MovieMetadataMapper movies;
    private final ObjectMapper mapper;
    private final String posterPrefix;
    private final BoundedTtlCache<String, MovieHomeDTO> cache = new BoundedTtlCache<>(Duration.ofSeconds(30), 1);

    public MovieHomeService(MovieMetadataMapper movies, ObjectMapper mapper, @Value("${minio.url-prefix}") String posterPrefix) {
        this.movies = movies;
        this.mapper = mapper;
        this.posterPrefix = posterPrefix;
    }

    public MovieHomeDTO home() {
        return cache.getOrComputeAsyncRefresh("home", Duration.ofMinutes(2), this::loadHome, BackgroundRefreshExecutor.shared());
    }

    /** A direct category visit should never pay for building the whole home page. */
    public Page<MovieCardDTO> cachedShelf(String category) {
        MovieHomeDTO snapshot = cache.peekFresh("home");
        if (snapshot == null || category == null) return null;
        return switch (category) {
            case "mv" -> snapshot.mv();
            case "tv" -> snapshot.tv();
            case "ac" -> snapshot.ac();
            default -> null;
        };
    }

    private MovieHomeDTO loadHome() {
        List<Map<String, Object>> rows = movies.selectHomeCards();
        List<Map<String, Object>> recent = rows.stream().filter(row -> number(row, "overall_rank") <= 8)
                .sorted(Comparator.comparingLong(row -> number(row, "overall_rank"))).toList();
        Page<MovieCardDTO> recentHot = page(recent, 8, recent.isEmpty() ? 0 : number(recent.get(0), "overall_total"), true);
        return new MovieHomeDTO(recentHot, category(rows, "mv"), category(rows, "tv"), category(rows, "ac"));
    }

    private Page<MovieCardDTO> category(List<Map<String, Object>> rows, String category) {
        List<Map<String, Object>> selected = rows.stream().filter(row -> category.equals(row.get("category_group")) && number(row, "category_rank") <= 30)
                .sorted(Comparator.comparingLong(row -> number(row, "category_rank"))).toList();
        return page(selected, 30, selected.isEmpty() ? 0 : number(selected.get(0), "category_total"), false);
    }

    private Page<MovieCardDTO> page(List<Map<String, Object>> rows, int size, long total, boolean summary) {
        Page<MovieCardDTO> result = new Page<>(1, size, total);
        result.setRecords(rows.stream().map(row -> new MovieCardDTO((String) row.get("id"), (String) row.get("title_cn"),
                (String) row.get("title_en"), (String) row.get("category"),
                PosterUrlUtils.toPublicUrl((String) row.get("poster_url"), posterPrefix),
                row.get("year") == null ? null : ((Number) row.get("year")).intValue(), list(row.get("regions")), list(row.get("genres")),
                row.get("popularity") == null ? null : ((Number) row.get("popularity")).intValue(),
                decimal(row.get("tmdb_popularity")), decimal(row.get("douban_score")), decimal(row.get("imdb_score")),
                decimal(row.get("tmdb_vote_average")), summary ? (String) row.get("summary") : null)).toList());
        return result;
    }

    private static long number(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }
    private static BigDecimal decimal(Object value) { return value == null ? null : new BigDecimal(value.toString()); }

    private List<String> list(Object value) {
        if (value == null) return null;
        try { return JsonStringListParser.parseStrict(value.toString(), mapper, true); }
        catch (java.io.IOException error) { throw new IllegalStateException("Invalid catalog array", error); }
    }
}
