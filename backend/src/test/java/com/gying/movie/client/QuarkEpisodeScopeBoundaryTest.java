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
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

/** Adversarial source claims must not override contradictory video or title evidence. */
class QuarkEpisodeScopeBoundaryTest {
    private static final String URL = "https://pan.quark.cn/s/boundary-fixture";
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Fixture(QuarkAutoSaveClient client, List<String> reads) { }

    @ParameterizedTest
    @ValueSource(strings = {"云初令", "第二个信号"})
    void aUniformUnknownEnglishReleaseCannotBorrowTheChineseContainerIdentity(String title) {
        boolean sequel = title.equals("第二个信号");
        String format = sequel ? "Other.Show.S02E%02d.2026.1080p.mkv" : "Other.Show.S01E%02d.2026.1080p.mkv";
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", title)), "series", numbered(1, 5, format)), qq);
            assertThrows(IllegalStateException.class, () -> resolve(f, 1, title + "(2026)全5集", title,
                    sequel ? "두번째 시그널" : null));
        }
    }

    @Test
    void aLaterSeasonNeedsAtLeastOneActualOrAdvertisedSeasonMarker() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", "云初令")), "series", numbered(1, 19, "%02d~4K.mp4")), qq);
            assertThrows(IllegalStateException.class, () -> resolve(f, 4, "云初令(2026)更至19集", "云初令", null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOURCE", "DIRECTORY"})
    void anExplicitFourthSeasonCanVerifyOtherwiseGenericNumberedVideos(String marker) {
        for (boolean qq : List.of(false, true)) {
            String directory = "DIRECTORY".equals(marker) ? "云初令 第四季 (2026)" : "云初令";
            String source = "SOURCE".equals(marker) ? "云初令 第四季 (2026)更至19集" : "云初令(2026)更至19集";
            var f = tree(Map.of("root", list(dir("series", directory)), "series", numbered(1, 19, "%02d~4K.mp4")), qq);
            assertEquals(URL + "#/list/share/series", resolve(f, 4, source, "云初令", null));
            assertTrue(f.reads().stream().filter("series"::equals).count() >= 2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"云初令外传", "非云初令", "死亡信号", "第二个信号外传"})
    void aSubstantiveExtraTitleCannotMatchByContainingTheTargetName(String directory) {
        String title = directory.contains("信号") ? "第二个信号" : "云初令";
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", directory)), "series", numbered(1, 5,
                    title.contains("信号") ? "Signal.S02E%02d.2026.mkv" : "%02d.mkv")), qq);
            assertThrows(IllegalStateException.class, () -> resolve(f, 1, title + "(2026)全5集", title,
                    title.contains("信号") ? "두번째 시그널" : null));
        }
    }

    @Test
    void aSpinoffSourceClaimCannotBeAcceptedEvenWhenItsDirectoryAndCountAreConsistent() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", "云初令外传")), "series", numbered(1, 19, "%02d.mkv")), qq);
            assertThrows(IllegalStateException.class, () -> resolve(f, 1, "云初令外传(2026)全19集", "云初令", null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"第二次人生", "第二次也很美"})
    void anOrdinaryTitleStartingWithSecondDoesNotRequireSecondSeasonVideos(String title) {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("root", list(dir("series", title)), "series", numbered(1, 5, title + ".S01E%02d.2026.mkv")), qq);
            assertEquals(URL + "#/list/share/series", resolve(f, 1, title + "(2026)全5集", title, null));
        }
    }

    @Test
    void aProvenSequelPreservesItsEarlierSeasonAndAllCurrentQualityVersions() {
        for (boolean qq : List.of(false, true)) {
            var f = tree(Map.of("requested", list(dir("series", "第二个信号 두번째 시그널 (2026)")),
                    "series", list(video("second1", "Signal.S02E01.2026.1080p.mkv"),
                            video("second2", "Signal.S02E02.2026.1080p.mkv"),
                            dir("first", "信号 시그널 (2016)"), dir("quality", "S02 4K HDR")),
                    "first", numbered(1, 16, "Signal.S01E%02d.2016.mkv"),
                    "quality", numbered(1, 5, "s02e%02d.2026.mkv")), qq);
            String requested = URL + "#/list/share/requested";
            assertEquals(URL + "#/list/share/series", f.client().resolveSeasonShareUrl(requested, 1,
                    "第二个信号(2026)更至5集", "第二个信号", "第二个信号", "두번째 시그널", null, 2026));
            assertFalse(f.reads().contains("root"));
            for (String key : List.of("first", "quality")) assertEquals(2, f.reads().stream().filter(key::equals).count());
        }
    }

    private static String resolve(Fixture f, int season, String source, String title, String english) {
        return f.client().resolveSeasonShareUrl(URL, season, source, title, title, english, null, 2026);
    }

    private static Fixture tree(Map<String, String> directories, boolean qq) {
        var props = new ResourceHubProperties();
        props.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        var reads = new ArrayList<String>();
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(inv -> {
            HttpEntity<?> request = inv.getArgument(1);
            String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
            String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
            assertTrue(directories.containsKey(key), "Unexpected or out-of-scope directory: " + key);
            reads.add(key);
            var entries = JSON.readTree(directories.get(key));
            for (var item : entries) if (!item.path("dir").asBoolean(false))
                ((com.fasterxml.jackson.databind.node.ObjectNode) item).put("fid", key + "-" + item.path("fid").asText());
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + entries + "}}");
        });
        var client = new QuarkAutoSaveClient(builder, JSON, props);
        return new Fixture(qq ? client.forQqTransfer("testblocked") : client, reads);
    }

    private static String numbered(int first, int last, String format) {
        return list(IntStream.rangeClosed(first, last).mapToObj(i -> video("v" + i, format.formatted(i))).toArray(String[]::new));
    }
    private static String dir(String id, String name) {
        return JSON.createObjectNode().put("fid", id).put("file_name", name).put("dir", true).toString();
    }
    private static String video(String id, String name) {
        return JSON.createObjectNode().put("fid", id).put("file_name", name).put("dir", false).put("size", 100).toString();
    }
    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }
}
