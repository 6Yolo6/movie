package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.utils.SeasonSearchUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkSeasonDirectorySelectionTest {
    private static final String URL = "https://pan.quark.cn/s/season-fixture";
    private static final String CN = "月光骑士";
    private static final String EN = "Moon Knight";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Fixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai,
            Map<String, String> tree, RestTemplate rest, List<String> reads) { }

    private Fixture fixture(Map<String, String> input) {
        var tree = new HashMap<>(input);
        var reads = new ArrayList<String>();
        var properties = new ResourceHubProperties();
        properties.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(call -> {
            HttpEntity<?> request = call.getArgument(1);
            String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
            String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
            reads.add(key);
            assertTrue(tree.containsKey(key), "Outside fixture scope: " + key);
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + tree.get(key) + "}}");
        });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        return new Fixture(new QuarkAutoSaveClient(builder, MAPPER, properties, ai), ai, tree, rest, reads);
    }

    private static String directory(String fid, String name) {
        return MAPPER.createObjectNode().put("fid", fid).put("file_name", name).put("dir", true).toString();
    }

    private static String video(String name) {
        return MAPPER.createObjectNode().put("fid", "v-" + Math.abs(name.hashCode()))
                .put("file_name", name).put("dir", false).put("size", 1000).toString();
    }

    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }

    private static String sixEpisodes() {
        var episodes = new ArrayList<String>();
        for (int index = 1; index <= 6; index++) episodes.add(video("Moon.Knight.S01E0" + index + ".2160p.mkv"));
        return "[" + String.join(",", episodes) + "]";
    }

    private String resolve(Fixture f) { return f.client().resolveSeasonShareUrl(URL, 1, "月光骑士 4K", CN, CN, EN, null, 2022); }

    private void rejectedWithoutAi(Fixture f) {
        assertThrows(IllegalStateException.class, () -> resolve(f));
        verifyNoInteractions(f.ai());
    }

    @Test void selectsTheReal11678OuterDirectoryFromAllSixEnglishEpisodeFiles() {
        var f = fixture(Map.of("root", list(directory("moon", "Y 月光骑S 4K")), "moon", sixEpisodes()));
        assertFalse(SeasonSearchUtils.hasSeasonMarker("Y 月光骑S 4K"));
        assertEquals(URL + "#/list/share/moon", resolve(f));
        verifyNoInteractions(f.ai());
        assertEquals(List.of("root", "moon", "moon", "root"), f.reads());
    }

    @Test void acceptsTheSameSixFilesAtTheOriginalShareRoot() {
        var f = fixture(Map.of("root", sixEpisodes()));
        assertEquals(URL, resolve(f));
        verifyNoInteractions(f.ai());
    }

    @Test void acceptsTheCompactEnglishMetadataNameWithoutRequiringS01InTheDirectoryName() {
        var f = fixture(Map.of("root", list(directory("moon", "MoonKnight 4K")), "moon", sixEpisodes()));
        assertEquals(URL + "#/list/share/moon", f.client().resolveSeasonShareUrl(URL, 1,
                "月光骑士 4K", CN, CN, "MoonKnight", null, 2022));
        verifyNoInteractions(f.ai());
    }

    @Test void refusesAnotherShowEvenUnderTheRequestedChineseDirectoryName() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("Other.Show.S01E01.mkv")))));
    }

    @Test void refusesAnotherShowMixedWithTheRequestedShowInTheSameLeaf() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("Moon.Knight.S01E01.mkv"), video("Other.Show.S01E02.mkv")))));
    }

    @Test void refusesASecondSeasonEpisodeMixedWithTheFirstSeason() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("Moon.Knight.S01E01.mkv"), video("Moon.Knight.S02E01.mkv")))));
    }

    @Test void refusesOneFilenameWithConflictingSeasonEpisodeMarkers() {
        rejectedWithoutAi(fixture(Map.of("root", list(video("Moon.Knight.S01E01.S02E03.mkv")))));
    }

    @Test void refusesAnExecutableOnlyDirectory() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("Moon.Knight.S01E01.exe")))));
    }

    @Test void anS01DirectoryAloneCannotProveTheRequestedShow() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("other", "S01")),
                "other", list(video("Other.Show.S01E01.mkv")))));
    }

    @Test void aConflictingSeasonAncestorCannotBeOverriddenByFirstSeasonFiles() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("second", "月光骑士 S02")),
                "second", list(video("Moon.Knight.S01E01.mkv")))));
    }

    @Test void aDifferentFirstSeasonYearInTheSourceOrDirectoryCannotMatch() {
        var source = fixture(Map.of("root", sixEpisodes()));
        assertThrows(IllegalStateException.class, () -> source.client().resolveSeasonShareUrl(URL, 1,
                "月光骑士 (2006)", CN, CN, EN, null, 2022));
        verifyNoInteractions(source.ai(), source.rest());
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", "月光骑士 (2006)")), "moon", sixEpisodes())));
    }

    @Test void aTitleAnchoredSecondSeasonNumberCannotBecomeTheFirstSeason() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", "月光骑士2")), "moon", sixEpisodes())));
    }

    @Test void titleAnchoredSecondSeasonNumbersKeepTheirGenericEpisodeScope() {
        var f = fixture(Map.of("root", list(directory("moon", "月光骑士2")), "moon", list(video("E01.mkv"))));
        assertEquals(URL + "#/list/share/moon", f.client().resolveSeasonShareUrl(URL, 2,
                "月光骑士 第2季", CN, CN, EN, null, 2023));
        verifyNoInteractions(f.ai());
    }

    @Test void preservesAnExplicitSourceFragmentWithoutReadingOutsideIt() {
        var f = fixture(Map.of("moon", sixEpisodes(), "root", list(directory("foreign", "Other Show"))));
        String scoped = URL + "#/list/share/moon";
        assertEquals(scoped, f.client().resolveSeasonShareUrl(scoped, 1, "月光骑士 4K", CN, CN, EN, null, 2022));
        assertEquals(List.of("moon", "moon"), f.reads());
        verifyNoInteractions(f.ai());
    }

    @Test void refusesATargetDirectoryContainingAnUnverifiedForeignSubdirectory() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("Moon.Knight.S01E01.mkv"), directory("foreign", "Other Show")),
                "foreign", list(video("Other.Show.S01E01.mkv")))));
    }

    @Test void refusesTwoEquallyVerifiedSeasonDirectories() {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("first", "1080p"), directory("second", "4K")),
                "first", sixEpisodes(), "second", sixEpisodes())));
    }

    @Test void keepsTheOrdinaryFirstSeasonGenericEpisodeFolderWorking() {
        var f = fixture(Map.of("root", list(directory("moon", CN)), "moon", list(video("E01.mkv"))));
        assertEquals(URL + "#/list/share/moon", resolve(f));
        verifyNoInteractions(f.ai());
    }

    @Test void anUnmarkedFolderCannotBecomeASecondSeasonFromGenericEpisodeNumbers() {
        var f = fixture(Map.of("root", list(directory("moon", CN)), "moon", list(video("E01.mkv"))));
        assertThrows(IllegalStateException.class, () -> f.client().resolveSeasonShareUrl(URL, 2,
                "月光骑士 4K", CN, CN, EN, null, 2022));
        verifyNoInteractions(f.ai());
    }

    @Test void keepsACollectionAtTheOriginalScopeWithoutAnySeasonScanOrAiCall() {
        var f = fixture(Map.of());
        assertEquals(URL, f.client().resolveSeasonShareUrl(URL, 4, "单身即地狱（5季合）", "单身即地狱",
                "单身即地狱第四季", null, null, null));
        verifyNoInteractions(f.ai(), f.rest());
    }

    private Fixture abbreviated() {
        return fixture(Map.of("root", list(directory("moon", CN)),
                "moon", list(video("M.K.S01E01.mkv"), video("M.K.S01E02.mkv"))));
    }

    @Test void invokesTheIndependentSeasonAiOnlyForAnExplicitlyBoundedAmbiguousLeaf() {
        var f = abbreviated();
        when(f.ai().selectSeason(eq(CN), eq(EN), isNull(), eq(2022), eq(1), any())).thenReturn("s0");
        assertEquals(URL + "#/list/share/moon", resolve(f));
        verify(f.ai()).selectSeason(eq(CN), eq(EN), isNull(), eq(2022), eq(1), argThat(candidates ->
                candidates.size() == 1 && candidates.get(0).id().equals("s0")
                && candidates.get(0).path().equals("/月光骑士")
                && candidates.get(0).videoNames().equals(List.of("M.K.S01E01.mkv", "M.K.S01E02.mkv"))));
        verify(f.ai(), never()).select(any(), any(), any(), any(), anyInt(), any());
    }

    @Test void unknownAiDoesNotWidenTheScopeOrReportSuccess() {
        var f = abbreviated();
        assertTrue(assertThrows(IllegalStateException.class, () -> resolve(f)).getMessage().contains("no explicit season"));
        verify(f.ai()).selectSeason(any(), any(), any(), any(), eq(1), any());
    }

    @Test void aLongSeasonUsesBoundedAiSamplesAfterCheckingEveryEpisode() {
        var episodes = new ArrayList<String>();
        for (int index = 1; index <= 24; index++) episodes.add(video("M.K.S01E" + index + ".mkv"));
        var f = fixture(Map.of("root", list(directory("moon", CN)), "moon", "[" + String.join(",", episodes) + "]"));
        when(f.ai().selectSeason(any(), any(), any(), any(), eq(1), any())).thenReturn("s0");
        assertEquals(URL + "#/list/share/moon", resolve(f));
        verify(f.ai()).selectSeason(any(), any(), any(), any(), eq(1), argThat(candidates ->
                candidates.size() == 1 && candidates.get(0).videoNames().size() == 8));

        episodes.set(23, video("M.K.S02E24.mkv"));
        rejectedWithoutAi(fixture(Map.of("root", list(directory("moon", CN)),
                "moon", "[" + String.join(",", episodes) + "]")));
    }

    @Test void anAiCandidateIdOutsideTheProvidedLeafListIsRejected() {
        var f = abbreviated();
        when(f.ai().selectSeason(any(), any(), any(), any(), eq(1), any())).thenReturn("root");
        assertThrows(IllegalStateException.class, () -> resolve(f));
    }

    @Test void aLeafChangedDuringInferenceCannotBeUsed() {
        var f = abbreviated();
        when(f.ai().selectSeason(any(), any(), any(), any(), eq(1), any())).thenAnswer(call -> {
            f.tree().put("moon", list(video("M.K.S02E01.mkv")));
            return "s0";
        });
        assertTrue(assertThrows(IllegalStateException.class, () -> resolve(f)).getMessage().contains("changed"));
    }

    @Test void anAncestorRenamedDuringInferenceCannotBeUsed() {
        var f = abbreviated();
        when(f.ai().selectSeason(any(), any(), any(), any(), eq(1), any())).thenAnswer(call -> {
            f.tree().put("root", list(directory("moon", "Other Show S02")));
            return "s0";
        });
        assertTrue(assertThrows(IllegalStateException.class, () -> resolve(f)).getMessage().contains("changed"));
    }

    @Test void anIncompleteDeepScanNeverInvokesTheModel() {
        var tree = new HashMap<String, String>();
        tree.put("root", list(directory("moon", CN), directory("deep0", "Unknown")));
        tree.put("moon", list(video("M.K.S01E01.mkv")));
        for (int index = 0; index < 4; index++) tree.put("deep" + index, list(directory("deep" + (index + 1), "Unknown")));
        var f = fixture(tree);
        assertThrows(IllegalStateException.class, () -> resolve(f));
        verifyNoInteractions(f.ai());
    }

    private String resolveFourthSeasonProgramme(Fixture f, String source) {
        return f.client().resolveSeasonShareUrl(URL, 4, source, "现在就出发",
                "现在就出发 第四季", null, null, 2026);
    }

    private void rejectedFourthSeasonProgramme(Fixture f, String source) {
        assertThrows(IllegalStateException.class, () -> resolveFourthSeasonProgramme(f, source));
        verifyNoInteractions(f.ai());
    }

    @Test void theRealFourthSeasonProgrammeLeafAcceptsDatesPeriodsAndExtrasWithoutSxxFilenames() {
        var f = fixture(Map.of("root", list(directory("nowgo", "X现在JCF 第4季")), "nowgo", list(
                video("2026.12.12.第10期上：音乐尖子震撼歌声邀您聆听.mkv"),
                video("第1期下：出发团变落汤鸡，朋友被迫洗头.mkv"),
                video("先导片上：沙滩上的旅行故事.mkv"),
                video("第1期还有加更：伙伴猜词PK好上头.mkv"),
                video("第4期超前彩蛋：朋友现场KTV欢唱.mkv"))));
        assertEquals(URL + "#/list/share/nowgo", resolveFourthSeasonProgramme(f,
                "现在就出发 第四季 (2026) 4K 臻彩MAX 中字 更至12.12 综艺"));
        assertEquals(List.of("root", "nowgo", "nowgo", "root"), f.reads());
        verifyNoInteractions(f.ai());
    }

    @Test void aKnownProgrammeDirectoryInheritsTheExplicitSingleSeasonFromItsSource() {
        var f = fixture(Map.of("root", list(directory("nowgo", "现在就出发 (2026)")),
                "nowgo", list(video("2026.12.11 第9期上.mkv"), video("第9期下：朋友聊旅行.mkv"))));
        assertEquals(URL + "#/list/share/nowgo", resolveFourthSeasonProgramme(f, "现在就出发 第四季 (2026)"));
        verifyNoInteractions(f.ai());
    }

    private String resolveQqFourthSeason(QuarkAutoSaveClient qq, String share) {
        return qq.resolveSeasonShareUrl(share, 4, "现在就出发 第四季\u200e (2026) 4K 臻彩MAX 中字【6GB/集】更至12.13 综艺",
                "现在就出发", "现在就出发 第4季", "现在就出发 Season 4", null, 2026);
    }

    @Test void qqKeepsTheMainEpisodesAndNestedEditionFromShare11899() {
        var f = fixture(Map.of("root", list(directory("show", "X现在JCF 第4季")),
                "show", list(video("2026.12.13.第10期下：朋友一起出发.mkv"), video("第1期还有加更：伙伴猜词PK好上头.mkv"),
                        video("先导片下：一起出发.mkv"), directory("edition", "展演版"), directory("ad", "广告")),
                "edition", list(video("2026.12.13.第1期展演版：爆笑作品线下炸场.mkv"), video("广告.mp4"))));
        var qq = f.client().forQqTransfer("广告");
        String scope = resolveQqFourthSeason(qq, URL);
        assertEquals(URL + "#/list/share/show", scope);
        var plan = qq.buildQqFilePlan(scope, true);
        assertEquals(java.util.Set.of("show", "edition"), plan.keySet());
        assertTrue(plan.get("show").endsWith(":01111"));
        assertEquals(1, plan.get("edition").substring(65).chars().filter(bit -> bit == '1').count());
        assertFalse(f.reads().contains("ad"));
        verifyNoInteractions(f.ai());
    }

    @Test void qqKeepsTheRequestedProgrammeFragmentAndNestedSubtitles() {
        var f = fixture(Map.of("show", list(video("第1期上.mp4"), directory("bonus", "加更版"), directory("sub", "字幕")),
                "bonus", list(video("第1期加更.mp4")), "sub", list(video("中文字幕.ass"))));
        String requested = URL + "#/list/share/show";
        var qq = f.client().forQqTransfer("");
        assertEquals(requested, resolveQqFourthSeason(qq, requested));
        assertEquals(java.util.Set.of("show", "bonus", "sub"), qq.buildQqFilePlan(requested, true).keySet());
        assertFalse(f.reads().contains("root"));
        verifyNoInteractions(f.ai());
    }

    @Test void qqRejectsConflictingProgrammeSubtreesEvenBesideAValidEdition() {
        for (var conflict : Map.of("展演版", "2025.12.13.第1期展演版.mkv", "第三季", "第1期下.mp4",
                "4K", "Other.Show.第10期.mkv", "其他节目", "第2期上.mkv", "纯享版", "第3季第5期.mkv").entrySet()) {
            var f = fixture(Map.of("root", list(directory("show", "X现在JCF 第4季")),
                    "show", list(video("第10期上.mkv"), directory("edition", "正片"), directory("wrong", conflict.getKey())),
                    "edition", list(video("2026.12.13.第10期下.mkv")), "wrong", list(video(conflict.getValue()))));
            assertThrows(IllegalStateException.class, () -> resolveQqFourthSeason(f.client().forQqTransfer(""), URL));
            verifyNoInteractions(f.ai());
        }
    }

    @Test void qqCannotPickJustTheEditionWhenTheMainEpisodesConflict() {
        for (String invalid : List.of("第10期上：这段来自2025年.mkv", "第3季第10期上.mkv", "Other.Show.第10期.mkv")) {
            var f = fixture(Map.of("root", list(directory("show", "现在就出发 第4季")),
                    "show", list(video(invalid), directory("edition", "展演版")),
                    "edition", list(video("2026.12.13.第1期展演版.mkv"))));
            assertThrows(IllegalStateException.class, () -> resolveQqFourthSeason(f.client().forQqTransfer(""), URL));
            verifyNoInteractions(f.ai());
        }
    }

    @Test void datePeriodFilesCannotInventAFourthSeasonInAnUnmarkedSourceAndDirectory() {
        var f = fixture(Map.of("root", list(directory("nowgo", "现在就出发 (2026)")),
                "nowgo", list(video("2026.12.11 第9期上.mkv"))));
        rejectedFourthSeasonProgramme(f, "现在就出发 (2026) 4K");
    }

    @Test void theRealForeignProgrammeFolderCannotInheritTheRequestedFourthSeason() {
        var f = fixture(Map.of("root", list(directory("foreign", "R日落十分AN(1)")),
                "foreign", list(video("2026.12.07-第4期上.mp4"), video("2026.11.20-《日落老友局》第1期.mp4"))));
        rejectedFourthSeasonProgramme(f, "现在就出发 第四季 (2026) 更新20261211期");
    }

    @Test void theRealPdfOnlyShareCannotBecomeAFourthSeasonFromItsSourceTitle() {
        var f = fixture(Map.of("root", list(directory("course", "《方与圆的人生智慧课》：方圆处世智慧与人生哲学解析")),
                "course", list(video("《方与圆的人生智慧课》.pdf"))));
        rejectedFourthSeasonProgramme(f, "现在就出发 第四季 (2026) 更新20261211期");
    }

    @Test void aForeignVideoTitleBeforeItsPeriodMarkerRejectsTheProgrammeLeaf() {
        var f = fixture(Map.of("root", list(directory("nowgo", "现在就出发 第4季")),
                "nowgo", list(video("2026.12.11.Other.Show.第9期.mp4"))));
        rejectedFourthSeasonProgramme(f, "现在就出发 第四季 (2026)");
    }

    @Test void aForeignVideoTitleAfterItsPeriodMarkerCannotHideBehindChineseSubtitleText() {
        var f = fixture(Map.of("root", list(directory("nowgo", "现在就出发 第4季")),
                "nowgo", list(video("2026.12.11.第9期：Other.Show.中字.mp4"))));
        rejectedFourthSeasonProgramme(f, "现在就出发 第四季 (2026)");
    }

    @Test void wrongDateYearAndInvalidCalendarDatesNeverReachSeasonAi() {
        for (String name : List.of("2025.12.11.第9期上.mkv", "2026.02.30.第9期上.mkv")) {
            var f = fixture(Map.of("root", list(directory("nowgo", "现在就出发 第4季")), "nowgo", list(video(name))));
            rejectedFourthSeasonProgramme(f, "现在就出发 第四季 (2026)");
        }
    }

    @Test void ordinaryUnmarkedEpisodesSupportFiniteEncodingAndChineseEpisodeLabels() {
        var f = fixture(Map.of("root", list(directory("moon", CN + " (2022)")), "moon", list(
                video("01.1080p.H264.AAC2.0.国语中字.mkv"), video("第2集.2160p.HEVC.中字.mkv"))));
        assertEquals(URL + "#/list/share/moon", resolve(f));
        verifyNoInteractions(f.ai());
    }

    @Test void anExplicitFirstSeasonVideoWithAnotherYearIsRejectedBeforeAnyAiCall() {
        var f = fixture(Map.of("root", list(directory("moon", CN + " (2022)")),
                "moon", list(video("Moon.Knight.S01E01.2006.1080p.mkv"))));
        rejectedWithoutAi(f);
    }

    @Test void qqUsesTheCompleteEnglishReleaseUnderALocalizedKoreanSeriesFolder() {
        var f = fixture(Map.of("root", list(directory("season", "[三十九][2022][全2集]")),
                "season", list(video("ThirtyNine.2022.S01E02.1080p.mkv"), video("ThirtyNine.2022.S01E01.1080p.mkv"),
                        video("广告.mp4"), video("字幕.ass"), directory("ad", "广告"))));
        var qq = f.client().forQqTransfer("广告");
        String scope = qq.resolveSeasonShareUrl(URL, 1, "[三十九][2022][全2集]", "三十九", "三十九", "서른，아홉", null, 2022);
        assertEquals(URL + "#/list/share/season", scope);
        var plan = qq.buildQqFilePlan(scope, true);
        assertEquals(1, plan.size());
        assertEquals(3, plan.get("season").substring(65).chars().filter(bit -> bit == '1').count());
        assertFalse(f.reads().contains("ad"));
        verifyNoInteractions(f.ai());
    }

    @Test void qqUsesTheSameReleaseUnderAnObfuscatedAncestorAndTechnicalFolder() {
        var f = fixture(Map.of("root", list(directory("show", "W 我丨白勺丨荒🍬恋爱")),
                "show", list(directory("uhd", "4K 内封字幕")), "uhd", list(
                        video("Our.Sticky.Love.S01E01.2026.2160p.mkv"), video("Our.Sticky.Love.S01E02.2026.2160p.mkv"))));
        var qq = f.client().forQqTransfer("");
        assertEquals(URL + "#/list/share/uhd", qq.resolveSeasonShareUrl(URL, 1, "【我的荒糖恋爱】(2026)【2集全】",
                "我的荒糖恋爱", "我的荒糖恋爱", "이런 엿같은 사랑", null, 2026));
        verifyNoInteractions(f.ai());
    }

    @Test void qqAcceptsALocalizedAliasAndNumberedEpisodesWithTheirOwnExtras() {
        var f = fixture(Map.of("root", list(directory("show", "J惊奇女士.惊奇少女.全2集")),
                "show", list(video("惊奇女士01.国英双音轨.mkv"), video("惊奇女士02.国英双音轨.mkv"),
                        directory("bonus", "纪录片《惊奇女士粉丝指南》")),
                "bonus", list(video("【特效双语】惊奇女士粉丝指南.mp4"))));
        var qq = f.client().forQqTransfer("");
        String scope = qq.resolveSeasonShareUrl(URL, 1, "《惊奇少女》[2022]【全2集】",
                "Ms. Marvel", "Ms. Marvel", "Ms. Marvel", "惊奇少女 / Ms Marvel", 2022);
        assertEquals(URL + "#/list/share/show", scope);
        var plan = qq.buildQqFilePlan(scope, true);
        assertTrue(plan.get("show").endsWith(":111"));
        assertTrue(plan.get("bonus").endsWith(":1"));
        verifyNoInteractions(f.ai());
    }

    @Test void qqRejectsMixedSeasonsDifferentReleasesGapsAndForeignExtras() {
        for (String wrong : List.of("ThirtyNine.2022.S02E02.mkv", "Other.Show.2022.S01E02.mkv",
                "ThirtyNine.2022.S01E03.mkv", "ThirtyNine.2019.S01E02.mkv")) {
            var f = fixture(Map.of("root", list(directory("show", "三十九")),
                    "show", list(video("ThirtyNine.2022.S01E01.mkv"), video(wrong))));
            assertThrows(IllegalStateException.class, () -> f.client().forQqTransfer("").resolveSeasonShareUrl(URL,
                    1, "[三十九][2022][全2集]", "三十九", "三十九", "서른，아홉", null, 2022));
        }
        var f = fixture(Map.of("root", list(directory("show", CN)), "show", list(video("Moon.Knight.S01E01.mkv"),
                directory("other", "花絮")), "other", list(video("Other.Show.2022.S01E01.mkv"))));
        assertThrows(IllegalStateException.class, () -> f.client().forQqTransfer("").resolveSeasonShareUrl(URL,
                1, "月光骑士 4K", CN, CN, EN, null, 2022));
    }

    @Test void aMoviePairWithTwoForeignReleaseYearsIsNotTheSixEpisodeShow() {
        var f = fixture(Map.of("root", list(directory("movies", "惊奇队长 全两部 4K")),
                "movies", list(directory("a", "惊奇队长1"), directory("b", "惊奇队长2")),
                "a", list(video("Captain.Marvel.2019.2160p.mkv")), "b", list(video("The.Marvels.2023.UHD.mkv"))));
        assertTrue(f.client().isUnrelatedMovieCollection(URL, 2022));
        assertFalse(f.client().isUnrelatedMovieCollection(URL, 2023));
        var error = assertThrows(IllegalStateException.class, () -> f.client().forQqTransfer("").resolveSeasonShareUrl(
                URL, 1, "惊奇少女 全6集", "Ms. Marvel", "Ms. Marvel", "Ms. Marvel", "惊奇少女", 2022));
        assertEquals(QuarkAutoSaveClient.MOVIE_COLLECTION_MISMATCH, error.getMessage());
        verifyNoInteractions(f.ai());
    }

    @Test void qqKeepsEveryVerifiedQualityVersionAndSubtitleWithinTheRequestedFolder() {
        var f = fixture(Map.of("show", list(directory("hd", "1080P"), directory("uhd", "4K"),
                        directory("sub", "字幕"), directory("hidden", "广告")),
                "hd", list(video("Moon.Knight.S01E01.1080p.mkv")), "uhd", list(video("Moon.Knight.S01E01.2160p.mkv")),
                "sub", list(video("双语字幕.srt"))));
        var qq = f.client().forQqTransfer("广告");
        String requested = URL + "#/list/share/show";
        String result = qq.resolveSeasonShareUrl(requested, 1, CN + " 4K+1080P", CN, CN, EN, null, 2022);
        assertEquals(requested, result);
        var plan = qq.buildQqFilePlan(result, true);
        assertEquals(java.util.Set.of("show", "hd", "uhd", "sub"), plan.keySet());
        assertTrue(plan.get("show").endsWith(":1011"));
        verifyNoInteractions(f.ai());
    }

    @Test void qqCannotBroadenASelectedFolderToIncludeAnotherSeriesBesideTheSubtitles() {
        var f = fixture(Map.of("root", list(directory("hd", "1080P"), directory("other", "其他剧"), video("字幕.srt")),
                "hd", list(video("Moon.Knight.S01E01.1080p.mkv")), "other", list(video("Other.Show.S01E01.mkv"))));
        var qq = f.client().forQqTransfer("");
        String result = qq.resolveSeasonShareUrl(URL, 1, CN, CN, CN, EN, null, 2022);
        assertEquals(URL + "#/list/share/hd", result);
        assertEquals(java.util.Set.of("hd"), qq.buildQqFilePlan(result, true).keySet());
    }
}
