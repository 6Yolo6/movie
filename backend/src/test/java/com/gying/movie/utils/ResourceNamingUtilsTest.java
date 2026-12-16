package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.*;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceDiscoveryResult;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ResourceNamingUtilsTest {
    private MovieMetadata film(String title) {
        var movie = new MovieMetadata(); movie.setId("film"); movie.setCategory("mv"); movie.setTmdbType("movie");
        movie.setTitleCn(title); movie.setSeason(1); movie.setYear(2025); return movie;
    }
    private ResourceDiscoveryResult source(String title) {
        var discovery = new ResourceDiscoveryResult(); discovery.setTitle(title); return discovery;
    }

    @Test void theReportedMovieKeepsItsStarAndUsesResolutionAndChineseSubtitleEvidence() {
        var movie = film("雷霆特攻队*"); movie.setGenres(List.of("剧情", "科幻", "动作"));
        var discovery = source("雷霆特攻队* 第1季 4K HDR 国语中字 [2025]");
        assertEquals("【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)", ResourceNamingUtils.resourceName(movie, discovery));
    }
    @Test void movieIdentityWinsOverLegacySeasonAndSourceCollectionWording() {
        var movie = film("雷霆特攻队* 2"); movie.setCategory("tv");
        assertEquals("雷霆特攻队* 2 4K (2025)", ResourceNamingUtils.resourceName(movie, source("雷霆特攻队* 第1-3季合集 4K")));
        assertEquals("第五季 (2025)", ResourceNamingUtils.resourceName(film("第五季"), source("第五季 电影")));
    }
    @Test void fieldsOverrideUploaderLabelsAndUnknownDetailsAreNeverInvented() {
        var discovery = source("雷霆特攻队* 4K 中文字幕"); discovery.setQuality("1080p"); discovery.setSubtitle("无字幕");
        assertEquals("雷霆特攻队* 1080P 无字幕 (2025)", ResourceNamingUtils.resourceName(film("雷霆特攻队*"), discovery));
        assertEquals("雷霆特攻队* (2025)", ResourceNamingUtils.resourceName(film("雷霆特攻队*"), source("高码率 国语")));
    }
    @ParameterizedTest
    @CsvSource({"2160p,CHS,4K 中文字幕", "4K/2160P,中英双字,4K 中英字幕", "1080p+4K,简体字幕,4K/1080P 中文字幕", "720p,英文字幕,720P 英文字幕", "UHD,无中文字幕,4K 无中文字幕"})
    void canonicalizesEquivalentResolutionAndExplicitSubtitleLabels(String quality, String subtitle, String expected) {
        var discovery = source("来源名称"); discovery.setQuality(quality); discovery.setSubtitle(subtitle);
        assertEquals(expected, ResourceNamingUtils.technicalSuffix(discovery));
    }
    @ParameterizedTest
    @CsvSource({"内封简英双语,中英字幕", "简中特效字幕,中文字幕", "内封繁中字,中文字幕", "简繁字幕,中文字幕", "繁体字幕,中文字幕", "无中文字幕,无中文字幕", "无字幕,无字幕"})
    void subtitleVariantsDistinguishChineseBilingualAbsentAndUnknown(String label, String expected) {
        var discovery = source("影片 4K"); discovery.setSubtitle(label);
        assertEquals("4K " + expected, ResourceNamingUtils.technicalSuffix(discovery));
    }
    @Test void absentEvidenceLeavesResolutionAndSubtitlesOutOfTheName() {
        assertEquals("", ResourceNamingUtils.technicalSuffix(null));
        var discovery = source("普通来源"); discovery.setSubtitle("未知"); discovery.setQuality("未知");
        assertEquals("", ResourceNamingUtils.technicalSuffix(discovery));
        assertEquals("雷霆特攻队* (2025)", ResourceNamingUtils.resourceName(film("雷霆特攻队*"), discovery));
    }

    @Test void singleSeasonsAndWholeSeriesUseDifferentScopesWithoutLosingTechnicalLabels() {
        var movie = film("单身即地狱 第四季"); movie.setCategory("tv"); movie.setTmdbType("tv");
        movie.setSeason(4); movie.setSeriesName("单身即地狱");
        assertEquals("单身即地狱 第4季 4K 中文字幕 (2025)", ResourceNamingUtils.resourceName(movie, source("单身即地狱 第四季 4K 韩语中字")));
        assertEquals("单身即地狱 第1-5季合集 4K 中文字幕 (2025)", ResourceNamingUtils.resourceName(movie, source("单身即地狱（5季合）4K 韩语中字")));
        assertEquals("单身即地狱 第1-3季合集 (2025)", ResourceNamingUtils.resourceName(movie, source("单身即地狱 全三部")));
        assertEquals("单身即地狱 第1-3季合集 (2025)", ResourceNamingUtils.resourceName(movie, source("单身即地狱 1-3部合集")));
    }
    @Test void unseasonedProgramsDoNotAcquireAnInventedFirstSeason() {
        var movie = film("后会友期"); movie.setCategory("tv"); movie.setTmdbType("tv"); movie.setGenres(List.of("真人秀"));
        assertEquals("【真人秀】后会友期 1080P (2025)", ResourceNamingUtils.resourceName(movie, source("后会友期 更新1201 1080P")));
    }
}
