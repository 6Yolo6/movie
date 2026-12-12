package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.utils.SeasonSearchUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

class QuarkAutoSaveClientTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "银翼杀手2049,Blade Runner 2049,2017,银翼杀手2049 (2017),Blade.Runner.2049.2017.2160p.mkv",
            "银翼杀手2049,Blade Runner 2049,2017,银翼杀手2049 4K高码,银翼杀手2049.Blade.Runner.2049.2017.mp4",
            "1917,1917,2019,1917 (2019),1917.2019.1080p.mkv",
            "2012,2012,2009,2012 (2009),2012.2009.1080p.mkv",
            "一九八四,1984,1984,1984 (1984),1984.1984.mkv"
    })
    void distinguishesTitleNumbersFromReleaseYear(String titleCn, String titleEn, int year,
            String directory, String video) {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":[{\"fid\":\"target\",\"file_name\":\""
                        + directory + "\",\"dir\":true}]}}"),
                        ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":[{\"file_name\":\"" + video + "\",\"dir\":false}]}}"));
        var client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        var selected = client.resolveMovieShareUrl("https://pan.quark.cn/s/source", titleCn, titleEn, null, year);
        assertEquals("https://pan.quark.cn/s/source#/list/share/target", selected.shareUrl());
        assertTrue(selected.recursive());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "Blade.Runner.2049.2018.mkv", "Blade.Runner.2099.2026.S01E01.mkv", "Blade.Runner.1982.mkv"
    })
    void numericTitleFixStillRejectsWrongYearOrDifferentFilm(String video) {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":[{\"file_name\":\"" + video + "\",\"dir\":false}]}}"));
        var client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl("https://pan.quark.cn/s/source",
                "银翼杀手2049", "Blade Runner 2049", null, 2017));
    }

    @Test
    void readsUtf8ConfigWithoutWritingTheWholeConfigBack() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        String response = """
                {"success":true,"data":{"cookie":["__uid=test"],"tasklist":[
                  {"taskname":"海军罪案调查处","savepath":"/GYing Resource Hub/tv/海军罪案调查处"}
                ]}}
                """;
        when(restTemplate.getForEntity(contains("/data"), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok(response.getBytes(StandardCharsets.UTF_8)));

        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);

        assertEquals("__uid=test", client.getPrimaryCookie());

        verify(restTemplate, never()).postForEntity(
                contains("/update"), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void includesSeasonSubdirectoryPatternInTaskPayload() {
        ResourceHubProperties properties = new ResourceHubProperties();
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(
                new RestTemplateBuilder(),
                new ObjectMapper(),
                properties);
        String pattern = SeasonSearchUtils.subdirectoryPattern(1);

        Map<String, Object> payload = client.buildTaskPayload(
                "The Rookie Season 1",
                "https://pan.quark.cn/s/source",
                "/GYing Resource Hub/tv/The Rookie Season 1",
                pattern);

        assertEquals(pattern, payload.get("update_subdir"));
        assertEquals("/GYing Resource Hub/tv/The Rookie Season 1", payload.get("savepath"));
    }

    @Test
    void submitsTaskWhenConfigCheckIsTemporarilyUnavailable() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.getForEntity(contains("/data"), eq(byte[].class)))
                .thenThrow(new ResourceAccessException("connection reset"));
        when(restTemplate.postForEntity(
                contains("/api/add_task"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"success\":true,\"code\":200}"));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);

        JsonNode result = client.addTask(Map.of(
                "taskname", "Supergirl",
                "shareurl", "https://pan.quark.cn/s/source",
                "savepath", "/GYing Resource Hub/movie/Supergirl"));

        assertTrue(result.path("success").asBoolean());
        verify(restTemplate, times(3)).getForEntity(contains("/data"), eq(byte[].class));
        verify(restTemplate).postForEntity(
                contains("/api/add_task"),
                any(HttpEntity.class),
                eq(String.class));
    }

    @Test
    void usesRootShareForFirstSeasonEpisodeCollection() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":[]}}"));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        String shareUrl = "https://pan.quark.cn/s/e57d386ae489";

        String resolved = client.resolveSeasonShareUrl(
                shareUrl,
                1,
                "鬼灭之刃 更至63集 4K合集 最新");

        assertEquals(shareUrl, resolved);
    }

    @Test
    void usesRootShareWhenSingleSeasonHasDirectVideoFiles() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("""
                        {"success":true,"data":{"list":[
                          {"fid":"episode-1","file_name":"森林民宿.E01.1080p.mkv","dir":false},
                          {"fid":"episode-2","file_name":"森林民宿.E02.1080p.mkv","dir":false}
                        ]}}
                        """));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        String shareUrl = "https://pan.quark.cn/s/forest";

        assertEquals(shareUrl, client.resolveSeasonShareUrl(
                shareUrl,
                1,
                "2021 森林民宿 剧集 HDTV 中字"));
    }

    @Test
    void selectsSingleUnmarkedContentDirectoryForFirstSeason() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"episodes","file_name":"森林民宿","dir":true}
                                ]}}
                                """),
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"episode-1","file_name":"E01.mp4","dir":false}
                                ]}}
                                """),
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"episodes","file_name":"森林民宿","dir":true}
                                ]}}
                                """),
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"episode-1","file_name":"E01.mp4","dir":false}
                                ]}}
                                """));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        String shareUrl = "https://pan.quark.cn/s/forest-folder";

        assertEquals(shareUrl + "#/list/share/episodes", client.resolveSeasonShareUrl(
                shareUrl,
                1,
                "2021 森林民宿 剧集 HDTV 中字"));
    }

    @Test
    void rejectsRootWithConflictingSeasonDirectory() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("""
                        {"success":true,"data":{"list":[
                          {"fid":"season-2","file_name":"Season 2","dir":true},
                          {"fid":"extras","file_name":"Extras","dir":true}
                        ]}}
                        """));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);

        assertThrows(IllegalStateException.class, () -> client.resolveSeasonShareUrl(
                "https://pan.quark.cn/s/multi-season",
                1,
                "森林民宿 剧集 HDTV 中字"));
    }

    @Test
    void selectsObfuscatedTitleAnchoredNumericSeasonDirectory() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("""
                        {"success":true,"data":{"list":[
                          {"fid":"year","file_name":"问心2023","dir":true},
                          {"fid":"season-2","file_name":"wW问@@X心2","dir":true}
                        ]}}
                        """));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        String shareUrl = "https://pan.quark.cn/s/heart";

        assertEquals(shareUrl + "#/list/share/season-2", client.resolveSeasonShareUrl(
                shareUrl,
                2,
                "问心2",
                "问心"));
    }

    @Test
    void selectsExactMovieDirectoryFromCollection() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"collection","file_name":"[人生七年][1-9部合集]","dir":true}
                                ]}}
                                """),
                        ResponseEntity.ok("""
                                {"success":true,"data":{"list":[
                                  {"fid":"part-7","file_name":"人生七年7 49 Up (2005)","dir":true},
                                  {"fid":"part-8","file_name":"人生七年8 56 Up (2012)","dir":true},
                                  {"fid":"part-9","file_name":"人生七年9 63 Up (2019)","dir":true}
                                ]}}
                                """),
                        ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":[{\"file_name\":\"56.Up.2012.mkv\",\"dir\":false}]}}"));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);

        QuarkAutoSaveClient.MovieShareSelection selection = client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/source",
                "人生七年8",
                "56 Up",
                null,
                2012);

        assertEquals("https://pan.quark.cn/s/source#/list/share/part-8", selection.shareUrl());
        assertTrue(selection.recursive());
    }

    @Test
    void keepsDirectMovieShareAtRootWhenNoMovieDirectoryMatches() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate restTemplate = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(restTemplate);
        when(restTemplate.postForEntity(
                contains("/get_share_detail"),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok("""
                        {"success":true,"data":{"list":[
                          {"fid":"video","file_name":"Disclosure.Day.2026.mkv","dir":false}
                        ]}}
                        """));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        String shareUrl = "https://pan.quark.cn/s/direct";

        QuarkAutoSaveClient.MovieShareSelection selection = client.resolveMovieShareUrl(
                shareUrl,
                "揭秘日",
                "Disclosure Day",
                null,
                2026);

        assertEquals(shareUrl, selection.shareUrl());
        assertFalse(selection.recursive());
    }

    @Test
    void locatesZootopiaInAbbreviatedFirstMovieDirectoryByVideoNameAndYear() {
        QuarkAutoSaveClient client = movieTree(Map.of(
                "root", "[{\"fid\":\"collection\",\"file_name\":\"F 疯K D0ng W 成\",\"dir\":true}]",
                "collection", "[{\"fid\":\"second\",\"file_name\":\"枫 2（2025）\",\"dir\":true},{\"fid\":\"first\",\"file_name\":\"疯 1 (2016)\",\"dir\":true}]",
                "first", "[{\"file_name\":\"Zootopia.2016.UHD.2160p.mkv\",\"dir\":false},{\"file_name\":\"1080P 英国台粤四音轨.mkv\",\"dir\":false},{\"file_name\":\"【国语】2016.BD2160P.mp4\",\"dir\":false}]"));
        var selection = client.resolveMovieShareUrl("https://pan.quark.cn/s/fixture", "疯狂动物城", "Zootopia", null, 2016);
        assertEquals("https://pan.quark.cn/s/fixture#/list/share/first", selection.shareUrl());
        assertTrue(selection.recursive());
    }

    @Test
    void locatesOrdinalFirstMovieByItsVideoRatherThanSavingTheWholeCollection() {
        QuarkAutoSaveClient client = movieTree(Map.of(
                "root", "[{\"fid\":\"collection\",\"file_name\":\"疯狂动物城 全2部 合集\",\"dir\":true}]",
                "collection", "[{\"fid\":\"second\",\"file_name\":\"第二部（2025）4K\",\"dir\":true},{\"fid\":\"first\",\"file_name\":\"第一部 4K.UHD蓝光原盘REMUX\",\"dir\":true}]",
                "second", "[{\"file_name\":\"2.国粤英3音轨.2160p.mkv\",\"dir\":false}]",
                "first", "[{\"file_name\":\"Zootopia.2016.2160p.UHD.BluRay.REMUX.mkv\",\"dir\":false}]"));
        var selection = client.resolveMovieShareUrl("https://pan.quark.cn/s/fixture", "疯狂动物城", "Zootopia", null, 2016);
        assertEquals("https://pan.quark.cn/s/fixture#/list/share/first", selection.shareUrl());
        assertTrue(selection.recursive());
    }

    @Test
    void rejectsMixedMovieFilesAtTheShareRootInsteadOfTransferringBoth() {
        QuarkAutoSaveClient client = movieTree(Map.of("root",
                "[{\"file_name\":\"Zootopia.2016.mkv\",\"dir\":false},{\"file_name\":\"Zootopia.2.2025.mkv\",\"dir\":false}]"));
        assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/mixed", "疯狂动物城", "Zootopia", null, 2016));
    }

    @Test
    void doesNotTreatASequelWithTheSameYearAsTheRequestedMovie() {
        QuarkAutoSaveClient client = movieTree(Map.of("root",
                "[{\"file_name\":\"Zootopia.2.2016.mkv\",\"dir\":false}]"));
        assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/sequel", "疯狂动物城", "Zootopia", null, 2016));
    }

    @Test
    void neverWidensAnExplicitDirectoryToTheShareRoot() {
        QuarkAutoSaveClient client = movieTree(Map.of("first",
                "[{\"file_name\":\"Zootopia.2016.mkv\",\"dir\":false}]"));
        String scoped = "https://pan.quark.cn/s/fixture#/list/share/first";
        assertEquals(scoped, client.resolveMovieShareUrl(scoped, "疯狂动物城", "Zootopia", null, 2016).shareUrl());
    }

    @Test
    void disablesRecursionWhenSelectedDirectoryAlsoContainsUnverifiedSubdirectories() {
        QuarkAutoSaveClient client = movieTree(Map.of("first",
                "[{\"file_name\":\"Zootopia.2016.mkv\",\"dir\":false},{\"fid\":\"second\",\"file_name\":\"其他影片\",\"dir\":true}]"));
        var selected = client.resolveMovieShareUrl("https://pan.quark.cn/s/fixture#/list/share/first", "疯狂动物城", "Zootopia", null, 2016);
        assertFalse(selected.recursive());
    }

    @Test
    void failsClosedWhenOnlyUnidentifiableNestedVideosExist() {
        QuarkAutoSaveClient client = movieTree(Map.of(
                "root", "[{\"fid\":\"unknown\",\"file_name\":\"电影合集\",\"dir\":true}]",
                "unknown", "[{\"file_name\":\"movie.mkv\",\"dir\":false}]"));
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/unknown", "疯狂动物城", "Zootopia", null, 2016));
        assertTrue(error.getMessage().contains("target movie directory"));
    }

    @Test
    void keepsNamedMovieContextForNestedEncodingVersionsButNotAnotherInstallment() {
        QuarkAutoSaveClient client = movieTree(Map.of(
                "root", "[{\"fid\":\"movie\",\"file_name\":\"疯狂动物城 (2016)\",\"dir\":true}]",
                "movie", "[{\"fid\":\"second\",\"file_name\":\"第二部\",\"dir\":true},{\"fid\":\"version\",\"file_name\":\"4K蓝光版本\",\"dir\":true}]",
                "second", "[{\"file_name\":\"movie.mkv\",\"dir\":false}]",
                "version", "[{\"file_name\":\"2160p.mkv\",\"dir\":false}]"));
        assertEquals("https://pan.quark.cn/s/fixture#/list/share/version", client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/fixture", "疯狂动物城", "Zootopia", null, 2016).shareUrl());
    }

    @Test
    void doesNotFallBackToRootWhenDirectoryReadFails() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate rest = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("offline"));
        QuarkAutoSaveClient client = new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
        assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/fixture", "疯狂动物城", "Zootopia", null, 2016));
        verify(rest, never()).postForEntity(contains("/run_script_now"), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void boundsCyclesInMovieDirectoryTraversal() {
        QuarkAutoSaveClient client = movieTree(Map.of(
                "root", "[{\"fid\":\"cycle\",\"file_name\":\"合集\",\"dir\":true}]",
                "cycle", "[{\"fid\":\"cycle\",\"file_name\":\"合集\",\"dir\":true}]"));
        assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                "https://pan.quark.cn/s/fixture", "疯狂动物城", "Zootopia", null, 2016));
    }

    @Test void selectsObfuscatedMovieSubdirectoryAndStillRejectsWrongYearAndCollection() {
        var tree=Map.of(
          "root", "[{\"fid\":\"movie\",\"file_name\":\"一个–部门的DS (2026)\",\"dir\":true}]",
          "movie", "[{\"fid\":\"v\",\"file_name\":\"01.mkv\",\"dir\":false}]");
        assertEquals("https://pan.quark.cn/s/fixture#/list/share/movie",movieTree(tree).resolveMovieShareUrl("https://pan.quark.cn/s/fixture","一个部门的诞生",null,null,2026).shareUrl());
        assertThrows(IllegalStateException.class,()->movieTree(tree).resolveMovieShareUrl("https://pan.quark.cn/s/fixture","一个部门的诞生",null,null,2025));
        var collection=movieTree(Map.of("root","[{\"fid\":\"all\",\"file_name\":\"一个–部门的DS 合集 (2026)\",\"dir\":true}]","all","[{\"fid\":\"v\",\"file_name\":\"01.mkv\",\"dir\":false}]"));
        assertThrows(IllegalStateException.class,()->collection.resolveMovieShareUrl("https://pan.quark.cn/s/fixture","一个部门的诞生",null,null,2026));
    }

    @Test void selectsObfuscatedAnimeDirectoryAndRejectsSecondSeasonContents() {
        String label="黑-A-召-喚-師Z地-下-戀-愛-中";
        var tree=Map.of("root","[{\"fid\":\"target\",\"file_name\":\""+label+"\",\"dir\":true},{\"fid\":\"other\",\"file_name\":\"其他影片\",\"dir\":true}]",
            "target","[{\"fid\":\"v\",\"file_name\":\"01.mkv\",\"dir\":false}]");
        assertEquals("https://pan.quark.cn/s/fixture#/list/share/target",movieTree(tree).resolveSeasonShareUrl("https://pan.quark.cn/s/fixture",1,label,"黑暗召唤师在地下恋爱中"));
        var wrong=Map.of("root","[{\"fid\":\"target\",\"file_name\":\""+label+"\",\"dir\":true}]",
            "target","[{\"fid\":\"v\",\"file_name\":\"S02E01.mkv\",\"dir\":false}]");
        assertThrows(IllegalStateException.class,()->movieTree(wrong).resolveSeasonShareUrl("https://pan.quark.cn/s/fixture",1,label,"黑暗召唤师在地下恋爱中"));
        var mixed=Map.of("root",tree.get("root"),"target","[{\"file_name\":\"01.mkv\",\"dir\":false},{\"fid\":\"foreign\",\"file_name\":\"其他电影\",\"dir\":true}]",
            "foreign","[{\"file_name\":\"movie.mkv\",\"dir\":false}]","other","[]");
        assertThrows(IllegalStateException.class,()->movieTree(mixed).resolveSeasonShareUrl("https://pan.quark.cn/s/fixture",1,label,"黑暗召唤师在地下恋爱中"));
    }

    @Test void keepsExecutableOnlyShareOutOfTheVideoTransferScope() {
        String label="黑-A-召-喚-師Z地-下-戀-愛-中";
        var executable=Map.of("root","[{\"fid\":\"target\",\"file_name\":\""+label+"\",\"dir\":true}]",
            "target","[{\"file_name\":\"Dark Summoner S01E01.DDRT.exe\",\"dir\":false},{\"fid\":\"unpack\",\"file_name\":\"下载后解压\",\"dir\":true}]",
            "unpack","[]");
        assertThrows(IllegalStateException.class,()->movieTree(executable).resolveSeasonShareUrl("https://pan.quark.cn/s/fixture",1,label,"黑暗召唤师在地下恋爱中"));
        assertThrows(IllegalStateException.class,()->movieTree(executable).resolveSeasonShareUrl("https://pan.quark.cn/s/fixture",1,"【更新至 02 集】【黑暗召唤师在地下恋爱中】","黑暗召唤师在地下恋爱中"));
    }

    @Test
    void retainsCancelledShareCauseAcrossSupportedResponseShapesWithoutSubmittingATransfer() {
        for (String body : List.of(
                "{\"success\":false,\"data\":{\"error\":\"好友已取消了分享\"}}",
                "{\"success\":false,\"error\":\"好友已取消了分享\"}",
                "{\"success\":false,\"message\":\"好友已取消了分享\"}",
                "{\"success\":false,\"data\":{\"error\":{\"message\":\"好友已取消了分享\"}},\"message\":\"failed\"}")) {
            RestTemplate rest = mock(RestTemplate.class);
            QuarkAutoSaveClient client = shareDetailClient(rest, body);
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.resolveMovieShareUrl(
                    "https://pan.quark.cn/s/fixture", "哈哈哈哈哈", null, null, 2021));
            assertTrue(failure.getMessage().contains("好友已取消了分享"));
            verify(rest, never()).postForEntity(contains("/run_script_now"), any(HttpEntity.class), eq(String.class));
        }
    }

    @Test
    void keepsSpecificShareErrorAndCodeButRemovesSensitiveValues() {
        RestTemplate rest = mock(RestTemplate.class);
        String body = "{\"success\":false,\"data\":{\"code\":41017,\"error\":\"分享已失效 token=private-token https://pan.quark.cn/s/private\"}}";
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> shareDetailClient(rest, body)
                .resolveMovieShareUrl("https://pan.quark.cn/s/fixture", "电影", null, null, 2021));
        assertTrue(failure.getMessage().contains("分享已失效"));
        assertTrue(failure.getMessage().contains("41017"));
        assertFalse(failure.getMessage().contains("private-token"));
        assertFalse(failure.getMessage().contains("pan.quark.cn"));
    }

    @Test
    void doesNotTreatMissingDirectoryListOrMissingErrorDetailAsAnEmptyShare() {
        for (String body : List.of("{\"success\":false,\"data\":{}}", "{\"success\":true,\"data\":{}}")) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> shareDetailClient(mock(RestTemplate.class), body)
                    .resolveMovieShareUrl("https://pan.quark.cn/s/fixture", "电影", null, null, 2021));
            assertFalse(failure.getMessage().contains("no video"));
            assertTrue(failure.getMessage().contains("error detail") || failure.getMessage().contains("no directory list"));
        }
    }

    private static final String MOVIE_IDENTITY_SHARE_URL = "https://pan.quark.cn/s/movie-identity-fixture";

    @Test
    void identifiesResource11773AsTheWrongYearMovieFromDirectoryAndVideoEvidenceWithoutAi() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("wrong", "新娘大作战(2015)4K高码")),
                "wrong", movieIdentityList(movieIdentityVideo(
                        "Bride.Wars.2015.2160p.WEB-DL.HQ.H.265.AAC-HiveWeb.mp4"))));
        String message = movieIdentityFailure(f, "结婚大作战", "Bride Wars", 2009, "结婚大作战(2009)--------");
        assertMovieYearMismatch(message, 2015, 2009);
        assertTrue(f.reads().contains("wrong"));
    }

    @Test
    void rejectsResource11767TelevisionCollectionBeforeAnyDirectoryOrAiRequest() {
        var f = movieIdentityTree(Map.of());
        String message = movieIdentityFailure(f, "吸血鬼日记", "Vampire Diary", 2007,
                "吸血鬼日记(2009)1.8季合集1080pREMUX");
        assertMovieMediaTypeMismatch(message, 2009, 2007);
        verifyNoInteractions(f.rest());
    }

    @Test
    void identifiesTelevisionVideosAndThe2009AncestorEvenWhenTheSourceClaimsA2007Movie() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("series", "吸血鬼日记(2009)")),
                "series", movieIdentityList(movieIdentityDirectory("first", "第1季"),
                        movieIdentityDirectory("second", "第2季")),
                "first", movieIdentityList(movieIdentityVideo(
                        "The Vampire Diaries S01E04 - 第4集 1080p.H.264.AAC.mkv")),
                "second", movieIdentityList(movieIdentityVideo(
                        "The Vampire Diaries S02E01 - 第1集 1080p.H.264.AAC.mkv"))));
        String message = movieIdentityFailure(f, "吸血鬼日记", "Vampire Diary", 2007, "吸血鬼日记(2007)电影");
        assertMovieMediaTypeMismatch(message, 2009, 2007);
        assertTrue(f.reads().contains("series"));
    }

    @Test
    void keepsThe2006FirstFilmSelectableFromAMovieCollectionAdvertisedWithThe2026SequelYear() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("collection", "穿普拉达的女王全2部(2026)")),
                "collection", movieIdentityList(
                        movieIdentityDirectory("first", "穿普拉达的女王 (2006)"),
                        movieIdentityDirectory("second", "穿普拉达的女王2 (2026)")),
                "first", movieIdentityList(movieIdentityVideo("The.Devil.Wears.Prada.2006.2160p.mkv")),
                "second", movieIdentityList(movieIdentityVideo("The.Devil.Wears.Prada.2.2026.2160p.mkv"))));
        var selected = f.client().resolveMovieShareUrl(MOVIE_IDENTITY_SHARE_URL,
                "穿普拉达的女王", "The Devil Wears Prada", null, 2006, "穿普拉达的女王全2部(2026)");
        assertEquals(MOVIE_IDENTITY_SHARE_URL + "#/list/share/first", selected.shareUrl());
        assertTrue(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test
    void rejectsAnOrdinaryMovieSourceWithAnExplicitWrongYearBeforeReadingDirectories() {
        var f = movieIdentityTree(Map.of());
        String message = movieIdentityFailure(f, "结婚大作战", "Bride Wars", 2009, "结婚大作战(2015)高清");
        assertMovieYearMismatch(message, 2015, 2009);
        verifyNoInteractions(f.rest());
    }

    @Test
    void rejectsAnExplicitFirstSeasonSourceEvenWhenItsYearMatchesTheMovie() {
        var f = movieIdentityTree(Map.of());
        String message = movieIdentityFailure(f, "结婚大作战", "Bride Wars", 2009, "结婚大作战 S01 (2009) 1080p");
        assertMovieMediaTypeMismatch(message, 2009, 2009);
        verifyNoInteractions(f.rest());
    }

    @Test
    void keepsTheOriginalUnknownDirectoryErrorWhenAGenericVideoHasNoMovieIdentityEvidence() {
        var f = movieIdentityTree(Map.of("root", movieIdentityList(movieIdentityVideo("movie.mkv"))));
        String message = movieIdentityFailure(f, "结婚大作战", "Bride Wars", 2009, "电影资源2009");
        assertEquals("Quark source target movie directory could not be identified", message);
    }

    @Test
    void acceptsTheCorrect2009BrideWarsVideoAtTheOriginalShareRootWithoutAi() {
        var f = movieIdentityTree(Map.of("root", movieIdentityList(
                movieIdentityVideo("Bride.Wars.2009.2160p.WEB-DL.H.265.AAC.mkv"))));
        var selected = f.client().resolveMovieShareUrl(MOVIE_IDENTITY_SHARE_URL,
                "结婚大作战", "Bride Wars", null, 2009, "结婚大作战(2009)--------");
        assertEquals(MOVIE_IDENTITY_SHARE_URL, selected.shareUrl());
        assertFalse(selected.recursive());
        verifyNoInteractions(f.ai());
    }

    @Test
    void selectsTheCorrectMovieChildInsideAGenericWrapperWithADifferentYearWithoutAi() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("wrapper", "电影资源(2026)")),
                "wrapper", movieIdentityList(movieIdentityDirectory("movie", "结婚大作战 (2009)")),
                "movie", movieIdentityList(movieIdentityVideo("Bride.Wars.2009.2160p.WEB-DL.H.265.AAC.mp4"))));
        var selected = f.client().resolveMovieShareUrl(MOVIE_IDENTITY_SHARE_URL,
                "结婚大作战", "Bride Wars", null, 2009, "结婚大作战 (2009)");
        assertEquals(MOVIE_IDENTITY_SHARE_URL + "#/list/share/movie", selected.shareUrl());
        assertTrue(selected.recursive());
        assertEquals(List.of("root", "wrapper", "movie"), f.reads());
        verifyNoInteractions(f.ai());
    }

    @Test
    void rejectsTheCorrectSecondMovieChildInsideADifferentInstallmentAncestorWithTheWrongYearWithoutAi() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("third", "穿普拉达的女王3(2006)")),
                "third", movieIdentityList(movieIdentityDirectory("second", "穿普拉达的女王2 (2026)")),
                "second", movieIdentityList(movieIdentityVideo("The.Devil.Wears.Prada.2.2026.2160p.mkv"))));
        String message = movieIdentityFailure(f, "穿普拉达的女王2", "The Devil Wears Prada 2", 2026,
                "穿普拉达的女王2 (2026)");
        assertTrue(message.contains("target movie directory"), message);
        assertEquals(List.of("root", "third", "second"), f.reads());
    }

    @Test
    void rejectsAnExplicitTelevisionEpisodeInsideTheCorrectlyNamedMovieDirectoryWithoutAi() {
        var f = movieIdentityTree(Map.of(
                "root", movieIdentityList(movieIdentityDirectory("movie", "结婚大作战 (2009)")),
                "movie", movieIdentityList(movieIdentityVideo("Bride.Wars.2009.S01E01.1080p.H.264.AAC.mp4"))));
        String message = movieIdentityFailure(f, "结婚大作战", "Bride Wars", 2009, "结婚大作战 (2009)");
        assertMovieMediaTypeMismatch(message, 2009, 2009);
        assertTrue(f.reads().contains("movie"));
    }

    private record MovieIdentityFixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai,
            RestTemplate rest, List<String> reads) { }

    private MovieIdentityFixture movieIdentityTree(Map<String, String> directories) {
        var properties = new ResourceHubProperties();
        properties.getQuark().setToken("fixture-token");
        var mapper = new ObjectMapper();
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        var reads = new ArrayList<String>();
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenAnswer(invocation -> {
                    HttpEntity<?> request = invocation.getArgument(1);
                    String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
                    String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
                    reads.add(key);
                    assertTrue(directories.containsKey(key), "Unexpected or out-of-scope directory: " + key);
                    return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + directories.get(key) + "}}");
                });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        return new MovieIdentityFixture(new QuarkAutoSaveClient(builder, mapper, properties, ai), ai, rest, reads);
    }

    private static String movieIdentityDirectory(String fid, String name) {
        return new ObjectMapper().createObjectNode().put("fid", fid).put("file_name", name).put("dir", true).toString();
    }

    private static String movieIdentityVideo(String name) {
        return new ObjectMapper().createObjectNode().put("fid", "v-" + Integer.toUnsignedString(name.hashCode()))
                .put("file_name", name).put("dir", false).put("size", 1000).toString();
    }

    private static String movieIdentityList(String... entries) { return "[" + String.join(",", entries) + "]"; }

    private String movieIdentityFailure(MovieIdentityFixture f, String titleCn, String titleEn,
            int year, String sourceTitle) {
        String message = assertThrows(IllegalStateException.class, () -> f.client().resolveMovieShareUrl(
                MOVIE_IDENTITY_SHARE_URL, titleCn, titleEn, null, year, sourceTitle)).getMessage();
        verifyNoInteractions(f.ai());
        return message;
    }

    private void assertMovieYearMismatch(String message, int observed, int target) {
        assertTrue(message.startsWith("Quark source movie year does not match the target"), message);
        assertTrue(message.contains("observed=" + observed), message);
        assertTrue(message.contains("target=" + target), message);
    }

    private void assertMovieMediaTypeMismatch(String message, int observed, int target) {
        assertTrue(message.startsWith("Quark source media type does not match the movie target"), message);
        assertTrue(message.contains("observedType=TV_SERIES"), message);
        assertTrue(message.contains("targetType=MOVIE"), message);
        assertTrue(message.contains("observed=" + observed), message);
        assertTrue(message.contains("target=" + target), message);
    }

    private QuarkAutoSaveClient shareDetailClient(RestTemplate rest, String body) {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(body));
        return new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
    }

    private QuarkAutoSaveClient movieTree(Map<String, String> directories) {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getQuark().setToken("test-token");
        RestTemplate rest = mock(RestTemplate.class);
        RestTemplateBuilder builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenAnswer(invocation -> {
                    HttpEntity<?> request = invocation.getArgument(1);
                    String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
                    String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
                    assertTrue(directories.containsKey(key), "Unexpected or out-of-scope directory: " + key);
                    return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + directories.get(key) + "}}");
                });
        return new QuarkAutoSaveClient(builder, new ObjectMapper(), properties);
    }
}
