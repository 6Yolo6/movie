package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.ResourceHubProperties;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkEnglishMovieSelectionTest {
    private static final String SOURCE = "https://pan.quark.cn/s/fixture";
    private static final String TARGET = SOURCE + "#/list/share/movie";
    private static final String SECOND = SOURCE + "#/list/share/second";
    private static final String SOURCE_TITLE = "以他人之名 (2026) 4K 中文字幕";
    private static final String UHD = "Proxies.2026.2160p.NF.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265.mkv";
    private static final String HD = "Proxies 2026 1080p NF WEB-DL DUAL DDP5 1 Atmos H 264-FLUX.mkv";
    private static final String FALL_GUY_SOURCE = "特技狂人 (2024) 4K HDR 中字";
    private static final String SUBTITLED_SOURCE = "【动作】·特技狂人 (2024) 4K HDR & Dv 中字外挂字幕";
    private static final String EDITION_FOLDER = "特q技q狂q人 (2024) 4K HDR & Dv";
    private static final String DATED_FOLDER = EDITION_FOLDER + "【2025-01-15】";
    private static final String ENCODING = ".2024.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-TEST";
    private static final String SHORT_VIDEO = "T.F.G" + ENCODING + ".mkv";
    private static final String LONG_SUBTITLE = "The.Fall.Guy" + ENCODING + ".srt";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Stream<Arguments> actualDirectories() {
        return Stream.of("y他人之名（2026）", "以他人之", "以.他.人.之.名（2026）NF DV&HDR", "Y 以他人之名（2026）")
                .flatMap(name -> Stream.of(Arguments.of(name, false), Arguments.of(name, true)));
    }

    @ParameterizedTest
    @MethodSource("actualDirectories")
    void matchesActualEnglishReleaseAndRetainsBothQualityVersions(String directory, boolean qq) {
        Fixture f = new Fixture(SOURCE, directory, List.of(UHD, HD));
        var result = f.client(qq).resolveMovieShareUrl(SOURCE, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L);
        assertEquals(TARGET, result.shareUrl());
        assertTrue(result.recursive());
        verify(f.tmdb, times(1)).fetchEnglishMovie(1623160L);
        assertTrue(f.reads.getOrDefault(TARGET, 0) >= 2, "The selected video inventory must be checked again");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Other.Movie.2026.2160p.mkv",
            "Proxies.2026.2160p.mkv|Other.Movie.2026.1080p.mkv",
            "Proxies.2025.2160p.mkv"
    })
    void rejectsSameYearOtherFilmMixedPrefixesAndWrongReleaseYear(String videos) {
        Fixture f = new Fixture(SOURCE, "以他人之", List.of(videos.split("\\|")));
        assertThrows(IllegalStateException.class, () -> f.client(false).resolveMovieShareUrl(
                SOURCE, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "original_title", "release_date", "title"})
    void metadataMustConfirmSameIdentityYearOriginalTitleAndEnglishRelease(String changedField) {
        Fixture f = new Fixture(SOURCE, "以他人之", List.of(UHD));
        ObjectNode details = metadata();
        switch (changedField) {
            case "id" -> details.put("id", 1623161);
            case "original_title" -> details.put("original_title", "Otro titulo");
            case "release_date" -> details.put("release_date", "2025-12-11");
            case "title" -> details.put("title", "Another Film");
            default -> throw new AssertionError(changedField);
        }
        when(f.tmdb.fetchEnglishMovie(1623160L)).thenReturn(details);
        assertThrows(IllegalStateException.class, () -> f.client(false).resolveMovieShareUrl(
                SOURCE, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L));
    }

    @Test
    void metadataFailureExplainsUnavailableEvidenceRatherThanMissingVideos() {
        Fixture f = new Fixture(SOURCE, "以他人之", List.of(UHD));
        when(f.tmdb.fetchEnglishMovie(1623160L)).thenThrow(new IllegalStateException("TMDB request timed out"));
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> f.client(false).resolveMovieShareUrl(
                SOURCE, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L));
        assertTrue(failure.getMessage().contains("scope=METADATA_UNAVAILABLE"));
    }

    @Test
    void metadataTimeoutStillAllowsTheExistingEligibleDirectoryAiFallback() {
        QuarkMovieDirectoryAiClient ai = mock(QuarkMovieDirectoryAiClient.class);
        Fixture f = new Fixture(SOURCE, "以他人之（2026）", List.of("HDR.2026.2160p.mkv"), ai);
        when(f.tmdb.fetchEnglishMovie(1623160L)).thenThrow(new IllegalStateException("TMDB request timed out"));
        when(ai.select(eq("以他人之名"), eq("En nombre de otro"), org.mockito.ArgumentMatchers.isNull(),
                eq(2026), eq(1), org.mockito.ArgumentMatchers.anyList())).thenReturn("d0");
        var selected = f.client(false).resolveMovieShareUrl(SOURCE, "以他人之名", "En nombre de otro", null,
                2026, SOURCE_TITLE, 1623160L);
        assertEquals(TARGET, selected.shareUrl());
        verify(f.tmdb).fetchEnglishMovie(1623160L);
        verify(ai).select(eq("以他人之名"), eq("En nombre de otro"), org.mockito.ArgumentMatchers.isNull(),
                eq(2026), eq(1), org.mockito.ArgumentMatchers.anyList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aShareSubpathIsNeverExpandedToItsParent(boolean qq) {
        String anchor = SOURCE + "#/list/share/requested";
        Fixture f = new Fixture(anchor, "以他人之", List.of(UHD));
        var result = f.client(qq).resolveMovieShareUrl(anchor, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L);
        assertEquals(TARGET, result.shareUrl());
        assertFalse(f.reads.containsKey(SOURCE), "The source's parent is outside the requested scope");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void videoInventoryChangingAfterMetadataLookupStopsSelection(boolean qq) {
        Fixture f = new Fixture(SOURCE, "以他人之", List.of(UHD));
        f.changeOnReread = TARGET;
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> f.client(qq).resolveMovieShareUrl(
                SOURCE, "以他人之名", "En nombre de otro", null, 2026, SOURCE_TITLE, 1623160L));
        assertTrue(failure.getMessage().toLowerCase(java.util.Locale.ROOT).contains("changed"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void datedSourceAndFullMovieStemsWithoutAFileYearKeepBothVersionsAtRoot(boolean qq) {
        Fixture f = new Fixture(SOURCE, "unused", List.of("The.Fall.Guy.2160p.WEB-DL.HDR.H265.mkv", "特技狂人.1080p.mp4"));
        f.tree.put(SOURCE, f.tree.remove(TARGET));
        var client = f.client(qq);
        var result = client.resolveMovieShareUrl(SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE);
        assertEquals(SOURCE, result.shareUrl());
        assertFalse(result.recursive());
        assertEquals(2, f.reads.get(SOURCE));
        if (qq) assertTrue(client.buildQqFilePlan(result.shareUrl(), result.recursive()).get("0").endsWith(":11"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"特.J.狂.R (2024) 4K HDR", "特-ji-狂-ren 4K 中字"})
    void aFullyAlignedMixedTitleCanIdentifyOnlyItsOwnQualityVideos(String directory) {
        Fixture f = new Fixture(SOURCE, directory, List.of("4K.HDR.mkv", "1080p.mp4"));
        var client = f.client(true);
        var result = client.resolveMovieShareUrl(SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE);
        assertEquals(TARGET, result.shareUrl());
        assertTrue(result.recursive());
        assertEquals(2, f.reads.get(SOURCE));
        assertEquals(2, f.reads.get(TARGET));
        assertTrue(client.buildQqFilePlan(result.shareUrl(), result.recursive()).get("movie").endsWith(":11"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TJkR", "特.J.狂", "特.J.狂.T", "冒牌特.J.狂.R", "特.J.狂.R 2", "特.J.狂.R (2023)",
            "特.J.狂.R S02", "特.J.狂.R 合集", "4K HDR"})
    void aMatchingSearchResultCannotSupplyTheMissingOrContradictoryMovieIdentity(String directory) {
        Fixture f = new Fixture(SOURCE, directory, List.of("4K.HDR.mkv"));
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"The.Fall.Guy.2.4K.mkv", "The.Fall.Guy.S01E01.mkv", "The.Fall.Guy.Returns.4K.mkv",
            "Other.Movie.2024.mkv", "Other.Movie.mkv", "预告片.mkv", "4K.2023.mkv"})
    void aSecondUnverifiedVideoBlocksTheWholeLeaf(String other) {
        Fixture f = new Fixture(SOURCE, "特.J.狂.R", List.of("The.Fall.Guy.2160p.mkv", other));
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"特技狂人 4K", "其他电影 (2024)", "特技狂人 (2024) 合集"})
    void undatedMovieVideosRequireAnIndependentMatchingDatedSource(String sourceTitle) {
        Fixture f = new Fixture(SOURCE, "4K", List.of("The.Fall.Guy.HDR.mkv"));
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, sourceTitle));
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE, TARGET})
    void changedAncestorOrLeafStopsTheQqFilePlan(String changed) {
        Fixture f = new Fixture(SOURCE, "特.J.狂.R 4K", List.of("4K.HDR.mkv"));
        f.changeOnReread = changed;
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE));
        assertEquals("QUARK_FILE_PLAN_CHANGED", failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"1917,1917,2019,1917", "银翼杀手2049,Blade Runner 2049,2017,Blade.Runner.2049"})
    void aYearInTheMovieTitleRemainsDistinctFromAnOmittedOrContradictoryReleaseYear(
            String titleCn, String titleEn, int year, String stem) {
        String sourceTitle = titleCn + " (" + year + ")";
        Fixture valid = new Fixture(SOURCE, "[4K]", List.of(stem + ".2160p.mkv"));
        assertEquals(TARGET, valid.client(true).resolveMovieShareUrl(
                SOURCE, titleCn, titleEn, null, year, sourceTitle).shareUrl());
        Fixture wrong = new Fixture(SOURCE, "[4K]", List.of(stem + ".2020.2160p.mkv"));
        assertThrows(IllegalStateException.class, () -> wrong.client(true).resolveMovieShareUrl(
                SOURCE, titleCn, titleEn, null, year, sourceTitle));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNamedReleaseProvesTheMatchingBitDepthAndEmbeddedSubtitleEdition(boolean qq) {
        var files = List.of("2026.2160p.10bit.DD5.1.H265【内封中英双字】.mkv",
                "Avengers.Doomsday.2026.1080p.WEBRip.x264.mp4");
        Fixture f = new Fixture(SOURCE, "F 影·联 五", files);
        var selection = f.client(qq).resolveMovieShareUrl(SOURCE, "复仇者联盟5", "Avengers: Doomsday",
                null, 2026, "复仇者联盟5 1080P 4K/2160P 简体字幕");
        assertEquals(TARGET, selection.shareUrl());
        assertEquals(2, f.reads.get(TARGET));
        assertEquals(2, f.reads.get(SOURCE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Other.Movie.2026.2160p.10bit.DD5.1.H265【内封中英双字】.mkv",
            "2025.2160p.10bit.DD5.1.H265【内封中英双字】.mkv", "2026.S01E01.2160p.10bit.mkv",
            "2026.2160p.10bit.内封其他片.mkv", "2026.2160p.Bit10bit.内封中英双字.mkv"})
    void bitDepthAndSubtitleLabelsCannotCoverAConflict(String other) {
        Fixture f = new Fixture(SOURCE, "F 影·联 五", List.of(other, "Avengers.Doomsday.2026.1080p.mkv"));
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(SOURCE,
                "复仇者联盟5", "Avengers: Doomsday", null, 2026, "复仇者联盟5 1080P 4K"));
    }

    @Test
    void audioMarkersAreRemovedOnlyWhenSeparateFromEnglishMovieWords() {
        String sourceTitle = "五月魔女 (2002)";
        Fixture valid = new Fixture(SOURCE, "[1080p]", List.of("May.DD5.1.1080p.mkv"));
        assertEquals(TARGET, valid.client(true).resolveMovieShareUrl(
                SOURCE, "五月魔女", "May", null, 2002, sourceTitle).shareUrl());
        Fixture other = new Fixture(SOURCE, "[1080p]", List.of("Maddy.1080p.mkv"));
        assertThrows(IllegalStateException.class, () -> other.client(true).resolveMovieShareUrl(
                SOURCE, "五月魔女", "May", null, 2002, sourceTitle));
    }

    @Test
    void twoIndependentlyIdentifiedEditionsKeepBothDirectoriesAndRecheckAllThreeInventories() {
        Fixture f = new Fixture(SOURCE, "特·J·狂·R [4K HDR]", List.of("4K.HDR.mkv"));
        f.addSibling("The·Fall·Guy [1080p]", "1080p.mp4");
        var client = f.client(true);
        var result = client.resolveMovieShareUrl(SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE);
        assertEquals(SOURCE, result.shareUrl());
        assertTrue(result.recursive());
        assertEquals(Map.of(SOURCE, 2, TARGET, 2, SECOND, 2), f.reads);
        var plan = client.buildQqFilePlan(result.shareUrl(), result.recursive());
        assertEquals(java.util.Set.of("0", "movie", "second"), plan.keySet());
        assertTrue(plan.get("0").endsWith(":11"));
    }

    @Test
    void theOtherDirectoryCannotBorrowIdentityFromAVerifiedFilm() {
        Fixture f = new Fixture(SOURCE, "[4K HDR]", List.of("The.Fall.Guy.2160p.mkv"));
        f.addSibling("[1080p]", "Other.Movie.2024.mp4");
        var client = f.client(true);
        var result = client.resolveMovieShareUrl(SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE);
        assertEquals(TARGET, result.shareUrl());
        assertEquals(java.util.Set.of("movie"), client.buildQqFilePlan(result.shareUrl(), result.recursive()).keySet());
    }

    @ParameterizedTest
    @ValueSource(strings = {"4K.mkv", "The.Fall.Guy.S01E02.mkv", "The.Fall.Guy.2023.mkv", "Other.Movie.2024.mkv"})
    void aCompleteThreeDirectoryScanStillNeedsRealTitleSeasonAndYearEvidence(String secondVideo) {
        Fixture f = new Fixture(SOURCE, "[4K HDR]", List.of("2160p.mkv"));
        f.addSibling("[1080p]", secondVideo);
        var failure = assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, FALL_GUY_SOURCE));
        assertEquals(Map.of(SOURCE, 1, TARGET, 1, SECOND, 1), f.reads);
        if (secondVideo.equals("4K.mkv")) {
            var review = ((QuarkAutoSaveClient.DirectoryFailure) failure).review();
            assertEquals("IDENTITY", review.get("reason"));
            assertEquals(3, review.get("visited"));
            assertEquals(true, review.get("complete"));
            assertEquals("NOT_REQUESTED", review.get("ai"));
            assertEquals(List.of("…", "…"), review.get("candidates"));
        }
    }

    private Fixture subtitledMovie(String outer, String inner, String video, String subtitle) {
        Fixture f = new Fixture(SOURCE, outer, List.of());
        f.tree.put(TARGET, List.of(Map.of("fid", "second", "file_name", inner, "dir", true, "size", 0L)));
        f.tree.put(SECOND, new ArrayList<>(List.of(
                Map.of("fid", "captions", "file_name", subtitle, "dir", false, "size", 75000L),
                Map.of("fid", "feature", "file_name", video, "dir", false, "size", 8000000000L))));
        return f;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void datedChinesePathAndIdenticalSubtitleEditionConfirmEnglishInitials(boolean qq) {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER, SHORT_VIDEO, LONG_SUBTITLE);
        var client = f.client(qq);
        var result = client.resolveMovieShareUrl(SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE, 123L);
        assertEquals(SECOND, result.shareUrl());
        assertTrue(result.recursive());
        assertEquals(Map.of(SOURCE, 2, TARGET, 2, SECOND, 2), f.reads);
        org.mockito.Mockito.verifyNoInteractions(f.tmdb);
        if (qq) {
            var plan = client.buildQqFilePlan(result.shareUrl(), result.recursive());
            assertEquals(java.util.Set.of("second"), plan.keySet());
            assertTrue(plan.get("second").endsWith(":11"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"特q技q狂q客 (2024) 4K", "特q技q人 (2024) 4K", "特q技q狂q人 2 (2024) 4K",
            "特a技b狂c人 (2024) 4K", "特q技q狂q人 (2024) 4K HDR & Dv【2025-12-32】",
            "特q技q狂q人 S02 (2024) 4K", "特q技q狂q人 (2023) 4K", "特q技q狂q人 4K",
            EDITION_FOLDER + "【2025-02-29】", EDITION_FOLDER + "【2023-05-01】", EDITION_FOLDER + "【2025】"})
    void subtitleCannotRepairAConflictingIncompleteOrIncorrectlyDatedMoviePath(String outer) {
        Fixture f = subtitledMovie(outer, outer.replaceFirst("【.*$", ""), SHORT_VIDEO, LONG_SUBTITLE);
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
    }

    @Test
    void conflictingEditionFoldersCannotUseTheSubtitleAsProof() {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER.replace("4K", "1080p"), SHORT_VIDEO, LONG_SUBTITLE);
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 4194305L})
    void emptyOrOversizedSubtitlesAreNotTitleEvidence(long size) {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER, SHORT_VIDEO, LONG_SUBTITLE);
        f.tree.get(SECOND).set(0, Map.of("fid", "captions", "file_name", LONG_SUBTITLE, "dir", false, "size", size));
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
    }

    static Stream<Arguments> mismatchedSubtitles() {
        return Stream.of(
                Arguments.of(SHORT_VIDEO.replace("T.F.G", "T.X.G"), LONG_SUBTITLE),
                Arguments.of(SHORT_VIDEO, LONG_SUBTITLE.replace("Fall", "Fast")),
                Arguments.of(SHORT_VIDEO, LONG_SUBTITLE.replace("2160p", "1080p")),
                Arguments.of(SHORT_VIDEO, LONG_SUBTITLE.replace("-TEST", "-TEAM")),
                Arguments.of(SHORT_VIDEO.replace("2024", "2023"), LONG_SUBTITLE.replace("2024", "2023")),
                Arguments.of(SHORT_VIDEO.replace("HDR", "S02E01"), LONG_SUBTITLE.replace("HDR", "S02E01")),
                Arguments.of(SHORT_VIDEO.replace("HDR", "Other"), LONG_SUBTITLE.replace("HDR", "Other")));
    }

    @ParameterizedTest
    @MethodSource("mismatchedSubtitles")
    void initialsNeedTheMatchingEnglishTitleYearAndWholeEdition(String video, String subtitle) {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER, video, subtitle);
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neitherAMissingSubtitleNorAnExtraFilmCanUseTheAbbreviatedVideoRule(boolean mixed) {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER, SHORT_VIDEO, LONG_SUBTITLE);
        if (mixed) f.tree.get(SECOND).add(Map.of("fid", "extra", "file_name", "Other.Movie.2024.mkv", "dir", false));
        else f.tree.get(SECOND).remove(0);
        assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE, TARGET, SECOND})
    void abbreviatedVideoCannotUseAnInventoryChangedAfterSelection(String changed) {
        Fixture f = subtitledMovie(DATED_FOLDER, EDITION_FOLDER, SHORT_VIDEO, LONG_SUBTITLE);
        f.changeOnReread = changed;
        var failure = assertThrows(IllegalStateException.class, () -> f.client(true).resolveMovieShareUrl(
                SOURCE, "特技狂人", "The Fall Guy", null, 2024, SUBTITLED_SOURCE));
        assertEquals("QUARK_FILE_PLAN_CHANGED", failure.getMessage());
    }

    private static ObjectNode metadata() {
        return MAPPER.createObjectNode().put("id", 1623160).put("title", "Proxies")
                .put("original_title", "En nombre de otro").put("release_date", "2026-12-11");
    }

    private static final class Fixture {
        private final TmdbClient tmdb = mock(TmdbClient.class);
        private final Map<String, List<Map<String, Object>>> tree = new HashMap<>();
        private final Map<String, Integer> reads = new HashMap<>();
        private final QuarkAutoSaveClient base;
        private String changeOnReread;

        Fixture(String anchor, String directory, List<String> videos) {
            this(anchor, directory, videos, null);
        }

        Fixture(String anchor, String directory, List<String> videos, QuarkMovieDirectoryAiClient ai) {
            tree.put(anchor, List.of(Map.of("fid", "movie", "file_name", directory, "dir", true, "size", 0L)));
            List<Map<String, Object>> files = new ArrayList<>();
            for (int i = 0; i < videos.size(); i++) {
                files.add(Map.of("fid", "video" + i, "file_name", videos.get(i), "dir", false, "size", 8000000000L));
            }
            tree.put(TARGET, files);
            ResourceHubProperties properties = new ResourceHubProperties();
            properties.getQuark().setToken("fixture-token");
            RestTemplate rest = mock(RestTemplate.class);
            RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
            when(builder.build()).thenReturn(rest);
            when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(call -> {
                HttpEntity<?> request = call.getArgument(1);
                String requested = ((Map<?, ?>) request.getBody()).get("shareurl").toString();
                assertTrue(tree.containsKey(requested), "Only fixture share directories may be read");
                int count = reads.merge(requested, 1, Integer::sum);
                List<Map<String, Object>> entries = new ArrayList<>(tree.get(requested));
                if (requested.equals(changeOnReread) && count > 1) {
                    entries.add(Map.of("fid", "changed", "file_name", "Other.Movie.2026.mkv", "dir", false, "size", 1L));
                }
                return ResponseEntity.ok(MAPPER.writeValueAsString(Map.of("success", true, "data", Map.of("list", entries))));
            });
            when(tmdb.fetchEnglishMovie(1623160L)).thenReturn(metadata());
            base = new QuarkAutoSaveClient(builder, MAPPER, properties, ai, tmdb);
        }

        void addSibling(String directory, String video) {
            var siblings = new ArrayList<>(tree.get(SOURCE));
            siblings.add(Map.of("fid", "second", "file_name", directory, "dir", true, "size", 0L));
            tree.put(SOURCE, siblings);
            tree.put(SECOND, List.of(Map.of("fid", "other", "file_name", video, "dir", false, "size", 4000000000L)));
        }

        QuarkAutoSaveClient client(boolean qq) {
            return qq ? base.forQqTransfer("") : base;
        }
    }
}
