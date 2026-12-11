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
}
