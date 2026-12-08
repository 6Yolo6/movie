package com.gying.movie.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gying.movie.entity.MovieMetadata;
import java.math.BigDecimal;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MovieCardDTO(String id, String titleCn, String titleEn, String category, String posterUrl,
                           Integer year, List<String> regions, List<String> genres, Integer popularity,
                           BigDecimal tmdbPopularity, BigDecimal doubanScore, BigDecimal imdbScore,
                           BigDecimal tmdbVoteAverage, String summary) {
    public static MovieCardDTO from(MovieMetadata movie, boolean includeSummary) {
        return new MovieCardDTO(movie.getId(), movie.getTitleCn(), movie.getTitleEn(), movie.getCategory(),
                movie.getPosterUrl(), movie.getYear(), movie.getRegions(), movie.getGenres(), movie.getPopularity(),
                movie.getTmdbPopularity(), movie.getDoubanScore(), movie.getImdbScore(), movie.getTmdbVoteAverage(),
                includeSummary ? movie.getSummary() : null);
    }
}
