package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gying.movie.entity.MovieMetadata;
import org.junit.jupiter.api.Test;

class ResourceTitleMatcherTest {
    @Test void acceptsTheReportedMixedTitlesWithoutCrossingSeasonOrSequelBoundaries() {
        var film=movie("一个部门的诞生",null,null);film.setCategory("mv");
        assertTrue(ResourceTitleMatcher.isRelevant(film,"一个–部门的DS (2026)",null));
        assertFalse(ResourceTitleMatcher.isRelevant(film,"一个–部门的DS2 (2026)",null));
        var anime=movie("黑暗召唤师在地下恋爱中",null,null);anime.setCategory("ac");anime.setSeason(1);
        assertTrue(ResourceTitleMatcher.isRelevant(anime,"黑-A-召-喚-師Z地-下-戀-愛-中",null));
        assertFalse(ResourceTitleMatcher.isRelevant(anime,"黑-A-召-喚-師Z地-下-戀-愛-中 第二季",null));
    }

    @Test
    void acceptsCanonicalAliasAndSeasonResourceNames() {
        MovieMetadata movie = movie("达顿牧场 第一季", "Dutton Ranch Season 1", "达顿牧场 / Dutton Ranch");

        assertTrue(ResourceTitleMatcher.isRelevant(
                movie,
                "达顿牧场 Dutton Ranch (2026) 【9集全】【1080p+ 4K】",
                "达顿牧场 第一季"));

        assertTrue(ResourceTitleMatcher.isRelevant(
                movie("福尔摩斯：基本演绎法", "Elementary", null),
                "福尔摩斯 [1~7季合集][1080P/720P][中英字幕][61.7G]",
                "福尔摩斯：基本演绎法"));
        assertTrue(ResourceTitleMatcher.isRelevant(
                movie("福尔摩斯：基本演绎法", "Elementary", null),
                "福尔摩斯：基本演绎法 第一季（2012） - 全7季 1080P",
                "福尔摩斯：基本演绎法 2012"));

        MovieMetadata seasonSeven = movie("密室大逃脱", "Great Escape", null);
        seasonSeven.setCategory("tv");
        assertTrue(ResourceTitleMatcher.isRelevant(
                seasonSeven,
                "密室大逃脱 第7季 2025 1080P",
                "密室大逃脱第七季"));
        assertFalse(ResourceTitleMatcher.isRelevant(
                seasonSeven,
                "密室大逃脱 第6季 2024 1080P",
                "密室大逃脱第七季"));

        MovieMetadata firstSeason = movie("权力的游戏 第一季", "Game of Thrones Season 1", null);
        firstSeason.setCategory("tv");
        assertTrue(ResourceTitleMatcher.isRelevant(
                firstSeason,
                "权力的游戏 全8季 4K",
                "权力的游戏 第一季"));
        assertFalse(ResourceTitleMatcher.isRelevant(
                firstSeason,
                "权力的游戏 第二季 4K",
                "权力的游戏 第一季"));
    }

    @Test
    void rejectsUnrelatedHeadlineEvenWhenDescriptionIsLong() {
        MovieMetadata movie = movie("深水", "Deep Water", null);

        assertFalse(ResourceTitleMatcher.isRelevant(
                movie,
                "#剧集 瑞克和莫蒂 第九季 (2026) 📜介绍：一架飞机坠入深水后展开求生",
                "深水 2026"));
    }

    @Test
    void rejectsGenericCollectionsAndWrongSequels() {
        assertFalse(ResourceTitleMatcher.isRelevant(
                movie("你会心碎", null, null),
                "2026-06-12合辑：",
                "你会心碎 2026"));
        assertFalse(ResourceTitleMatcher.isRelevant(
                movie("复仇者联盟5", "Avengers 5", null),
                "乐高复仇者联盟：红色代码 (2023) 4K",
                "复仇者联盟5"));
    }

    @Test
    void enforcesSeriesSeasonWhenPublishingWithoutSearchKeyword() {
        MovieMetadata firstSeason = movie("\u83dc\u9e1f\u8001\u8b66", "The Rookie", null);
        firstSeason.setCategory("tv");
        firstSeason.setSeason(1);

        assertTrue(ResourceTitleMatcher.isRelevant(
                firstSeason,
                "\u83dc\u9e1f\u8001\u8b66 \u51681-7\u5b63 1080P",
                null));
        assertFalse(ResourceTitleMatcher.isRelevant(
                firstSeason,
                "\u83dc\u9e1f\u8001\u8b66 \u7b2c\u4e03\u5b63 1080P",
                null));
    }

    @Test
    void acceptsHistoricalTmdbTitleSamplesButRejectsUnrelatedCollections() {
        MovieMetadata movie = movie(
                "\u8096\u7533\u514b\u7684\u6551\u8d4e",
                " The Shawshank Redemption",
                null);
        movie.setCategory("mv");
        movie.setSeason(1);

        assertTrue(ResourceTitleMatcher.isRelevant(
                movie,
                "\u8096\u7533\u514b\u7684\u6551\u8d4e:The Shawshank Redemption",
                null));
        assertTrue(ResourceTitleMatcher.isRelevant(
                movie,
                "001.\u8096\u7533\u514b\u7684\u6551\u8d4e.The.Shawshank.Redemption.1994.UHD.BluRay.2160p",
                null));
        assertFalse(ResourceTitleMatcher.isRelevant(
                movie,
                "\u8c46\u74e3top\u524d\u5341\u7535\u5f71\u5408\u96c6",
                null));
    }

    private MovieMetadata movie(String titleCn, String titleEn, String aliases) {
        MovieMetadata movie = new MovieMetadata();
        movie.setTitleCn(titleCn);
        movie.setTitleEn(titleEn);
        movie.setAliases(aliases);
        return movie;
    }

    @Test
    void rejectsWrongYearSequelsEvenWhenTheyAreMetadataAliases() {
        var first = firstSeason("唐朝诡事录", 2022);
        first.setAliases("唐朝诡事录之长安 / 唐朝诡事录之西行 / 唐诡3");
        for (String title : java.util.List.of("唐朝诡事录之长安 (2025) 完结",
                "【唐朝诡事录之长安 (2025)】【全40集 两季】", "唐朝诡事录之西行 (2024)")) {
            assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(first, title), title);
            assertFalse(ResourceTitleMatcher.isRelevant(first, title, "唐朝诡事录"), title);
        }
        assertTrue(ResourceTitleMatcher.isRelevant(first, "唐朝诡事录 (2022) 全36集", "唐朝诡事录"));
    }

    @Test
    void explicitPartCollectionsRemainCandidatesForDirectoryVerification() {
        var first = firstSeason("唐朝诡事录", 2022);
        first.setAliases("唐朝诡事录之长安 / 唐朝诡事录之西行");
        for (String title : java.util.List.of("唐朝诡事录之长安 全三部 (2025)",
                "唐朝诡事录之长安 1-3部 (2025)", "唐朝诡事录之长安 全三部合集 (2025)",
                "唐朝诡事录 全3季 (2025)")) {
            assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(first, title), title);
            assertTrue(ResourceTitleMatcher.isRelevant(first, title, "唐朝诡事录"), title);
        }
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(first, "唐朝诡事录之长安 2-3部 (2025)"));
    }

    @Test
    void fullSequelSearchKeepsItsCorrectYearAndIdentity() {
        var sequel = firstSeason("唐朝诡事录之长安", 2025);
        assertTrue(ResourceTitleMatcher.isRelevant(sequel, "唐朝诡事录之长安 (2025) 全40集", sequel.getTitleCn()));
        assertFalse(ResourceTitleMatcher.isRelevant(sequel, "唐朝诡事录 (2022) 全36集", sequel.getTitleCn()));
    }

    @Test
    void titleNumbersResolutionAndEpisodeCountsAreNotReleaseYears() {
        var numbered = firstSeason("1883", 2021);
        numbered.setAliases("黄石：1883");
        assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(numbered, "1883 (2021) 1080P"));
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(numbered, "1883 (2025) 1080P"));
        assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(numbered, "黄石：1883 4K"));
        var show = firstSeason("未来2049", 2022);
        for (String title : java.util.List.of("未来2049 (2022) 3840x2160", "未来2049 1920x1080",
                "未来2049 更新至2025集", "未来2049 第2025集", "未来2049 2025集全")) {
            assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(show, title), title);
        }
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(show, "未来2049 (2025) 2160p"));
    }

    @Test
    void laterSeasonDoesNotUseTheSeriesPremiereYearAsItsOwnReleaseYear() {
        var show = firstSeason("唐朝诡事录", 2022);
        show.setSeason(2);
        assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(show, "唐朝诡事录 第二季 (2024)"));
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(show, "唐朝诡事录 第三季 (2025)"));
    }

    private MovieMetadata firstSeason(String title, int year) {
        var movie = movie(title, null, null);
        movie.setCategory("tv");
        movie.setSeason(1);
        movie.setYear(year);
        return movie;
    }


    @Test
    void unseasonedRealityCandidatesMatchTheProgramWithoutDefaultFirstSeasonRequirements() {
        var program = firstSeason("后会友期", 2026);
        program.setGenres(java.util.List.of("真人秀")); program.setAliases("I Miss You");
        for (String title : java.util.List.of("[综艺] 后会友期 (2026) 更新20261211期",
                "后会友期（2026）芒臻 4K 更1211期", "后会友期 (2026) AAC 中字 更2026.12.11期")) {
            assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(program, title), title);
            assertTrue(ResourceTitleMatcher.isRelevant(program, title, "后会友期"), title);
        }
        assertFalse(ResourceTitleMatcher.isRelevant(program, "后会友期 (2025) 更新20251211期", "后会友期"));
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(program, "后会友期 第二季 (2026)"));
        assertFalse(ResourceTitleMatcher.isRelevant(program, "日落老友局 (2026) 更新20261211期", "后会友期"));
        program.setTitleCn("后会友期 第一季");
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(program, "后会友期 第二季 (2026)"));
    }

    @Test
    void movieCandidatesRejectTheReportedSameNamedSeriesAndWrongFilmVersion() {
        var vampire = movie("吸血鬼日记", "Vampire Diary", "Vampire Diary / 吸血鬼日记");
        vampire.setCategory("mv"); vampire.setTmdbType("movie"); vampire.setYear(2007); vampire.setSeason(1);
        for (String title : java.util.List.of("吸血鬼日记 (2009) 1.8季 合集 1080p",
                "吸血鬼日记 1-8季 The Vampire Diaries (2009-2016)", "吸血鬼日记 S01E01 (2007)",
                "【剧集】吸血鬼日记 (2007)", "吸血鬼日记 全季 (2007)")) {
            assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(vampire, title), title);
            assertFalse(ResourceTitleMatcher.isRelevant(vampire, title, vampire.getTitleCn()), title);
        }
        assertTrue(ResourceTitleMatcher.isRelevant(vampire, "Vampire Diary (2007) 1080p", "吸血鬼日记"));
        var bride = movie("结婚大作战", "Bride Wars", "新娘大作战 / Bride Wars");
        bride.setCategory("mv"); bride.setTmdbType("movie"); bride.setYear(2009); bride.setSeason(1);
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(bride, "新娘大作战 (2015) 4K 高码"));
        assertFalse(ResourceTitleMatcher.isRelevant(bride, "Bride.Wars.2015.2160p.WEB-DL", "结婚大作战"));
        assertTrue(ResourceTitleMatcher.isRelevant(bride, "结婚大作战 (2009)--------", "结婚大作战"));
        assertTrue(ResourceTitleMatcher.isRelevant(bride, "Bride.Wars.2009.1080p.BluRay", "结婚大作战"));
    }

    @Test
    void filmCollectionsAndNumericTitlesRemainEligibleForActualDirectoryVerification() {
        var film = movie("未来2049", "Future 2049", null);
        film.setCategory("mv"); film.setYear(2022); film.setSeason(1);
        for (String title : java.util.List.of("未来2049 1920x1080", "未来2049 (2022) 3840x2160",
                "未来2049 全三部 (2025)", "未来2049 1-3部合集 (2025)", "未来2049 系列合集 (2025)",
                "未来2049 全集 (2025)", "未来2049 Collection (2025)")) {
            assertTrue(ResourceTitleMatcher.isCompatibleSeasonResource(film, title), title);
        }
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(film, "未来2049 (2025) 1080p"));
        assertFalse(ResourceTitleMatcher.isCompatibleSeasonResource(film, "未来2049 全3季 (2025)"));
        var series = firstSeason("吸血鬼日记", 2009);
        series.setTmdbType("tv");
        assertTrue(ResourceTitleMatcher.isRelevant(series, "吸血鬼日记 (2009) 1-8季合集", "吸血鬼日记"));
        var literalSeason = movie("第五季", "The Fifth Season", null);
        literalSeason.setCategory("mv"); literalSeason.setYear(2012);
        assertTrue(ResourceTitleMatcher.isRelevant(literalSeason, "第五季 (2012) 1080p", "第五季"));
        assertFalse(ResourceTitleMatcher.isRelevant(literalSeason, "第五季 第一季 (2012)", "第五季"));
    }

}
