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
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkSeriesCollectionSelectionTest {
    private static final String URL = "https://pan.quark.cn/s/collection-fixture";
    private static final String CN = "唐朝诡事录";
    private static final String SECOND = "唐朝诡事录之西行";
    private static final String THIRD = "唐朝诡事录之长安";
    private static final String ENGLISH = "Strange Tales of Tang Dynasty";
    private static final String ALIASES = SECOND + " / " + THIRD + " / " + ENGLISH;
    private static final String SOURCE = "【全三部】《" + THIRD
            + "》1-3部(2025)【4K高码率】【国语中字】【奇幻/悬疑/古装】";
    private static final String UNVERIFIED = "no verified direct video scope";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Fixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai,
            Map<String, String> tree, Map<String, String> refreshed, RestTemplate rest, List<String> reads) { }

    private Fixture fixture(Map<String, String> input) {
        var tree = new HashMap<>(input);
        var refreshed = new HashMap<String, String>();
        var counts = new HashMap<String, Integer>();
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
            assertTrue(tree.containsKey(key), "Outside fixture scope: " + key);
            reads.add(key);
            int count = counts.merge(key, 1, Integer::sum);
            String content = count > 1 ? refreshed.getOrDefault(key, tree.get(key)) : tree.get(key);
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + content + "}}");
        });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        return new Fixture(new QuarkAutoSaveClient(builder, MAPPER, properties, ai), ai, tree, refreshed, rest, reads);
    }

    private static String directory(String fid, String name) {
        return MAPPER.createObjectNode().put("fid", fid).put("file_name", name).put("dir", true).toString();
    }

    private static String file(String name) {
        return MAPPER.createObjectNode().put("fid", "v-" + Math.abs(name.hashCode()))
                .put("file_name", name).put("dir", false).put("size", 1000).toString();
    }

    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }

    private static Map<String, String> verifiedParts() {
        return Map.of(
                "root", list(directory("first", CN + " (2022) 第1部"),
                        directory("second", SECOND + " (2024) 第2部"), directory("third", THIRD + " (2025) 第3部")),
                "first", list(file(CN + ".2022.S01E01.mkv")),
                "second", list(file("Strange.Tales.of.Tang.Dynasty.2024.S01E01.mkv")),
                "third", list(file(THIRD + ".2025.S01E01.mkv")));
    }

    private String resolve(Fixture f, String source) {
        return f.client().resolveSeasonShareUrl(URL, 1, source, CN, CN, CN, ALIASES, 2022);
    }

    private void rejected(Fixture f, String source) {
        assertTrue(assertThrows(IllegalStateException.class, () -> resolve(f, source)).getMessage().contains(UNVERIFIED));
        verifyNoInteractions(f.ai());
    }

    private void accepted(Fixture f, String source) {
        assertEquals(URL, resolve(f, source));
        verifyNoInteractions(f.ai());
        for (String key : f.tree().keySet()) assertEquals(2,
                f.reads().stream().filter(key::equals).count(), "Whole-share inventory was not rechecked: " + key);
    }

    @Test void explicitChineseArabicAndRangedPartCountsRequireProofWithoutChangingTheLegacySeasonBypass() {
        for (String title : List.of(CN + " 全三部", CN + " 全3部", CN + " 1-3部", CN + " 一至三部")) {
            assertTrue(SeasonSearchUtils.requiresSeriesCollectionVerification(title));
            assertFalse(SeasonSearchUtils.isCollectionResource(title));
            assertEquals(Set.of(1, 2, 3), SeasonSearchUtils.seriesCollectionSeasons(title));
        }
        assertFalse(SeasonSearchUtils.requiresSeriesCollectionVerification("单身即地狱（5季合）"));
        assertTrue(SeasonSearchUtils.isCollectionResource("单身即地狱（5季合）"));
    }

    @Test void explicitPartsStillRequireProofWhenTheyAlsoSayCollection() {
        for (String title : List.of(CN + " 全三部合集", CN + " 1-3部合集")) {
            assertTrue(SeasonSearchUtils.isCollectionResource(title));
            assertTrue(SeasonSearchUtils.requiresSeriesCollectionVerification(title));
            var f = fixture(Map.of("root", list()));
            rejected(f, title);
            assertEquals(List.of("root"), f.reads());
        }
    }

    @Test void bareTwoSeasonsDoesNotAdvertiseFirstAndSecondSeasonCoverage() {
        assertTrue(SeasonSearchUtils.requiresSeriesCollectionVerification(CN + " 两季"));
        assertTrue(SeasonSearchUtils.seriesCollectionSeasons(CN + " 两季").isEmpty());
        assertFalse(SeasonSearchUtils.requiresSeriesCollectionVerification(CN + " 第二季"));
        assertFalse(SeasonSearchUtils.requiresSeriesCollectionVerification(CN + " S02"));
        assertEquals(Set.of(2, 3), SeasonSearchUtils.seriesCollectionSeasons(CN + " 2-3部"));
        for (String title : List.of(CN + " 3-1部", CN + " 全100部", CN + " 100-103部")) {
            assertTrue(SeasonSearchUtils.seriesCollectionSeasons(title).isEmpty());
            assertFalse(SeasonSearchUtils.requiresSeriesCollectionVerification(title));
        }
    }

    @Test void keepsTheRequestedSingleInfernoFiveSeasonCollectionAtItsOriginalScope() {
        var f = fixture(Map.of());
        assertEquals(URL, f.client().resolveSeasonShareUrl(URL, 4, "单身即地狱（5季合）", "单身即地狱",
                "单身即地狱第四季", null, null, null));
        verifyNoInteractions(f.rest(), f.ai());
    }

    @Test void verifiesAllThreeFormalAliasesDespiteLaterPartsUsingTheirOwnLocalS01() {
        accepted(fixture(verifiedParts()), CN + " 全三部");
    }

    @Test void acceptsTheRealCandidateTitleFormatWithACompleteSyntheticVideoCollection() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("outer", tree.remove("root"));
        tree.put("root", list(directory("outer", "54-" + SOURCE)));
        accepted(fixture(tree), SOURCE);
    }

    @Test void acceptsACompleteExplicitPartCollectionAlsoLabelledAsACollection() {
        accepted(fixture(verifiedParts()), CN + " 全三部合集");
    }

    @Test void verifiesTheActualPartsInsteadOfInventingCoverageFromBareTwoSeasons() {
        var f = fixture(Map.of("root", list(directory("first", CN + " (2022) S01"), directory("second", CN + " (2024) S02")),
                "first", list(file(CN + ".S01E01.mkv")), "second", list(file(CN + ".S02E01.mkv"))));
        accepted(f, CN + " 两季");
    }

    @Test void bareTwoSeasonsContainingOnlyTheSecondAndThirdCannotBecomeTheFirstSeason() {
        rejected(fixture(Map.of("root", list(directory("second", CN + " (2024) S02"), directory("third", CN + " (2025) S03")),
                "second", list(file(CN + ".S02E01.mkv")), "third", list(file(CN + ".S03E01.mkv")))), CN + " 两季");
    }

    @Test void anExplicitRangeExcludingTheTargetIsRejectedBeforeAnyDirectoryOrAiCall() {
        var f = fixture(verifiedParts());
        rejected(f, CN + " 2-3部");
        verifyNoInteractions(f.rest());
    }

    @Test void aSecondSeasonTargetStillKeepsTheEntireVerifiedSecondAndThirdPartRange() {
        var f = fixture(Map.of("root", list(directory("second", CN + " (2024) S02"), directory("third", CN + " (2025) S03")),
                "second", list(file(CN + ".S02E01.mkv")), "third", list(file(CN + ".S03E01.mkv"))));
        assertEquals(URL, f.client().resolveSeasonShareUrl(URL, 2, CN + " 2-3部", CN, CN, CN, ALIASES, 2024));
        verifyNoInteractions(f.ai());
    }

    @Test void onlyLaterAliasLocalFirstSeasonsCannotProveTheOriginal2022FirstSeason() {
        rejected(fixture(Map.of("root", list(directory("second", SECOND + " (2024) 第2部"),
                        directory("third", THIRD + " (2025) 第3部")),
                "second", list(file(SECOND + ".S01E01.mkv")), "third", list(file(THIRD + ".S01E01.mkv")))), SOURCE);
    }

    private Fixture torrentOnlyEarlierParts(int latestVideoCount) {
        var latest = new ArrayList<String>();
        latest.add(file(THIRD + " (2025) 全40集.torrent"));
        latest.add(directory("first", CN + " (2022) 第一部"));
        latest.add(directory("second", SECOND + " (2024) 第二部"));
        for (int index = 1; index <= latestVideoCount; index++) latest.add(file(THIRD + ".2025.S01E" + index + ".mkv"));
        return fixture(Map.of("root", list(directory("outer", SOURCE)), "outer", "[" + String.join(",", latest) + "]",
                "first", list(file(CN + " (2022) S01 全36集.torrent")),
                "second", list(file(SECOND + " (2024) 全40集.torrent"))));
    }

    @Test void threeTorrentFilesAreNotAThreePartVideoCollection() {
        rejected(torrentOnlyEarlierParts(0), SOURCE);
    }

    @Test void twentyFourLatestVideosDoNotTurnTheEarlierTorrentFoldersIntoFirstSeasonVideos() {
        rejected(torrentOnlyEarlierParts(24), SOURCE);
    }

    @Test void fortyLatestVideosDoNotTurnTheEarlierTorrentFoldersIntoFirstSeasonVideos() {
        rejected(torrentOnlyEarlierParts(40), SOURCE);
    }

    @Test void duplicatePrimaryFirstSeasonWithKnownAndUnknownYearIsStillOnlyOnePart() {
        rejected(fixture(Map.of("root", list(directory("first", CN + " (2022) S01"), directory("duplicate", CN + " S01")),
                "first", list(file(CN + ".S01E01.mkv")), "duplicate", list(file(CN + ".S01E02.mkv")))), CN + " 全三部");
    }

    @Test void aTrueOlderRemakeCannotJoinTheVerifiedOriginalCollection() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("root", list(directory("first", CN + " (2022) 第1部"), directory("second", SECOND + " (2024) 第2部"),
                directory("third", THIRD + " (2025) 第3部"), directory("remake", CN + " (2006) S01")));
        tree.put("remake", list(file(CN + ".S01E01.mkv")));
        rejected(fixture(tree), SOURCE);
    }

    @Test void anUnrelatedVideoInAnyNonTargetPartRejectsTheWholeShareWithoutAi() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("second", list(file(SECOND + ".S01E01.mkv"), file("Other.Show.S01E02.mkv")));
        rejected(fixture(tree), SOURCE);
    }

    @Test void anArbitraryMotherTitleDerivativeIsNotAFormalSeriesAlias() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("root", list(directory("first", CN + " (2022) 第1部"), directory("unknown", CN + "之无关剧 (2024) 第2部")));
        tree.remove("second");
        tree.remove("third");
        tree.put("unknown", list(file(CN + "之无关剧.S01E01.mkv")));
        rejected(fixture(tree), CN + " 全三部");
    }

    @Test void anUnknownDerivativeInTheSourceHeaderIsRejectedBeforeAnyDirectoryRead() {
        var f = fixture(verifiedParts());
        rejected(f, "【全三部】《" + CN + "之无关剧》1-3部(2025)【4K高码率】");
        verifyNoInteractions(f.rest());
    }

    @Test void anUnknownDescriptionBlockIsKeptAndCannotBeSilentlyDiscarded() {
        var f = fixture(verifiedParts());
        rejected(f, CN + " 全三部【Other Show】");
        verifyNoInteractions(f.rest());
    }

    @Test void aNumberedSequelFilenameCannotMasqueradeAsTheOriginalFirstSeason() {
        var f = fixture(Map.of("root", list(directory("first", CN + " (2022) 第1部"), directory("second", CN + " (2024) 第2部")),
                "first", list(file(CN + "2.2022.S01E01.mkv")), "second", list(file(CN + ".S02E01.mkv"))));
        rejected(f, CN + " 全三部");
    }

    @Test void targetVideosWithoutAnyRealTargetYearEvidenceCannotProveTheFirstSeason() {
        rejected(fixture(Map.of("root", list(directory("first", CN + " 第1部"), directory("second", CN + " (2024) 第2部")),
                "first", list(file(CN + ".S01E01.mkv")), "second", list(file(CN + ".S02E01.mkv")))), CN + " 全三部");
    }

    @Test void missingTargetMetadataYearIsRejectedBeforeAnyDirectoryOrAiCall() {
        var f = fixture(verifiedParts());
        assertTrue(assertThrows(IllegalStateException.class, () -> f.client().resolveSeasonShareUrl(
                URL, 1, SOURCE, CN, CN, CN, ALIASES, null)).getMessage().contains(UNVERIFIED));
        verifyNoInteractions(f.rest(), f.ai());
    }

    @Test void aQualityWrapperAtDepthThreeInheritsTheVerifiedFirstPartIdentityAndYear() {
        var f = fixture(Map.of("root", list(directory("outer", "全三部")),
                "outer", list(directory("first", CN + " (2022) 第一部"), directory("second", SECOND + " (2024) 第二部")),
                "first", list(directory("quality", "4K")), "quality", list(file("E01.mkv")),
                "second", list(file("Strange.Tales.of.Tang.Dynasty.S01E01.mkv"))));
        accepted(f, SOURCE);
    }

    @Test void aLatestSeasonCollectionWrapperDoesNotDonateItsYearOrPartToEarlierLeaves() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("outer", tree.remove("root"));
        tree.put("root", list(directory("outer", THIRD + " (2025) 第三季 全三部")));
        accepted(fixture(tree), SOURCE);
    }

    @Test void preservesAnExistingShareFragmentAndNeverReadsOutsideTheOriginalScope() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("scope", tree.remove("root"));
        tree.put("root", list(directory("foreign", "Other Show")));
        var f = fixture(tree);
        String scoped = URL + "#/list/share/scope";
        assertEquals(scoped, f.client().resolveSeasonShareUrl(scoped, 1, SOURCE, CN, CN, CN, ALIASES, 2022));
        assertFalse(f.reads().contains("root"));
        assertEquals(2, f.reads().stream().filter("scope"::equals).count());
        verifyNoInteractions(f.ai());
    }

    @Test void changingAnyNonTargetPartDuringVerificationRejectsTheWholeShare() {
        var f = fixture(verifiedParts());
        f.refreshed().put("third", list(file("Other.Show.S01E01.mkv")));
        rejected(f, SOURCE);
        assertEquals(2, f.reads().stream().filter("third"::equals).count());
    }

    @Test void evenAnInitiallyEmptyNonTargetBranchMustStayUnchanged() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("root", list(directory("first", CN + " (2022) 第1部"), directory("second", SECOND + " (2024) 第2部"),
                directory("third", THIRD + " (2025) 第3部"), directory("empty", "字幕")));
        tree.put("empty", list());
        var f = fixture(tree);
        f.refreshed().put("empty", list(file("Other.Show.S01E01.mkv")));
        rejected(f, SOURCE);
        assertEquals(2, f.reads().stream().filter("empty"::equals).count());
    }

    @Test void renamingAnAncestorDuringTheInventoryRecheckRejectsTheWholeShare() {
        var f = fixture(verifiedParts());
        f.refreshed().put("root", list(directory("first", "Other Show (2022) 第1部"),
                directory("second", SECOND + " (2024) 第2部"), directory("third", THIRD + " (2025) 第3部")));
        rejected(f, SOURCE);
    }

    @Test void aDepthThreeDirectoryWithUnscannedChildrenNeverProvesTheEntireCollection() {
        var f = fixture(Map.of("root", list(directory("outer", "全三部")),
                "outer", list(directory("first", CN + " (2022) 第一部"), directory("second", SECOND + " (2024) 第二部")),
                "first", list(directory("quality", "4K")), "quality", list(file("E01.mkv"), directory("deep", "1080p")),
                "second", list(file(SECOND + ".S01E01.mkv"))));
        rejected(f, SOURCE);
        assertFalse(f.reads().contains("deep"));
    }

    @Test void moreThanSixtyFourDirectoriesIsAnIncompleteCollectionProof() {
        var tree = new HashMap<String, String>();
        var children = new ArrayList<String>();
        for (int index = 0; index < 65; index++) {
            String key = "d" + index;
            children.add(directory(key, CN + " (2022) 第一部"));
            tree.put(key, list(file(CN + ".S01E01.mkv")));
        }
        tree.put("root", "[" + String.join(",", children) + "]");
        var f = fixture(tree);
        rejected(f, SOURCE);
        assertEquals(64, f.reads().size());
    }

    @Test void aDirectoryCycleCannotProveTheWholeCollection() {
        rejected(fixture(Map.of("root", list(directory("first", CN + " (2022) 第一部")),
                "first", list(file(CN + ".S01E01.mkv"), directory("first", "4K")))), SOURCE);
    }

    @Test void aDuplicateDirectoryIdCannotProveTheWholeCollection() {
        rejected(fixture(Map.of("root", list(directory("first", CN + " (2022) 第一部"), directory("first", CN + " (2022) 第一部")),
                "first", list(file(CN + ".S01E01.mkv")))), SOURCE);
    }

    @Test void conflictingEpisodeSeasonMarkersRejectTheEntireCollectionWithoutAi() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("first", list(file(CN + ".2022.S01E01.S02E03.mkv")));
        rejected(fixture(tree), SOURCE);
    }

    @Test void aPrimarySecondPartAncestorCannotBeOverriddenByFirstSeasonVideos() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("root", list(directory("first", CN + " (2022) 第二部"), directory("second", SECOND + " (2024) 第二部"),
                directory("third", THIRD + " (2025) 第三部")));
        rejected(fixture(tree), SOURCE);
    }

    @Test void anInvalidHundredthPartCannotBeInferredAsTheOriginalFirstPart() {
        var tree = new HashMap<>(verifiedParts());
        tree.put("root", list(directory("first", CN + " (2022) 第100部"), directory("second", SECOND + " (2024) 第二部"),
                directory("third", THIRD + " (2025) 第三部")));
        rejected(fixture(tree), SOURCE);
    }

    @Test void theOrdinaryNonCollectionFirstSeasonYearGuardStaysStrictAndUsesNoAi() {
        var f = fixture(verifiedParts());
        assertTrue(assertThrows(IllegalStateException.class, () -> resolve(f, THIRD + " (2025) 全40集"))
                .getMessage().contains("first-season source year"));
        verifyNoInteractions(f.rest(), f.ai());
    }
}
