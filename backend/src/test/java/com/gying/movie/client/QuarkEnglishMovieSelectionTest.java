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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkEnglishMovieSelectionTest {
    private static final String SOURCE = "https://pan.quark.cn/s/fixture";
    private static final String TARGET = SOURCE + "#/list/share/movie";
    private static final String SOURCE_TITLE = "以他人之名 (2026) 4K 中文字幕";
    private static final String UHD = "Proxies.2026.2160p.NF.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265.mkv";
    private static final String HD = "Proxies 2026 1080p NF WEB-DL DUAL DDP5 1 Atmos H 264-FLUX.mkv";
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

        QuarkAutoSaveClient client(boolean qq) {
            return qq ? base.forQqTransfer("") : base;
        }
    }
}
