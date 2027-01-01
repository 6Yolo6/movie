package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SeasonSearchUtilsTest {

    @Test
    void parsesChineseSeasonAndBuildsApiFriendlyVariants() {
        SeasonSearchUtils.SeasonQuery query = SeasonSearchUtils.parse("密室大逃脱第七季");

        assertEquals("密室大逃脱", query.baseTitle());
        assertEquals(7, query.season());
        assertEquals(
                List.of("密室大逃脱第七季", "密室大逃脱 第7季", "密室大逃脱7", "密室大逃脱 S07"),
                SeasonSearchUtils.searchVariants("密室大逃脱", "密室大逃脱第七季"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Cars 2", "AVENGERS 5", "Enola Holmes 3", "Ocean's 8"})
    void sequelNumbersAfterAnEnglishWordStayInTheFilmTitle(String title) {
        assertNull(SeasonSearchUtils.parse(title));
        assertEquals(title, SeasonSearchUtils.baseTitle(title));
        assertFalse(SeasonSearchUtils.hasSeasonMarker(title + " 1080p"));
        int number = Integer.parseInt(title.substring(title.lastIndexOf(' ') + 1));
        assertFalse(SeasonSearchUtils.coversSeason(title, number));
        assertFalse(Pattern.compile(SeasonSearchUtils.subdirectoryPattern(number)).matcher(title).find());
    }

    @ParameterizedTest
    @CsvSource({"Friends S02, Friends", "Friends s 2, Friends", "FriendsS02, Friends", "Friends Season 2, Friends",
            "FriendsSeason 2, Friends", "权力的游戏S2, 权力的游戏", "星桥 S 02, 星桥"})
    void acceptsExplicitSecondSeasonMarkers(String title, String base) {
        assertEquals(new SeasonSearchUtils.SeasonQuery(base, 2), SeasonSearchUtils.parse(title));
        assertTrue(SeasonSearchUtils.hasSeasonMarker(title));
        assertTrue(SeasonSearchUtils.coversSeason(title, 2));
        assertTrue(Pattern.compile(SeasonSearchUtils.subdirectoryPattern(2)).matcher(title).find());
    }

    @Test
    void matchesOnlyRequestedSeasonOrContainingRange() {
        assertTrue(SeasonSearchUtils.matchesRequestedSeason(
                "密室大逃脱 第7季 2025 1080P",
                "密室大逃脱第七季"));
        assertTrue(SeasonSearchUtils.matchesRequestedSeason(
                "密室大逃脱 1-7季合集",
                "密室大逃脱第七季"));
        assertFalse(SeasonSearchUtils.matchesRequestedSeason(
                "密室大逃脱 第6季 2024",
                "密室大逃脱第七季"));
        assertTrue(SeasonSearchUtils.hasSeasonMarker("密室大逃脱 全7季"));
        assertTrue(SeasonSearchUtils.hasSeasonMarker("密室大逃脱 第二季"));
        assertFalse(SeasonSearchUtils.hasSeasonMarker("达顿牧场 9集全"));
    }

    @Test
    void detectsCoverageAndBuildsNestedSeasonDirectoryPattern() {
        assertEquals(
                "\u83dc\u9e1f\u8001\u8b66 \u7b2c1\u5b63",
                SeasonSearchUtils.seasonQualifiedTitle("\u83dc\u9e1f\u8001\u8b66", 1));
        assertTrue(SeasonSearchUtils.coversSeason("\u83dc\u9e1f\u8001\u8b66 \u51681-7\u5b63", 1));
        assertTrue(SeasonSearchUtils.coversSeason("The Rookie Season 1", 1));
        assertFalse(SeasonSearchUtils.coversSeason("\u83dc\u9e1f\u8001\u8b66 \u7b2c\u4e03\u5b63", 1));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason("S01\u30102018\u3011", 1));
        assertFalse(SeasonSearchUtils.explicitlyMatchesSeason("S08\u30102026\u3011", 1));
        assertTrue(SeasonSearchUtils.hasSeasonCollection("\u7b2c\u516b\u5b63 \u96441-7\u5b63"));
        assertTrue(SeasonSearchUtils.isCollectionResource("\u6743\u529b\u7684\u6e38\u620f 1-8\u5b63\u5408\u96c6"));
        assertTrue(SeasonSearchUtils.isCollectionResource("\u6743\u529b\u7684\u6e38\u620f \u5168\u96c6"));
        assertFalse(SeasonSearchUtils.isCollectionResource("\u6743\u529b\u7684\u6e38\u620f \u7b2c1\u5b63"));
        assertTrue(SeasonSearchUtils.canUseRootForFirstSeason("鬼灭之刃 更至63集 4K合集 最新"));
        assertFalse(SeasonSearchUtils.canUseRootForFirstSeason("鬼灭之刃 第二季 全11集"));

        Pattern pattern = Pattern.compile(SeasonSearchUtils.subdirectoryPattern(1));
        assertTrue(pattern.matcher("S01\u30102018\u3011").find());
        assertTrue(pattern.matcher("Season 1").find());
        assertTrue(pattern.matcher("\u7b2c\u4e00\u5b63").find());
        assertFalse(pattern.matcher("S07\u30102025\u3011").find());
    }

    @Test
    void matchesTitleAnchoredNumericSeasonDirectoriesWithoutTreatingMetadataAsSeason() {
        assertTrue(SeasonSearchUtils.matchesSeasonDirectory("wW问@@X心2", "问心", 2));
        assertTrue(SeasonSearchUtils.matchesSeasonDirectory("问心 第2季", "问心", 2));
        assertTrue(SeasonSearchUtils.matchesSeasonDirectory("S02", "问心", 2));
        assertTrue(SeasonSearchUtils.matchesSeasonDirectory("wW问@@X心2", "问心2", 2));

        assertFalse(SeasonSearchUtils.matchesSeasonDirectory("问心2023", "问心", 2));
        assertFalse(SeasonSearchUtils.matchesSeasonDirectory("问心2160P", "问心", 2));
        assertFalse(SeasonSearchUtils.matchesSeasonDirectory("问心12集", "问心", 2));
        assertFalse(SeasonSearchUtils.matchesSeasonDirectory("2", "问心", 2));
    }

    @Test
    void distinguishesTheSeasonMarkerFromResolutionAndReadsExplicitEpisodeSeasons() {
        assertFalse(SeasonSearchUtils.hasSeasonMarker("Y 月光骑S 4K"));
        assertFalse(SeasonSearchUtils.explicitlyMatchesSeason("Y 月光骑S 4K", 4));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason("Moon.Knight.S01E02.2160p.mkv", 1));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason("Show S04 4K", 4));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason("Season 4 2160p", 4));
        assertEquals(1, SeasonSearchUtils.explicitVideoSeason("Moon.Knight.S01E02.2160p.mkv"));
        assertEquals(4, SeasonSearchUtils.explicitVideoSeason("Show.S04.E03.mkv"));
        assertEquals(null, SeasonSearchUtils.explicitVideoSeason("Show.S01E02.S02E03.mkv"));
        assertEquals(null, SeasonSearchUtils.explicitVideoSeason("Show.2160p.mkv"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Mr.&.Mrs.Pardon.2026.2160p.HQ.HDR10.60FPS.WEB-DL.H265.DTS5.1.mkv",
            "Movie.2026.DTS5.1.mkv", "Movie.2026.DTS7.1.mkv",
            "Movie.2026.DTS-HD.MA.7.1.mkv", "Movie.2026.DTS-HD.HRA.5.1.mkv",
            "Movie.2026.DTS.X.5.1.4ch.mkv"
    })
    void movieAudioChannelCountsNeverInventSeasonCoverage(String name) {
        assertFalse(SeasonSearchUtils.hasSeasonMarker(name));
        for (int season : List.of(1, 5, 7)) {
            assertFalse(SeasonSearchUtils.explicitlyMatchesSeason(name, season));
            assertFalse(SeasonSearchUtils.coversSeason(name, season));
        }
        assertEquals(null, SeasonSearchUtils.explicitVideoSeason(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Show.DTS5.1-S02E05.mkv", "ShowS02.DTS-HD.MA.7.1.mkv"
    })
    void audioMetadataKeepsARealSecondSeasonIncludingAnAttachedTitleMarker(String name) {
        assertTrue(SeasonSearchUtils.hasSeasonMarker(name));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason(name, 2));
        assertTrue(SeasonSearchUtils.coversSeason(name, 2));
        assertFalse(SeasonSearchUtils.explicitlyMatchesSeason(name, 5));
        assertFalse(SeasonSearchUtils.coversSeason(name, 5));
        assertFalse(SeasonSearchUtils.coversSeason(name, 7));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Show.S05E01.DTS-HD.MA.7.1.mkv", "ShowS05.DTS5.1.mkv", "节目 第五季 DTS5.1"
    })
    void audioMetadataDoesNotHideAnExplicitFifthSeason(String name) {
        assertTrue(SeasonSearchUtils.hasSeasonMarker(name));
        assertTrue(SeasonSearchUtils.explicitlyMatchesSeason(name, 5));
        assertTrue(SeasonSearchUtils.coversSeason(name, 5));
        assertFalse(SeasonSearchUtils.coversSeason(name, 1));
        assertFalse(SeasonSearchUtils.coversSeason(name, 7));
    }

    @Test
    void parsesExplicitCollectionRangesWithoutConfusingEpisodesOrResolution() {
        assertEquals(java.util.Set.of(1, 2, 3, 4, 5, 6), SeasonSearchUtils.collectionSeasons("破产姐妹 全六季 1080P"));
        assertEquals("第1-6季合集", SeasonSearchUtils.collectionLabel("2 Broke Girls S01-S06 1080P"));
        assertEquals(java.util.Set.of(2, 3), SeasonSearchUtils.collectionSeasons("Season 2-3"));
        assertTrue(SeasonSearchUtils.coversSeason("Show S01-S06", 4));
        assertTrue(SeasonSearchUtils.collectionSeasons("全24集 1080P").isEmpty());
        assertTrue(SeasonSearchUtils.collectionSeasons("6-1季").isEmpty());
        assertTrue(SeasonSearchUtils.collectionSeasons("1-999季").isEmpty());
        assertTrue(SeasonSearchUtils.collectionSeasons("全集").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "✅✅✅单身即地狱（5季合）4K高码率 韩语中字 【类型：爱情 / 真人秀】【440G】",
            "单身即地狱（五季合集）4K",
            "单身即地狱 5 季 合集 1080P",
            "Friends 5季合 1080P"
    })
    void countedSeasonCollectionsCoverEveryAdvertisedSeason(String title) {
        assertTrue(SeasonSearchUtils.isCollectionResource(title));
        assertTrue(SeasonSearchUtils.hasSeasonCollection(title));
        assertTrue(SeasonSearchUtils.hasSeasonMarker(title));
        assertEquals(Set.of(1, 2, 3, 4, 5), SeasonSearchUtils.collectionSeasons(title));
        assertEquals("第1-5季合集", SeasonSearchUtils.collectionLabel(title));
        for (int season = 1; season <= 5; season++) {
            assertTrue(SeasonSearchUtils.coversSeason(title, season));
        }
        assertFalse(SeasonSearchUtils.coversSeason(title, 6));
        assertTrue(SeasonSearchUtils.matchesRequestedSeason(title, "单身即地狱第四季"));
        assertFalse(SeasonSearchUtils.matchesRequestedSeason(title, "单身即地狱第六季"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "单身即地狱 第5季合集", "单身即地狱 第 五 季合集",
            "单身即地狱 S05季合集", "单身即地狱 S05 季 合集", "单身即地狱 Season 5季合集",
            "Single's InfernoS05季合集"
    })
    void anOrdinalSeasonCannotBecomeACountOfAllSeasons(String title) {
        assertTrue(SeasonSearchUtils.collectionSeasons(title).isEmpty());
        assertFalse(SeasonSearchUtils.hasSeasonCollection(title));
        assertTrue(SeasonSearchUtils.hasSeasonMarker(title));
        assertFalse(SeasonSearchUtils.coversSeason(title, 1));
        assertFalse(SeasonSearchUtils.coversSeason(title, 4));
        assertTrue(SeasonSearchUtils.coversSeason(title, 5));
    }

    @ParameterizedTest
    @ValueSource(strings = {"单身即地狱 2-5季合集", "单身即地狱 2～5季合"})
    void aRangeEndingInACountedCollectionSuffixKeepsItsActualStart(String title) {
        assertEquals(Set.of(2, 3, 4, 5), SeasonSearchUtils.collectionSeasons(title));
        assertEquals("第2-5季合集", SeasonSearchUtils.collectionLabel(title));
        assertFalse(SeasonSearchUtils.coversSeason(title, 1));
        assertTrue(SeasonSearchUtils.coversSeason(title, 4));
        assertFalse(SeasonSearchUtils.coversSeason(title, 6));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "单身即地狱 5集合 4K",
            "单身即地狱 全12集 1080P",
            "单身即地狱 4K 1080P 2025",
            "单身即地狱 第四季",
            "单身即地狱 5季合作",
            "单身即地狱 5季合格",
            "单身即地狱 0季合",
            "单身即地狱 100季合"
    })
    void episodeCountsResolutionAndASingleSeasonNeverInventCollectionCoverage(String title) {
        assertTrue(SeasonSearchUtils.collectionSeasons(title).isEmpty());
        assertFalse(SeasonSearchUtils.hasSeasonCollection(title));
        assertFalse(SeasonSearchUtils.isCollectionResource(title));
    }

    @org.junit.jupiter.api.Test
    void defaultTvSeasonDoesNotTurnAnUnseasonedRealityProgramIntoASeasonScope() {
        var movie = new com.gying.movie.entity.MovieMetadata();
        movie.setCategory("tv"); movie.setTitleCn("后会友期"); movie.setSeason(1);
        movie.setGenres(java.util.List.of("真人秀"));
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isUnseasonedProgram(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isSeasonScoped(movie));
        movie.setSeason(null);
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isUnseasonedProgram(movie));
        movie.setSeason(4);
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isSeasonScoped(movie));
        movie.setSeason(1); movie.setTitleCn("后会友期 第一季");
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isSeasonScoped(movie));
    }

    @org.junit.jupiter.api.Test
    void moviesAnimeAndScriptedTvKeepTheirOwnScopeRules() {
        var movie = new com.gying.movie.entity.MovieMetadata();
        movie.setTitleCn("月光骑士"); movie.setSeason(1); movie.setCategory("tv");
        movie.setGenres(java.util.List.of("剧情"));
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isSeasonScoped(movie));
        movie.setCategory("ac"); movie.setGenres(java.util.List.of("真人秀"));
        org.junit.jupiter.api.Assertions.assertTrue(SeasonSearchUtils.isSeasonScoped(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        movie.setCategory("mv");
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isSeasonScoped(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        movie.setCategory("tv"); movie.setTmdbType("movie");
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isSeasonScoped(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        movie.setCategory(null);
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isSeasonScoped(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isUnseasonedProgram(movie));
        org.junit.jupiter.api.Assertions.assertFalse(SeasonSearchUtils.isSeasonScoped(null));
    }

    @org.junit.jupiter.api.Test
    void countedCompleteSeasonsRecognizeSuffixAllWithoutConfusingOrdinalsOrRanges() {
        assertEquals(Set.of(1, 2, 3, 4, 5), SeasonSearchUtils.collectionSeasons("绝命毒师 5季全+续命之徒"));
        assertTrue(SeasonSearchUtils.hasSeasonCollection("绝命毒师 5季全+续命之徒"));
        assertTrue(SeasonSearchUtils.isCollectionResource("绝命毒师 5季全+续命之徒"));
        assertFalse(SeasonSearchUtils.requiresSeriesCollectionVerification("绝命毒师 5季全+续命之徒"));
        assertEquals(Set.of(1, 2, 3, 4, 5), SeasonSearchUtils.collectionSeasons("绝命毒师 5季全集"));
        assertTrue(SeasonSearchUtils.collectionSeasons("绝命毒师 第5季全集").isEmpty());
        assertTrue(SeasonSearchUtils.collectionSeasons("绝命毒师 第5季全").isEmpty());
        assertEquals(Set.of(2, 3, 4, 5), SeasonSearchUtils.collectionSeasons("绝命毒师 2-5季全"));
        assertTrue(SeasonSearchUtils.collectionSeasons("绝命毒师 5季全高清").isEmpty());
    }

}
