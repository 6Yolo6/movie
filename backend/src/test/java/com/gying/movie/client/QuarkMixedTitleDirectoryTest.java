package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

/** Mixed Han/pinyin initials must identify the complete title before existing content checks apply. */
class QuarkMixedTitleDirectoryTest {
    private static final String URL = "https://pan.quark.cn/s/mixed-fixture";
    private static final String TITLE = "后会友期";
    private static final String SOURCE = "[综艺] 后会友期 (2026) 更新20261211期";
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Fixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai,
            Map<String, String> changed, List<String> reads) { }

    @ParameterizedTest
    @ValueSource(strings = {"后-H-Y期", "后-H-Y-期", "后-h-y-期", "后hY期", "【后－Ｈ－Ｙ－期】", "後-H-Y-期",
            "后-hui-you-期", "后-H-you-期", "后-hui-Y-期"})
    void acceptsTheCompleteMixedTitleInBothProgramWorkflows(String directory) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", directory)), "program", periods()), qq);
            var selected = program(f, URL);
            assertEquals(URL, selected.shareUrl());
            assertTrue(selected.recursive());
            assertEquals(2, f.reads().stream().filter("program"::equals).count());
            verifyNoInteractions(f.ai());
            if (qq) assertEquals(2, f.client().buildQqFilePlan(selected.shareUrl(), true).size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HHYQ", "H-H-Y-Q", "后-Y-H-期", "后-H-期", "后-H-Y-Y-期",
            "后-H-Y-期外传", "前-H-Y-期", "后-H-Y-期-后", "后-H-H-期"})
    void initialsAloneWrongOrderOmissionsAndExtraTitleTextDoNotBorrowIdentity(String directory) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", directory)), "program", periods()), qq);
            assertThrows(IllegalStateException.class, () -> program(f, URL), directory);
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void actual2806UsesTheMixedTitleChinesePeriodNumbersAndItsQualitySubdirectory() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y期")),
                    "program", list(video("e1", "2026.12.18-沉浸版第十期上-4K.mkv"),
                            video("e2", "2026.12.17-第10期上.mp4"), dir("uhd", "4K 超高清（戳）")),
                    "uhd", list(video("e3", "2026.10.30-第二期加更-4K.mkv"))), qq);
            var selected = f.client().resolveProgramShareUrl(URL,
                    "《后会友期》【2026】【更新至12.18期】沉浸版第 10 期+加更", TITLE, TITLE, TITLE, "I Miss You", 2026);
            assertEquals(URL, selected.shareUrl());
            assertTrue(selected.recursive());
            for (String key : List.of("root", "program", "uhd"))
                assertEquals(2, f.reads().stream().filter(key::equals).count(), key);
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void theSameAlignmentSupportsMixedTitlePrefixesOnRealProgramFilenames() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期")), "program", list(
                    video("e1", "后-H-Y-期.2026-12-11.第9期.4K.mp4"),
                    video("e2", "后-h-y-期.2026-12-10.加更版.4K.mp4"))), qq);
            assertEquals(URL, program(f, URL).shareUrl());
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void aVerifiedMixedAncestorKeepsAllEditionsAndSubtitleBranches() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期")),
                    "program", list(dir("sdr", "4K SDR"), dir("hdr", "4K HDR"), dir("sub", "字幕")),
                    "sdr", periods(), "hdr", list(video("e3", "2026-12-11_第9期上_4K.mp4"),
                            video("e4", "2026-12-11_第9期下_4K.mp4")),
                    "sub", list(file("s1", "后会友期.第9期.ass"))), qq);
            var selected = program(f, URL);
            assertEquals(URL, selected.shareUrl());
            assertTrue(selected.recursive());
            for (String key : List.of("root", "program", "sdr", "hdr", "sub"))
                assertEquals(2, f.reads().stream().filter(key::equals).count(), key);
            if (qq) assertEquals(5, f.client().buildQqFilePlan(selected.shareUrl(), true).size());
        }
    }

    @Test
    void seasonScopedEpisodesReuseTheMixedTitleProofAndKeepTheirSeasonConstraint() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期 S02 (2026)")),
                    "program", list(video("e1", "s02e01.4K.mp4"), video("e2", "s02e02.4K.mp4"))), qq);
            assertEquals(URL + "#/list/share/program", season(f));
            verifyNoInteractions(f.ai());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-12-11_第9期.mp4", "2026-02-30_第9期.mp4",
            "Other.Show.2026-12-11.第9期.mp4", "2026-12-11.S02E01.第9期.mp4"})
    void titleRecognitionNeverOverridesWrongYearInvalidDatesOtherShowsOrSeasons(String video) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期")), "program", list(
                    video("good", "2026-12-11_第9期_4K.mp4"), video("bad", video))), qq);
            assertThrows(IllegalStateException.class, () -> program(f, URL), video);
            verifyNoInteractions(f.ai());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026.12.10-第9期上(1).mp4", "2026.11.05-第4期上-4K(2).mp4",
            "2026.12.18-沉浸版第十期上-4K(1).mkv", "2026.12.15-真心话 许飞-4K.mkv",
            "2026.12.15-真心话 厉娜-4K.mkv", "2026.12.15-真心话：许飞｜我找到了答案.mp4",
            "2026.12.15-真心话：厉娜｜这段旅程的我.mp4"})
    void actualCopySuffixesAndDatedTruthEditionsKeepTheirOriginalFiles(String name) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y期")), "program", list(
                    video("regular", "2026.12.10-第9期上-4K.mp4"), video("edition", name))), qq);
            var selected = program(f, URL);
            assertEquals(URL, selected.shareUrl());
            assertTrue(selected.recursive());
            assertEquals(2, f.reads().stream().filter("program"::equals).count());
            if (qq) {
                String plan = f.client().buildQqFilePlan(URL, true).get("program");
                assertEquals("11", plan.substring(plan.lastIndexOf(':') + 1));
            }
            verifyNoInteractions(f.ai());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"真心话 许飞-4K.mkv", "真心话：许飞｜我找到了答案.mp4",
            "2026.12.15-真心话：许飞｜《其他节目》.mp4", "2026.12.15-真心话：许飞｜S02E01.mp4",
            "2026.12.15-真心话 这个名字超过四个字-4K.mkv", "2025.12.15-真心话 许飞-4K.mkv",
            "2026.12.15-S02E01-第9期上(1).mp4", "2026.12.15-第9期上-Other.Show(2).mp4",
            "2026.12.15-第9期上(100).mp4", "2026.12.15-第9期(1)上.mp4"})
    void copyAndTruthEditionRecognitionRetainsDateIdentityAndSeasonBoundaries(String name) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y期")), "program", list(
                    video("regular", "2026.12.10-第9期上-4K.mp4"), video("invalid", name))), qq);
            assertThrows(IllegalStateException.class, () -> program(f, URL), name);
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void aMixedDirectoryCannotMakeTheWrongSeasonIntoTheRequestedSecondSeason() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期 S02 (2026)")),
                    "program", list(video("e1", "s01e01.4K.mp4"), video("e2", "s01e02.4K.mp4"))), qq);
            assertThrows(IllegalStateException.class, () -> season(f));
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void preservesTheOriginalSubpathAndChecksAllSelectedInventoriesAgain() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("requested", list(dir("program", "后-H-Y-期")), "program", periods()), qq);
            String anchor = URL + "#/list/share/requested";
            assertEquals(anchor, program(f, anchor).shareUrl());
            assertFalse(f.reads().contains("root"));
            assertEquals(2, f.reads().stream().filter("requested"::equals).count());
            assertEquals(2, f.reads().stream().filter("program"::equals).count());
        }
    }

    @Test
    void aChangedMixedTitleAncestorStopsBeforeAnyTransferEvenWhenEpisodesStayTheSame() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("program", "后-H-Y-期")), "program", periods()), qq);
            f.changed().put("root", list(dir("program", "Other Show")));
            assertThrows(IllegalStateException.class, () -> program(f, URL));
            assertTrue(f.reads().stream().filter("root"::equals).count() >= 2);
            verifyNoInteractions(f.ai());
        }
    }

    @Test
    void qqFilteringStillExcludesLaunchersAndConfiguredSensitiveFilesAfterTitleRecognition() {
        var f = tree(Map.of("root", list(dir("program", "后-H-Y-期")), "program", list(
                video("e1", "2026-12-11_第9期_4K.mp4"), video("e2", "2026-12-10_第8期_4K.mp4"),
                file("launcher", "install.exe"), file("blocked", "fixtureblocked.txt"))), true);
        var selected = program(f, URL);
        String plan = f.client().buildQqFilePlan(selected.shareUrl(), true).get("program");
        String bits = plan.substring(plan.lastIndexOf(':') + 1);
        assertEquals(4, bits.length());
        assertEquals(2, bits.chars().filter(bit -> bit == '1').count());
    }

    private static QuarkAutoSaveClient.MovieShareSelection program(Fixture f, String url) {
        return f.client().resolveProgramShareUrl(url, SOURCE, TITLE, TITLE, null, "I Miss You", 2026);
    }
    private static String season(Fixture f) {
        return f.client().resolveSeasonShareUrl(URL, 2, "后会友期 第2季 (2026) 更至2集", TITLE,
                TITLE, null, "I Miss You", 2026);
    }
    private static Fixture tree(Map<String, String> source, boolean qq) {
        var properties = new ResourceHubProperties(); properties.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class); var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        var counts = new HashMap<String, Integer>(); var changed = new HashMap<String, String>();
        var reads = new ArrayList<String>();
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(call -> {
            HttpEntity<?> request = call.getArgument(1);
            String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
            String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
            assertTrue(source.containsKey(key), "Unexpected or out-of-scope fixture request: " + key);
            reads.add(key);
            String entries = counts.merge(key, 1, Integer::sum) > 1 ? changed.getOrDefault(key, source.get(key)) : source.get(key);
            var list = JSON.readTree(entries);
            for (var item : list) if (!item.path("dir").asBoolean(false))
                ((com.fasterxml.jackson.databind.node.ObjectNode) item).put("fid", key + "-" + item.path("fid").asText());
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + list + "}}");
        });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        var client = new QuarkAutoSaveClient(builder, JSON, properties, ai);
        return new Fixture(qq ? client.forQqTransfer("fixtureblocked") : client, ai, changed, reads);
    }
    private static String periods() {
        return list(video("e1", "2026-12-11_第9期_4K.mp4"), video("e2", "2026-12-10_加更版_4K.mp4"));
    }
    private static String dir(String id, String name) {
        return JSON.createObjectNode().put("fid", id).put("file_name", name).put("dir", true).toString();
    }
    private static String video(String id, String name) { return file(id, name); }
    private static String file(String id, String name) {
        return JSON.createObjectNode().put("fid", id).put("file_name", name).put("dir", false).put("size", 1000).toString();
    }
    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }
}
