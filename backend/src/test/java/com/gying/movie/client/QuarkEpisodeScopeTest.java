package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkEpisodeScopeTest {
    private static final String URL = "https://pan.quark.cn/s/fixture";
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Fixture(QuarkAutoSaveClient client, Map<String, String> changed, List<String> reads) { }

    @ParameterizedTest
    @ValueSource(strings = {"YUN  初   令", "yun出l", "@yun@chu@令", "Y 囩初囹(2)", "云初令"})
    void identifiesMixedPinyinAndHomophonesWithRealNumberedEpisodesInBothWorkflows(String label) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", label)), "series", numbered(1, 20, "%02d~4K.mp4")), qq);
            assertEquals(URL + "#/list/share/series", cloud(f, URL));
            assertTrue(f.reads().stream().filter("series"::equals).count() >= 2);
            if (qq) assertFalse(f.client().buildQqFilePlan(URL + "#/list/share/series", true).isEmpty());
        }
    }

    @Test
    void preservesAllQualityVersionsMissingEpisodeNotesAndSubtitles() {
        for (boolean qq : List.of(false, true)) {
            var files = new LinkedHashMap<String, String>();
            files.put("root", list(dir("series", "Y 囩初囹(2)")));
            files.put("series", list(dir("sdr", "4K SDR"), dir("hdr", "4K HDR 高码率"), dir("dv", "4K DV杜比视界 软字幕")));
            files.put("sdr", numbered(1, 19, "%02d.mkv"));
            files.put("hdr", numbered(1, 19, "%02d.mkv"));
            files.put("dv", list(IntStream.rangeClosed(3, 19).mapToObj(i -> video("dv" + i, "%02d.mkv".formatted(i))).toArray(String[]::new),
                    dir("missing", "缺02")));
            files.put("missing", "[]");
            var f = tree(files, qq);
            assertEquals(URL + "#/list/share/series", cloud(f, URL));
            for (String key : List.of("sdr", "hdr", "dv", "missing")) assertEquals(2, f.reads().stream().filter(key::equals).count());
        }
    }

    @Test
    void includesOpeningAndEndingOnlyBesideVerifiedMainEpisodes() {
        var f = tree(Map.of("root", list(dir("series", "yun出l")), "series", list(
                video("a", "01~4K.mp4"), video("b", "02~4K.mp4"), dir("extra", "片头尾")),
                "extra", list(video("opening", "片头.mp4"), video("ending", "片尾.mp4"))), false);
        assertEquals(URL + "#/list/share/series", cloud(f, URL));
        var extras = tree(Map.of("root", list(dir("series", "yun出l")), "series", list(dir("extra", "片头尾")),
                "extra", list(video("opening", "片头.mp4"), video("ending", "片尾.mp4"))), false);
        assertThrows(IllegalStateException.class, () -> cloud(extras, URL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"第二个信号", "第2个信号 (2026)", "第二个 xinhao"})
    void usesActualSecondSeasonForIndependentSequelWithoutForcingDefaultFirstSeason(String title) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("sequel", title)), "sequel", numbered(1, 5, "signal.s02e%02d.LDG.mp4")), qq);
            assertEquals(URL + "#/list/share/sequel", signal(f, URL));
        }
    }

    @Test
    void keepsBothSeasonsWhenCurrentSequelIsProvenWithinOriginalShareScope() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("requested", list(dir("series", "X 信号 全2季")), "series", list(
                    video("e1", "Signal.S02E01.2026.1080p.mkv"), video("e2", "Signal.S02E02.2026.1080p.mkv"),
                    dir("first", "S01 1080P蓝光原盘REMUX"), dir("second", "S02 4K")),
                    "first", numbered(1, 16, "Signal.S01E%02d.1080p.mkv"),
                    "second", numbered(1, 5, "s02e%02d.mp4")), qq);
            assertEquals(URL + "#/list/share/series", signal(f, URL + "#/list/share/requested"));
            assertFalse(f.reads().contains("root"));
            assertEquals(2, f.reads().stream().filter("first"::equals).count());
        }
    }

    @Test
    void verifiesEarlierKoreanReleaseAndItsSubtitleBranch() {
        var f = tree(Map.of("root", list(dir("series", "第二个信号 두번째 시그널 (2026)")),
                "series", list(video("e1", "Signal.S02E01.2026.1080p.mkv"), video("e2", "Signal.S02E02.2026.1080p.mkv"),
                        dir("old", "信号 시그널 (2016)")),
                "old", list(video("o1", "[UXN] 시그널.E01.UHDTV.60fps.mkv"), video("o2", "[UXN] 시그널.E02.UHDTV.60fps.mkv"), dir("sub", "sub")),
                "sub", list(file("s", "[UXN] 시그널.E01.chs.ass"))), false);
        assertEquals(URL + "#/list/share/series", signal(f, URL));
        assertEquals(2, f.reads().stream().filter("sub"::equals).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Signal.S01E%02d.2016.mp4", "Signal.S03E%02d.2026.mp4", "Other.Show.S02E%02d.2025.mp4"})
    void predecessorWrongSeasonAndWrongYearCannotSatisfyTheIndependentSequel(String pattern) {
        var f = tree(Map.of("root", list(dir("series", "第二个信号")), "series", numbered(1, 5, pattern)), false);
        assertThrows(IllegalStateException.class, () -> signal(f, URL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"YCL", "lingchuyun", "yunchuxin", "Different Show (2026)"})
    void rejectsInitialsMissingIdentityAndDifferentShowEvenWithCorrectSourceClaim(String label) {
        var f = tree(Map.of("root", list(dir("series", label)), "series", numbered(1, 19, "%02d~4K.mp4")), false);
        assertThrows(IllegalStateException.class, () -> cloud(f, URL));
    }

    @Test
    void knownEnglishTitleCannotBeOverriddenByAnUnrelatedRelease() {
        var f = tree(Map.of("root", list(dir("series", "月光骑士")), "series", numbered(1, 6, "Other.Show.S01E%02d.2026.mp4")), false);
        assertThrows(IllegalStateException.class, () -> f.client().resolveSeasonShareUrl(URL, 1,
                "月光骑士(2026)全6集", "月光骑士", "月光骑士", "Moon Knight", null, 2026));
    }

    @Test
    void rejectsChangedInventoryInAnyQualityBranchBeforeTransfer() {
        var f = tree(Map.of("root", list(dir("series", "@yun@chu@令")), "series", list(dir("quality", "4K SDR")),
                "quality", numbered(1, 19, "%02d.mkv")), false);
        f.changed().put("quality", numbered(1, 19, "Other.Show.S02E%02d.mkv"));
        var error = assertThrows(IllegalStateException.class, () -> cloud(f, URL));
        assertTrue(error.getMessage().contains("scope=CHANGED"), error.getMessage());
    }

    @Test
    void filtersSensitiveAndLauncherFilesInQqPlanAndRefusesUnfilteredTree() {
        var files = Map.of("root", list(dir("series", "@yun@chu@令")), "series", list(video("a", "01~4K.mp4"),
                video("b", "02~4K.mp4"), file("l", "install.exe"), file("blocked", "testblocked.txt")));
        var normal = tree(files, false);
        assertTrue(assertThrows(IllegalStateException.class, () -> cloud(normal, URL)).getMessage().contains("scope=UNSAFE"));
        var qq = tree(files, true);
        assertEquals(URL + "#/list/share/series", cloud(qq, URL));
        var plan = qq.client().buildQqFilePlan(URL + "#/list/share/series", true);
        String bits = plan.get("series").substring(plan.get("series").lastIndexOf(':') + 1);
        assertEquals(4, bits.length());
        assertEquals(2, bits.chars().filter(bit -> bit == '1').count());
    }

    @Test
    void refusesTwoIndependentVerifiedCopiesRatherThanSilentlyPickingOne() {
        var f = tree(Map.of("root", list(dir("a", "YUN 初 令"), dir("b", "@yun@chu@令")),
                "a", numbered(1, 19, "%02d.mkv"), "b", numbered(1, 19, "%02d.mkv")), false);
        assertThrows(IllegalStateException.class, () -> cloud(f, URL));
    }

    @Test
    void doesNotReadBeyondConfiguredDepthOrAcceptOversizePartialLists() {
        var f = tree(Map.of("root", list(dir("a", "@yun@chu@令")), "a", list(dir("b", "4K")),
                "b", list(dir("c", "HDR")), "c", list(dir("d", "SDR")), "d", numbered(1, 19, "%02d.mkv")), false);
        assertTrue(assertThrows(IllegalStateException.class, () -> cloud(f, URL)).getMessage().contains("scope=INCOMPLETE"));
        assertFalse(f.reads().contains("d"));
        var oversize = tree(Map.of("root", list(dir("series", "云初令")), "series", numbered(1, 513, "%03d.mkv")), false);
        assertTrue(assertThrows(IllegalStateException.class, () -> cloud(oversize, URL)).getMessage().contains("scope=INCOMPLETE"));
    }

    @Test
    void acceptsLiveYunChuLingCompletedTagWithoutSourceYearAndWithEpisodeCountQualityFolder() {
        for (boolean qq : List.of(false, true)) {
            var files = new LinkedHashMap<String, String>();
            files.put("root", list(dir("series", "Y 囩初囹(3)")));
            files.put("series", list(
                    dir("hdr", "4K HDR 高码率"),
                    dir("sdr", "4K SDR（全24集）"),
                    dir("dv", "4K DV杜比视界 软字幕")));
            files.put("hdr", numbered(1, 24, "%02d.mkv"));
            files.put("sdr", numbered(1, 24, "%02d.mkv"));
            files.put("dv", list(IntStream.rangeClosed(1, 19).mapToObj(i -> video("dv" + i, "%02d.mkv".formatted(i))).toArray(String[]::new),
                    video("dv2hard", "02 硬字幕.mkv")));
            var f = tree(files, qq);
            assertEquals(URL + "#/list/share/series", f.client().resolveSeasonShareUrl(
                    URL, 1, "⭐⭐---【云初令】【已完结】【古装】---", "云初令", "云初令", null, null, 2026));
            for (String key : List.of("hdr", "sdr", "dv")) assertEquals(2, f.reads().stream().filter(key::equals).count());
        }
    }

    @Test
    void acceptsLiveBuWeiRenZhiDeGuShiFinishedCountTagAndIdeographHomophone() {
        for (boolean qq : List.of(false, true)) {
            var entries = new ArrayList<String>();
            for (int i = 1; i <= 15; i++) entries.add(video("m" + i, "%02d 4K.mkv".formatted(i)));
            for (int i = 16; i <= 21; i++) entries.add(video("p" + i, "%02d 4K.mp4".formatted(i)));
            entries.add(file("doc", "资源文档.jpg"));
            var f = tree(Map.of(
                    "root", list(dir("series", "B 不為人知🉐古詩")),
                    "series", list(entries.toArray(String[]::new))), qq);
            assertEquals(URL + "#/list/share/series", f.client().resolveSeasonShareUrl(
                    URL, 1, "🔥🔥🔥不为人知的故事(2026)【21集完结】 [中国大陆] [爱情/犯罪] 汉语普通话分",
                    "不为人知的故事", "不为人知的故事", "那个不为人知的故事(剧版)", null, 2026));
            assertEquals(2, f.reads().stream().filter("series"::equals).count());
        }
    }

    private static String cloud(Fixture f, String url) {
        return f.client().resolveSeasonShareUrl(url, 1, "云初令(2026) 更至19集", "云初令", "云初令", null, null, 2026);
    }
    private static String signal(Fixture f, String url) {
        return f.client().resolveSeasonShareUrl(url, 1, "第二个信号(2026) 更至5集", "第二个信号", "第二个信号", "두번째 시그널", null, 2026);
    }
    private static Fixture tree(Map<String, String> directories, boolean qq) {
        var props = new ResourceHubProperties();
        props.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        var reads = new ArrayList<String>();
        var changed = new HashMap<String, String>();
        var count = new HashMap<String, Integer>();
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(inv -> {
            HttpEntity<?> request = inv.getArgument(1);
            String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
            String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
            assertTrue(directories.containsKey(key), "Unexpected or out-of-scope directory: " + key);
            reads.add(key);
            String list = count.merge(key, 1, Integer::sum) > 1 ? changed.getOrDefault(key, directories.get(key)) : directories.get(key);
            var entries = JSON.readTree(list);
            for (var item : entries) if (!item.path("dir").asBoolean(false)) ((com.fasterxml.jackson.databind.node.ObjectNode) item)
                    .put("fid", key + "-" + item.path("fid").asText());
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + entries + "}}");
        });
        var client = new QuarkAutoSaveClient(builder, JSON, props);
        return new Fixture(qq ? client.forQqTransfer("testblocked") : client, changed, reads);
    }
    private static String numbered(int first, int last, String format) {
        return list(IntStream.rangeClosed(first, last).mapToObj(i -> video(format + i, format.formatted(i))).toArray(String[]::new));
    }
    private static String dir(String id, String name) { return JSON.createObjectNode().put("fid", id).put("file_name", name).put("dir", true).toString(); }
    private static String file(String id, String name) { return JSON.createObjectNode().put("fid", Integer.toUnsignedString(id.hashCode())).put("file_name", name).put("dir", false).put("size", 100).toString(); }
    private static String video(String id, String name) { return file(id, name); }
    private static String list(String[] videos, String companion) {
        var entries = new ArrayList<>(List.of(videos)); entries.add(companion); return list(entries.toArray(String[]::new));
    }
    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }
}
