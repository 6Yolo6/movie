package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gying.movie.dto.MovieSearchCandidate;
import java.util.List;
import org.junit.jupiter.api.Test;

class MovieSearchCandidateUtilsTest {

    @Test
    void formatsTypedFullTitleSuggestionsAndDeduplicatesSources() {
        MovieSearchCandidate local = candidate(1L, "movie", "福尔摩斯小姐3", 2026, 80);
        MovieSearchCandidate mrHolmes = candidate(2L, "movie", "福尔摩斯先生", 2015, 130);
        MovieSearchCandidate duplicateMrHolmes = candidate(2L, "movie", "福尔摩斯先生", 2015, 90);
        MovieSearchCandidate holmes = candidate(3L, "movie", "福尔摩斯", 1992, 160);
        MovieSearchCandidate elementary = candidate(4L, "tv", "福尔摩斯：基本演绎法", 2012, 130);

        List<MovieSearchCandidate> merged = MovieSearchCandidateUtils.merge(
                List.of(local),
                List.of(mrHolmes, duplicateMrHolmes, holmes, elementary),
                8);

        assertEquals(4, merged.size());
        String reply = MovieSearchCandidateUtils.formatReply("福尔摩斯", merged);
        assertTrue(reply.contains("电影 福尔摩斯先生 (2015)"));
        assertTrue(reply.contains("电影 福尔摩斯 (1992)"));
        assertTrue(reply.contains("剧集 福尔摩斯：基本演绎法 (2012)"));
        assertTrue(reply.contains("直接回复序号即可，例如：1"));
        assertEquals("福尔摩斯先生", MovieSearchCandidateUtils.selectionTitle(merged, 2));
        assertNull(MovieSearchCandidateUtils.selectionTitle(merged, 5));
    }

    @Test
    void balancesGyingWithFallbackCandidates() {
        List<MovieSearchCandidate> gying = java.util.stream.IntStream.range(0, 8)
                .mapToObj(index -> sourcedCandidate(
                        "GYING", "GYING " + index, 2020 + index, 200 - index))
                .toList();
        List<MovieSearchCandidate> fallback = java.util.stream.IntStream.range(0, 8)
                .mapToObj(index -> sourcedCandidate(
                        "TMDB", "TMDB " + index, 2020 + index, 180 - index))
                .toList();

        List<MovieSearchCandidate> merged = MovieSearchCandidateUtils.mergeBalanced(
                gying, fallback, 10, 4);

        assertEquals(10, merged.size());
        assertEquals(4, merged.stream().filter(item -> "GYING".equals(item.getSource())).count());
        assertEquals("GYING", merged.get(0).getSource());
        assertEquals("TMDB", merged.get(1).getSource());
    }

    @Test
    void retainsKnownSeasonsAfterGyingOverridesLocalDuplicatesAndFallbackCannotFillItsQuota() {
        List<MovieSearchCandidate> gying = List.of(
                sourcedCandidate("GYING", "指环王", 1978, 200),
                sourcedCandidate("GYING", "指环王1：护戒使者", 2001, 199),
                sourcedCandidate("GYING", "指环王2：双塔奇兵", 2002, 198),
                sourcedCandidate("GYING", "指环王3：王者无敌", 2003, 197),
                seasonCandidate("GYING", "指环王：力量之戒 第一季", 2022, 100),
                seasonCandidate("GYING", "指环王：力量之戒 第二季", 2024, 99),
                seasonCandidate("GYING", "指环王：力量之戒 第三季", 2026, 98));
        var fallback = new java.util.ArrayList<MovieSearchCandidate>();
        for (MovieSearchCandidate item : gying) {
            fallback.add(new MovieSearchCandidate(item.getTmdbId(), item.getMediaType(), item.getTitle(),
                    null, item.getYear(), 300, "LOCAL", item.getMediaType(), item.getTitle(), "local-" + item.getYear()));
        }
        fallback.add(sourcedCandidate("TMDB", "指环王动画版", 1978, 180));
        fallback.add(sourcedCandidate("TMDB", "指环王：猎捕咕噜", 2027, 179));

        List<MovieSearchCandidate> merged = MovieSearchCandidateUtils.mergeBalanced(gying, fallback, 10, 4);

        assertEquals(9, merged.size());
        assertEquals(7, merged.stream().filter(item -> "GYING".equals(item.getSource())).count());
        assertEquals(3, merged.stream().filter(item -> "tv".equals(item.getMediaType())).count());
        assertEquals(List.of("指环王：力量之戒 第一季", "指环王：力量之戒 第二季", "指环王：力量之戒 第三季"),
                merged.stream().filter(item -> "tv".equals(item.getMediaType())).map(MovieSearchCandidate::getTitle).toList());
        assertTrue(merged.stream().noneMatch(item -> "LOCAL".equals(item.getSource())));
        assertEquals("GYING", merged.get(0).getSource());
        assertEquals("TMDB", merged.get(1).getSource());
        assertTrue(MovieSearchCandidateUtils.formatReply("指环王", merged).contains("剧集 指环王：力量之戒 第三季 (2026)"));
    }

    @Test
    void fillsUnusedFallbackBudgetWithoutExceedingOverallLimit() {
        List<MovieSearchCandidate> gying = java.util.stream.IntStream.range(0, 8)
                .mapToObj(index -> sourcedCandidate("GYING", "GYING " + index, 2020 + index, 200 - index)).toList();
        List<MovieSearchCandidate> merged = MovieSearchCandidateUtils.mergeBalanced(gying,
                List.of(sourcedCandidate("TMDB", "独立电影", 2026, 180)), 5, 2);
        assertEquals(5, merged.size());
        assertEquals(4, merged.stream().filter(item -> "GYING".equals(item.getSource())).count());
        assertEquals(1, merged.stream().filter(item -> "TMDB".equals(item.getSource())).count());
    }

    @Test
    void explicitZeroGyingQuotaDoesNotBackfillDisabledSource() {
        List<MovieSearchCandidate> merged = MovieSearchCandidateUtils.mergeBalanced(
                List.of(sourcedCandidate("GYING", "指环王", 1978, 200)),
                List.of(sourcedCandidate("TMDB", "指环王动画版", 1978, 100)), 10, 0);
        assertEquals(1, merged.size());
        assertEquals("TMDB", merged.get(0).getSource());
    }

    private MovieSearchCandidate seasonCandidate(String source, String title, Integer year, int score) {
        return new MovieSearchCandidate(84773L, "tv", title, null, year, score,
                source, "tv", title, null);
    }

    private MovieSearchCandidate candidate(Long id, String type, String title, Integer year, int score) {
        return new MovieSearchCandidate(id, type, title, null, year, score);
    }

    private MovieSearchCandidate sourcedCandidate(String source, String title, Integer year, int score) {
        return new MovieSearchCandidate(null, "movie", title, null, year, score,
                source, "movie", title, null);
    }
}
