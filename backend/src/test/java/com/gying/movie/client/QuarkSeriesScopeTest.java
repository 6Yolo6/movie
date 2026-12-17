package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkSeriesScopeTest {
    private static final String URL = "https://pan.quark.cn/s/fixture";
    @Test
    void unspecifiedSeasonUsesActualEpisodeScopeWithoutDemandingFirstSeason() {
        for (boolean qq : List.of(false, true)) for (String episodes : List.of(
                list(file("v1", "01~4K.mp4"), file("v2", "02~4K.mp4")),
                list(file("v1", "s02e01.mp4"), file("v2", "s02e02.mp4")))) {
            var client = tree(Map.of("root", list(dir("series", "@yun@chu@令")), "series", episodes), qq);
            var selected = client.resolveSeriesShareUrl(URL, "云初令(2026)更至19集", "云初令", "云初令", null, null, 2026);
            assertEquals(URL + "#/list/share/series", selected.shareUrl());
            assertTrue(selected.recursive());
        }
    }
    @Test
    void seasonZeroDoesNotBypassDirectoryValidation() {
        var client = tree(Map.of("root", list(dir("series", "@yun@chu@令")), "series", list(
                file("v1", "01~4K.mp4"), file("v2", "02~4K.mp4"))), false);
        assertEquals(URL + "#/list/share/series", client.resolveSeasonShareUrl(URL, 0, "云初令(2026)更19集",
                "云初令", "云初令", null, null, 2026));
        var wrong = tree(Map.of("root", list(dir("series", "云初令")), "series", list(file("wrong", "Proxies.2026.2160p.mkv"))), false);
        assertThrows(IllegalStateException.class, () -> wrong.resolveSeasonShareUrl(URL, 0, "云初令(2026)更19集",
                "云初令", "云初令", null, null, 2026));
    }
    @Test
    void explicitSourceSeasonStillUsesTheSeasonVerifier() {
        var client = tree(Map.of("root", list(dir("series", "云初令 第4季")), "series", list(
                file("v1", "01~4K.mp4"), file("v2", "02~4K.mp4"))), false);
        assertEquals(URL + "#/list/share/series", client.resolveSeriesShareUrl(URL, "云初令 第4季(2026)更19集",
                "云初令", "云初令", null, null, 2026).shareUrl());
    }
    @Test
    void unspecifiedSeasonCanKeepExplicitlyAdvertisedSameTitleSeasons() {
        for (boolean qq : List.of(false, true)) {
            var client = tree(Map.of("root", list(dir("series", "云初令 全2季")), "series", list(
                    dir("old", "云初令 S01 (2025)"), dir("current", "云初令 S02 (2026)")),
                    "old", list(file("o1", "s01e01.2025.mp4"), file("o2", "s01e02.2025.mp4")),
                    "current", list(file("c1", "s02e01.2026.mp4"), file("c2", "s02e02.2026.mp4"))), qq);
            assertEquals(URL + "#/list/share/series", client.resolveSeriesShareUrl(URL, "云初令 全2季(2026)",
                    "云初令", "云初令", null, null, 2026).shareUrl());
        }
    }
    @Test
    void missingIdentityAndEmptySourceGiveSeriesScopeReasons() {
        var empty = tree(Map.of("root", "[]"), false);
        var failure = assertThrows(IllegalStateException.class, () -> empty.resolveSeriesShareUrl(URL,
                "云初令(2026)更19集", "云初令", "云初令", null, null, 2026));
        assertTrue(failure.getMessage().contains("series directory"));
        assertTrue(failure.getMessage().contains("scope=EMPTY"));
    }
    private static QuarkAutoSaveClient tree(Map<String,String> directories, boolean qq) {
        var props = new ResourceHubProperties(); props.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class); var builder = mock(RestTemplateBuilder.class); when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class))).thenAnswer(call -> {
            HttpEntity<?> request = call.getArgument(1); String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
            String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
            assertTrue(directories.containsKey(key));
            return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + directories.get(key) + "}}");
        });
        var client = new QuarkAutoSaveClient(builder,new ObjectMapper(),props);
        return qq ? client.forQqTransfer("") : client;
    }
    private static String dir(String id,String name) { return new ObjectMapper().createObjectNode().put("fid",id).put("dir",true).put("file_name",name).toString(); }
    private static String file(String id,String name) { return new ObjectMapper().createObjectNode().put("fid",id).put("dir",false).put("file_name",name).put("size",100).toString(); }
    private static String list(String... items) { return "[" + String.join(",",items) + "]"; }
}
