package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkRealTreeAndCollectionTest {
    private static final String URL = "https://pan.quark.cn/s/realtree-fixture";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Fixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai, Map<String, String> tree) { }

    private Fixture fixture(Map<String, String> input) {
        var tree = new HashMap<>(input);
        var properties = new ResourceHubProperties();
        properties.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenAnswer(call -> {
                    HttpEntity<?> request = call.getArgument(1);
                    String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
                    String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
                    assertTrue(tree.containsKey(key), "Outside fixture scope: " + key);
                    return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + tree.get(key) + "}}");
                });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        return new Fixture(new QuarkAutoSaveClient(builder, MAPPER, properties, ai), ai, tree);
    }

    private static String dir(String fid, String name) {
        return MAPPER.createObjectNode().put("fid", fid).put("file_name", name).put("dir", true).toString();
    }

    private static String file(String name, long size) {
        return MAPPER.createObjectNode().put("fid", "f-" + Integer.toUnsignedString(name.hashCode()))
                .put("file_name", name).put("dir", false).put("size", size).toString();
    }

    private static String video(String name) {
        return file(name, 2_000_000_000L);
    }

    private static String list(String... entries) {
        return "[" + String.join(",", entries) + "]";
    }

    @Test void movieFranchiseInstallmentSubdirMatchesObfuscatedFifthFilm() {
        var f = fixture(Map.of(
                "root", list(dir("col", "F 复 仇 .Z L M 全4部")),
                "col", list(
                        dir("f1", "复.仇.者.联.盟1 (2012)"),
                        dir("f5", "F-妇·联·5")),
                "f1", list(video("Avengers.2012.2160p.mkv")),
                "f5", list(video("2026.V2.1080p.mkv"), video("TC版.mp4"))));
        var selected = f.client().resolveMovieShareUrl(
                URL, "复仇者联盟5", "Avengers: Doomsday", "复联5 / 复仇者联盟5：毁灭日", 2026,
                "复仇者联盟5 (2026) 全系列合集");
        assertEquals(URL + "#/list/share/f5", selected.shareUrl());
        assertTrue(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test void movieFranchiseFlatCollectionWithTargetInstallmentPassesWholeCollection() {
        var f = fixture(Map.of(
                "root", list(dir("col", "F 复.CZLM 全4部")),
                "col", list(
                        video("1.2012.1080p.mkv"),
                        video("4.2019.1080p.mkv"),
                        video("仅供尝鲜.复联5.2026.TC.1080p.mkv"),
                        video("FCZLM5.mp4"))));
        var selected = f.client().resolveMovieShareUrl(
                URL, "复仇者联盟5", "Avengers: Doomsday", "复联5", 2026,
                "复仇者联盟1-5合集 2026");
        assertEquals(URL + "#/list/share/col", selected.shareUrl());
        assertTrue(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test void movieFranchiseMissingTargetInstallmentStillRejected() {
        var f = fixture(Map.of(
                "root", list(dir("col", "F 复 仇 .Z L M 全4部")),
                "col", list(dir("f1", "FL 1"), dir("f2", "FL 2"), dir("f3", "FL 3"), dir("f4", "FL 4")),
                "f1", list(video("FL1.2012.mkv")),
                "f2", list(video("FL2.2015.mkv")),
                "f3", list(video("FL3.2018.mkv")),
                "f4", list(video("FL4.2019.mkv"))));
        assertThrows(IllegalStateException.class, () -> f.client().resolveMovieShareUrl(
                URL, "复仇者联盟5", "Avengers: Doomsday", "复联5", 2026,
                "复仇者联盟 全4部"));
        verifyNoInteractions(f.ai());
    }

    @Test void movieUnrelatedTvSeriesShareIsRejected() {
        var f = fixture(Map.of(
                "root", list(dir("tv", "某国产悬疑剧 全24集")),
                "tv", list(video("EP01.mp4"), video("EP02.mp4"))));
        assertThrows(IllegalStateException.class, () -> f.client().resolveMovieShareUrl(
                URL, "复仇者联盟5", "Avengers: Doomsday", "复联5", 2026,
                "复仇者联盟5 2026"));
        verifyNoInteractions(f.ai());
    }

    @Test void movieMultiAliasEnglishTitleMatchesSubdirAndFlatCollection() {
        String titleEn = "流浪地球2(3D版) / The Wandering Earth Ⅱ / The Wandering Earth II";
        var sub = fixture(Map.of(
                "root", list(dir("col", "流浪地球1-2合集")),
                "col", list(dir("m1", "流浪地球 (2019)"), dir("m2", "流浪地球2 (2023)")),
                "m1", list(video("The.Wandering.Earth.2019.2160p.mkv")),
                "m2", list(video("The.Wandering.Earth.II.2023.2160p.mkv"))));
        var subSelected = sub.client().resolveMovieShareUrl(URL, "流浪地球2", titleEn, null, 2023, "流浪地球1-2合集");
        assertEquals(URL + "#/list/share/m2", subSelected.shareUrl());
        assertTrue(subSelected.recursive());

        var flat = fixture(Map.of(
                "root", list(dir("col", "流浪地球2+1合集典藏版")),
                "col", list(video("流浪地球 .2019.2160p.mkv"), video("流浪地球2.2023.2160p.mkv"))));
        var flatSelected = flat.client().resolveMovieShareUrl(URL, "流浪地球2", titleEn, null, 2023, "流浪地球2+1合集典藏版");
        assertEquals(URL + "#/list/share/col", flatSelected.shareUrl());
        assertTrue(flatSelected.recursive());
    }

    @Test void movieWrongYearAndSubtitleOnlySharesAreRejected() {
        var wrongYear = fixture(Map.of(
                "root", list(dir("m1", "Doctor.Strange.2016.2160p.UHD")),
                "m1", list(video("Doctor.Strange.2016.2160p.mkv"))));
        assertThrows(IllegalStateException.class, () -> wrongYear.client().resolveMovieShareUrl(
                URL, "奇异博士2：疯狂多元宇宙", "Doctor Strange in the Multiverse of Madness", "奇异博士2", 2022,
                "奇异博士2 4K"));
        verifyNoInteractions(wrongYear.ai());

        var subtitleOnly = fixture(Map.of(
                "root", list(dir("sub", "奇异博士2 (2022) 字幕")),
                "sub", list(file("Doctor.Strange.2022.chs.ass", 120_000L))));
        assertThrows(IllegalStateException.class, () -> subtitleOnly.client().resolveMovieShareUrl(
                URL, "奇异博士2：疯狂多元宇宙", "Doctor Strange in the Multiverse of Madness", "奇异博士2", 2022,
                "奇异博士2 2022"));
        verifyNoInteractions(subtitleOnly.ai());
    }

    @Test void animeFansubSubgroupAndTransliteratedEpisodesPassWithOrWithoutCount() {
        Map<String, String> tree = Map.of(
                "root", list(dir("sub", "[LoliHouse][1080P][简繁内封字幕]")),
                "sub", list(
                        video("[LoliHouse] Tempal - Item no Chikara - 01 [WebRip 1080p HEVC-10bit AAC].mkv"),
                        video("[LoliHouse] Tempal - Item no Chikara - 02 [WebRip 1080p HEVC-10bit AAC].mkv"),
                        video("[LoliHouse] Tempal - Item no Chikara - 12 [WebRip 1080p HEVC-10bit AAC].mkv")));
        var withCount = fixture(tree);
        assertEquals(URL + "#/list/share/sub", withCount.client().resolveSeasonShareUrl(
                URL, 1, "装备我最强 全12集 1080P", "装备我最强", "装备我最强",
                "テムパル〜アイテムの力〜", "装备我最强 / Overgeared", 2026));
        verifyNoInteractions(withCount.ai());

        var withoutCount = fixture(tree);
        assertEquals(URL + "#/list/share/sub", withoutCount.client().resolveSeasonShareUrl(
                URL, 1, "装备我最强 1080P 简繁内封", "装备我最强", "装备我最强",
                "テムパル〜アイテムの力〜", "装备我最强 / Overgeared", 2026));
        verifyNoInteractions(withoutCount.ai());
    }

    @Test void nonLatinOriginalTitleWithRomanizedSeasonEpisodesReachesAiAndPasses() {
        var f = fixture(Map.of(
                "root", list(dir("s1", "梦响年代 4K")),
                "s1", list(video("Tantara.S01E01.2160p.mkv"), video("Tantara.S01E02.2160p.mkv"),
                        video("Tantara.S01E03.2160p.mkv"))));
        when(f.ai().selectSeason(any(), any(), any(), any(), eq(1), any())).thenReturn("scope0");
        assertEquals(URL + "#/list/share/s1", f.client().resolveSeasonShareUrl(
                URL, 1, "梦响年代 (2026) 全15集", "梦响年代", "梦响年代",
                "천천히 강렬하게", null, 2026));
        verify(f.ai()).selectSeason(eq("梦响年代"), eq("천천히 강렬하게"), isNull(), eq(2026), eq(1), any());
    }

    @Test void ideographAndTraditionalObfuscatedSeriesTitlePasses() {
        var f = fixture(Map.of(
                "root", list(dir("dir", "B 不為人知🉐古詩")),
                "dir", list(video("01 4K.mkv"), video("21 4K.mp4"))));
        assertEquals(URL + "#/list/share/dir", f.client().resolveSeasonShareUrl(
                URL, 1, "不为人知的故事 全21集 4K", "不为人知的故事", "不为人知的故事",
                "The Untold Story", null, 2026));
        verifyNoInteractions(f.ai());
    }

    @Test void programWithSortingInitialAndCompactDotDatePasses() {
        var f = fixture(Map.of(
                "root", list(dir("dir", "H后会YQ")),
                "dir", list(video("2026.1210.期第09期上.mkv"))));
        var selected = f.client().resolveProgramShareUrl(
                URL, "[综艺] 后会友期 (2026) 更新第09期", "后会友期", "后会友期", "I Miss You", null, 2026);
        assertEquals(URL, selected.shareUrl());
        assertTrue(selected.recursive());
    }

    @Test void programWithRadicalSplitAndBonusCompanionVideoPasses() {
        var f = fixture(Map.of(
                "root", list(dir("dir", "K【日广!@里予!#土也!&图!@力口!#载!&中】")),
                "dir", list(
                        video("2026.12.20_正片加码第1期_4K.mp4"),
                        video("2026.12.20_第2期_4K.mp4"),
                        video("2026.11.18_特调小队在线翻牌网友提问.mp4"))));
        var selected = f.client().resolveProgramShareUrl(
                URL, "[综艺] 旷野地图加载中 (2026) 更新第2期", "旷野地图加载中", "旷野地图加载中",
                null, null, 2026);
        assertEquals(URL, selected.shareUrl());
        assertTrue(selected.recursive());
    }

    @Test void movieFestivalNextYearReleaseWithDiacriticTitlePasses() {
        var f = fixture(Map.of(
                "root", list(dir("m", "Dona Vitória (2025)")),
                "m", list(video("Vitoria 2026.官方中字.mp4"))));
        var selected = f.client().resolveMovieShareUrl(
                URL, "八旬老妪剿匪记", "Dona Vitória", "Vitoria", 2025,
                "八旬老妪剿匪记 (2025) 官方中字");
        assertEquals(URL + "#/list/share/m", selected.shareUrl());
        assertTrue(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test void movieTranslatedReleaseFilenameReachesAiWhenTmdbUnavailable() {
        var f = fixture(Map.of(
                "root", list(dir("m", "以他人之名 En nombre de otro (2026)")),
                "m", list(video("Proxies.2026.1080p.WEB-DL.mkv"))));
        when(f.ai().select(any(), any(), any(), eq(2026), eq(1), any())).thenReturn("d0");
        var selected = f.client().resolveMovieShareUrl(
                URL, "以他人之名", "En nombre de otro", null, 2026,
                "以他人之名 (2026) 1080p");
        assertEquals(URL + "#/list/share/m", selected.shareUrl());
        assertTrue(selected.recursive());
        verify(f.ai()).select(eq("以他人之名"), eq("En nombre de otro"), isNull(), eq(2026), eq(1), any());
    }

    @Test void multiSeasonTvCollectionIsNotBlockedInSeasonOrSeriesResolution() {
        var insideCollection = fixture(Map.of(
                "root", list(dir("col", "单身即地狱 1-4季合集")),
                "col", list(dir("s1", "第1季"), dir("s2", "第2季"), dir("s3", "第3季"), dir("s4", "第4季")),
                "s1", list(video("S01E01.mkv")),
                "s2", list(video("S02E01.mkv")),
                "s3", list(video("S03E01.mkv")),
                "s4", list(video("S04E01.mkv"))));
        assertEquals(URL, insideCollection.client().resolveSeasonShareUrl(
                URL, 4, "单身即地狱 第四季 4K", "单身即地狱", "单身即地狱", "Single's Inferno", null, 2025));
        verifyNoInteractions(insideCollection.ai());

        var siblingSeasons = fixture(Map.of(
                "root", list(dir("s1", "单身即地狱 第1季"), dir("s2", "单身即地狱 第2季"),
                        dir("s3", "单身即地狱 第3季"), dir("s4", "单身即地狱 第4季")),
                "s1", list(video("S01E01.mkv")),
                "s2", list(video("S02E01.mkv")),
                "s3", list(video("S03E01.mkv")),
                "s4", list(video("S04E01.mkv"))));
        assertEquals(URL, siblingSeasons.client().resolveSeasonShareUrl(
                URL, 4, "单身即地狱 第四季", "单身即地狱", "单身即地狱", "Single's Inferno", null, 2025));

        var unseasonedSeries = fixture(Map.of(
                "root", list(dir("col", "指环王：力量之戒 全2季合集")),
                "col", list(dir("s1", "第1季"), dir("s2", "第2季")),
                "s1", list(video("S01E01.mkv")),
                "s2", list(video("S02E01.mkv"))));
        var seriesSelection = unseasonedSeries.client().resolveSeriesShareUrl(
                URL, "指环王：力量之戒 4K", "指环王：力量之戒", "指环王：力量之戒",
                "The Lord of the Rings: The Rings of Power", null, 2022);
        assertEquals(URL, seriesSelection.shareUrl());
        assertTrue(seriesSelection.recursive());
    }

    @Test void multiSeasonRemuxCollectionWithPremiereRootAndCompanionMovieIsVerified() {
        var tree = Map.of(
                "root", list(dir("series", "绝命毒师 (2008)")),
                "series", list(
                        dir("movie", "[续命之徒：绝命毒师电影][2019][内封双语字幕][1080P蓝光原盘REMUX][21.5G]"),
                        dir("s1", "第 1 季 - 1080p BluRay REMUX AVC DTS-HD MA 5.1"),
                        dir("s2", "第 2 季 - 1080p BluRay REMUX AVC DTS-HD MA 5.1"),
                        dir("s3", "第 3 季 - 1080p BluRay REMUX AVC DTS-HD MA 5.1"),
                        dir("s4", "第 4 季 - 1080p BluRay REMUX AVC DTS-HD MA 5.1"),
                        dir("s5", "第 5 季 - 1080p BluRay REMUX AVC DTS-HD MA 5.1")),
                "movie", list(video("El.Camino.A.Breaking.Bad.Movie.2019.1080p.BluRay.Remux.AVC.DTS-HD.MA.5.1-SONYHD.mkv")),
                "s1", list(video("Breaking Bad 1080p BluRay REMUX AVC DTS-HD MA 5.1 S01E01 - 第 1 集.mkv")),
                "s2", list(video("Breaking Bad 1080p BluRay REMUX AVC DTS-HD MA 5.1 S02E01 - 第 1 集.mkv")),
                "s3", list(video("Breaking Bad 1080p BluRay REMUX AVC DTS-HD MA 5.1 S03E01 - 第 1 集.mkv")),
                "s4", list(video("Breaking Bad 1080p BluRay REMUX AVC DTS-HD MA 5.1 S04E01 - 第 1 集.mkv")),
                "s5", list(video("Breaking Bad 1080p BluRay REMUX AVC DTS-HD MA 5.1 S05E01 - 第 1 集.mkv")));
        var verified = fixture(tree);
        assertEquals(URL, verified.client().resolveSeasonShareUrl(
                URL, 1, "✅✅✅绝命毒师（5季+电影）1080.REMUX蓝光原盘 英语中字【504G】",
                "绝命毒师", "绝命毒师 第一季", " Breaking Bad Season 1", null, 2008));
        verifyNoInteractions(verified.ai());

        var unrelatedCompanion = new java.util.HashMap<>(tree);
        unrelatedCompanion.put("movie", list(video("Other.Random.Film.2019.1080p.mkv")));
        var rejected = fixture(unrelatedCompanion);
        assertThrows(IllegalStateException.class, () -> rejected.client().resolveSeasonShareUrl(
                URL, 1, "✅✅✅绝命毒师（5季+电影）1080.REMUX蓝光原盘 英语中字【504G】",
                "绝命毒师", "绝命毒师 第一季", " Breaking Bad Season 1", null, 2008));
        verifyNoInteractions(rejected.ai());
    }

    @Test void liveProgramWithShortPeriodSourceAndTwoDatedCompanionsPasses() {
        var f = fixture(Map.of(
                "root", list(dir("dir", "K【日广!@里予!#土也!&图!@力口!#载!&中】")),
                "dir", list(
                        video("2026.12.20_正片加码第1期_4K.mp4"),
                        video("2026.12.20_第2期_4K.mp4"),
                        video("2026.12.19_第1期_4K.mp4"),
                        video("2026.11.18_特调小队在线翻牌网友提问.mp4"),
                        video("2026.11.05_密逃特调小队自驾奔赴旷野.mp4"))));
        var selected = f.client().resolveProgramShareUrl(
                URL, "旷野地图加载中（2026）【4K.高码率】【更1219期】", "旷野地图加载中", "旷野地图加载中",
                null, null, 2026);
        assertEquals(URL, selected.shareUrl());
        assertTrue(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test void obfuscatedDomesticSeriesWithNumberedEpisodesUsesBoundedAiFallbackAndRejectsUnknown() {
        var hdr = new java.util.ArrayList<String>();
        var sdr = new java.util.ArrayList<String>();
        for (int i = 1; i <= 12; i++) {
            hdr.add(video("%02d.mkv".formatted(i)));
            sdr.add(video("%02d.mkv".formatted(i)));
        }
        var tree = Map.of(
                "root", list(dir("series", "Y 雲X令")),
                "series", list(dir("hdr", "4K HDR 高码率"), dir("sdr", "4K SDR（全12集）")),
                "hdr", "[" + String.join(",", hdr) + "]",
                "sdr", "[" + String.join(",", sdr) + "]");
        var confirmed = fixture(tree);
        when(confirmed.ai().selectObfuscatedEpisodeScope(eq("云初令"), isNull(), isNull(), eq(2026), eq(1), any()))
                .thenReturn("obs0");
        assertEquals(URL + "#/list/share/series", confirmed.client().resolveSeasonShareUrl(
                URL, 1, "⭐⭐---【云初令】【已完结】【古装】---", "云初令", "云初令", null, null, 2026));
        verify(confirmed.ai()).selectObfuscatedEpisodeScope(eq("云初令"), isNull(), isNull(), eq(2026), eq(1),
                argThat(candidates -> candidates.size() == 1
                        && candidates.get(0).path().equals("/Y 雲X令")
                        && candidates.get(0).videoNames().size() == 8));

        var unknown = fixture(tree);
        when(unknown.ai().selectObfuscatedEpisodeScope(eq("云初令"), isNull(), isNull(), eq(2026), eq(1), any()))
                .thenReturn(null);
        assertThrows(IllegalStateException.class, () -> unknown.client().resolveSeasonShareUrl(
                URL, 1, "⭐⭐---【云初令】【已完结】【古装】---", "云初令", "云初令", null, null, 2026));
        verify(unknown.ai()).selectObfuscatedEpisodeScope(eq("云初令"), isNull(), isNull(), eq(2026), eq(1), any());
    }
}
