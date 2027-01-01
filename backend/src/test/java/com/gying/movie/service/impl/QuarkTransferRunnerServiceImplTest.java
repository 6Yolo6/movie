package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.utils.QqTransferMarker;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;

class QuarkTransferRunnerServiceImplTest {

    @Test
    void gyingTransferFailureEnqueuesPansouFallback() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(false);
        QuarkAutoSaveClient autoSaveClient = mock(QuarkAutoSaveClient.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IQuarkTransferTaskService taskService = mock(IQuarkTransferTaskService.class);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IResourceHubTaskService hubTaskService = mock(IResourceHubTaskService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        QuarkTransferRunnerServiceImpl service = new QuarkTransferRunnerServiceImpl(
                properties,
                autoSaveClient,
                shareService,
                taskService,
                discoveryService,
                hubTaskService,
                movieService,
                new ObjectMapper());

        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(900L);
        task.setMovieId("tmdb_movie_900");
        task.setDiscoveryResultId(901L);
        task.setOriginalUrl("https://pan.quark.cn/s/source");
        task.setStatus("PENDING");
        task.setRequestPayload("{\"taskname\":\"测试电影\",\"shareurl\":\"https://pan.quark.cn/s/source\",\"savepath\":\"/GYing Resource Hub/movie/测试电影\"}");

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(task.getDiscoveryResultId());
        discovery.setSource("GYING");
        when(taskService.getById(task.getId())).thenReturn(task);
        when(discoveryService.getById(task.getDiscoveryResultId())).thenReturn(discovery);
        var movie = new MovieMetadata(); movie.setRegions(List.of("美国"));
        when(movieService.getById(task.getMovieId())).thenReturn(movie);
        when(autoSaveClient.resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(task.getOriginalUrl(), false));
        when(autoSaveClient.addTask(any())).thenThrow(new IllegalStateException("transfer failed"));
        when(hubTaskService.count(any())).thenReturn(0L);

        var result = service.submitOne(task.getId());

        assertEquals(1, result.getFailed());
        ArgumentCaptor<ResourceHubTask> fallback = ArgumentCaptor.forClass(ResourceHubTask.class);
        verify(hubTaskService).enqueue(fallback.capture());
        assertEquals("RESOURCE_DISCOVERY", fallback.getValue().getTaskType());
        assertEquals("PANSOU", fallback.getValue().getSource());
        assertEquals(task.getMovieId(), fallback.getValue().getMovieId());
        assertTrue(fallback.getValue().getPayload().contains("\"source\":\"PANSOU\""));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"transfer", "share", "missing", "success"})
    void selectedTaskRunsOnceInItsOwnFolderWithoutRegisteringOrSeekingAnotherSource(String outcome) {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var client = mock(QuarkAutoSaveClient.class);
        var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var hub = mock(IResourceHubTaskService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks,
                discoveries, hub, movies, new ObjectMapper());
        var movie = new MovieMetadata();
        movie.setId("film"); movie.setTitleCn("测试影片"); movie.setCategory("movie"); movie.setRegions(List.of("美国"));
        var task = new QuarkTransferTask();
        task.setId(900L); task.setDiscoveryResultId(901L); task.setMovieId(movie.getId());
        task.setOriginalUrl("https://pan.quark.cn/s/source"); task.setStatus("PENDING"); task.setAttempts(0);
        var row = new ResourceDiscoveryResult();
        row.setId(task.getDiscoveryResultId()); row.setMovieId(movie.getId()); row.setSource("GYING");
        row.setStatus("DISCOVERED"); row.setTitle(movie.getTitleCn());
        when(movies.getById(movie.getId())).thenReturn(movie);
        when(tasks.getById(task.getId())).thenReturn(task);
        when(discoveries.getById(row.getId())).thenReturn(row);
        when(client.resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(task.getOriginalUrl(), false));
        when(client.buildTaskPayload(any(), any(), any(), any())).thenReturn(new LinkedHashMap<>());
        when(client.runTaskNow(any())).thenReturn("transfer".equals(outcome) ? "转存失败" : "ok");
        if ("share".equals(outcome)) when(shares.ensureShareUrl(task)).thenThrow(new IllegalStateException("share failed"));
        if ("success".equals(outcome)) when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/owned");

        var result = service.submitSelected(task.getId());

        assertEquals("success".equals(outcome) ? 1 : 0, result.getSubmitted());
        assertEquals("success".equals(outcome) ? 0 : 1, result.getFailed());
        assertTrue(task.getSavedPath().endsWith("-901"));
        verify(client).runTaskNow(any());
        verify(client, never()).addTask(any());
        verify(hub, never()).enqueue(any());
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.submitSelected(task.getId()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "ADMIN_MANUAL, '', T1e2, ?pwd=T1e2, ok",
            "ADMIN_MANUAL, ?pwd=T1e2, T1e2, ?pwd=T1e2, ok",
            "ADMIN_MANUAL, '',, '', ok",
            "ADMIN_MANUAL, '', T1e2, ?pwd=T1e2, 转存失败",
            "ADMIN_MANUAL, ?pwd=K8n9, T1e2,, conflict",
            "ADMIN_MANUAL, '', T1e2,, changed",
            "GYING, '', T1e2, '', ok"
    })
    void selectedQuarkCodeOnlyTravelsToTheMatchingManualShare(
            String source, String query, String code, String expectedQuery, String outcome) throws Exception {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var client = mock(QuarkAutoSaveClient.class);
        var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var movies = mock(IMovieMetadataService.class);
        var mapper = new ObjectMapper();
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks,
                discoveries, mock(IResourceHubTaskService.class), movies, mapper);
        var movie = new MovieMetadata();
        movie.setId("film"); movie.setTitleCn("测试影片"); movie.setCategory("mv"); movie.setRegions(List.of("美国"));
        String base = "https://pan.quark.cn/s/manual";
        String folder = "#/list/share/selected";
        var task = new QuarkTransferTask();
        task.setId(1L); task.setDiscoveryResultId(2L); task.setMovieId(movie.getId());
        task.setOriginalUrl(base + query); task.setStatus("PENDING"); task.setAttempts(0);
        var row = new ResourceDiscoveryResult();
        row.setId(task.getDiscoveryResultId()); row.setMovieId(movie.getId()); row.setSource(source);
        row.setProvider("QUARK"); row.setCode(code); row.setTitle(movie.getTitleCn());
        row.setOriginalUrl("changed".equals(outcome) ? base + "-other" : task.getOriginalUrl());
        when(movies.getById(movie.getId())).thenReturn(movie);
        when(tasks.getById(task.getId())).thenReturn(task);
        when(discoveries.getById(row.getId())).thenReturn(row);
        when(client.resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> new QuarkAutoSaveClient.MovieShareSelection(call.getArgument(0, String.class) + folder, true));
        when(client.buildTaskPayload(any(), any(), any(), any()))
                .thenAnswer(call -> Map.of("shareurl", call.getArgument(1, String.class)));
        when(client.runTaskNow(any())).thenAnswer(call -> outcome + " " + call.getArgument(0, Map.class).get("shareurl"));
        when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/owned");

        var result = service.submitSelected(task.getId());

        assertEquals(base + query, task.getOriginalUrl());
        assertEquals("ok".equals(outcome) ? 0 : 1, result.getFailed());
        assertFalse(result.getErrors().toString().contains("T1e2"));
        assertFalse(String.valueOf(task.getLastError()).contains("T1e2"));
        assertFalse(String.valueOf(row.getFailureReason()).contains("T1e2"));
        if (expectedQuery == null) {
            org.mockito.Mockito.verifyNoInteractions(client, shares);
            return;
        }
        verify(client).resolveMovieShareUrl(eq(base + expectedQuery), any(), any(), any(), any(), any(), any());
        verify(client).runTaskNow(Map.of("shareurl", base + expectedQuery + folder));
        assertEquals(base + folder, mapper.readTree(task.getRequestPayload()).path("shareurl").asText());
        assertFalse(task.getResponsePayload().contains("T1e2"));
    }

    @Test
    void bothPendingQueuesExcludeExplicitlyDeferredQuarkTransfersBeforeLimit() {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var tasks = mock(IQuarkTransferTaskService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, mock(QuarkAutoSaveClient.class),
                mock(IQuarkShareService.class), tasks, null, null, null, new ObjectMapper());
        when(tasks.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            assertTrue(query.getSqlSegment().contains("$.deferTransfer"));
            return new java.util.ArrayList<QuarkTransferTask>();
        });
        assertEquals(0, service.submitPending(1).getSubmitted());
        verify(tasks, times(2)).list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    @Test
    void canonicalMovieNameIncludesQualityAndSubtitlesWithoutMovingAnAlreadySavedFolder() {
        var properties = new ResourceHubProperties();
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, mock(QuarkAutoSaveClient.class),
                mock(IQuarkShareService.class), mock(IQuarkTransferTaskService.class), discoveries,
                mock(IResourceHubTaskService.class), mock(IMovieMetadataService.class), new ObjectMapper());
        var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国")); movie.setId("thunderbolts"); movie.setTitleCn("雷霆特攻队*");
        movie.setCategory("mv"); movie.setTmdbType("movie"); movie.setSeason(1); movie.setYear(2025);
        movie.setGenres(List.of("剧情", "科幻", "动作"));
        var task = new QuarkTransferTask(); task.setMovieId(movie.getId()); task.setDiscoveryResultId(1L);
        var discovery = new ResourceDiscoveryResult(); discovery.setTitle("雷霆特攻队* 第1季 4K 中文字幕");
        when(discoveries.getById(1L)).thenReturn(discovery);
        String name = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "buildTaskName", movie, task);
        String path = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "buildSavePath", movie, task);
        assertEquals("【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)", name);
        assertEquals("/GYing Resource Hub/movie/【剧情科幻动作】雷霆特攻队_ 4K 中文字幕 (2025)（thunderbolts）", path);
        task.setSavedPath("/previous/雷霆特攻队 第1季");
        assertEquals(task.getSavedPath(), org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "buildSavePath", movie, task));
    }

    @Test
    void movieWithHistoricalSeasonOneUsesDirectMovieTransfer() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(false);
        QuarkAutoSaveClient autoSaveClient = mock(QuarkAutoSaveClient.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IQuarkTransferTaskService taskService = mock(IQuarkTransferTaskService.class);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        QuarkTransferRunnerServiceImpl service = new QuarkTransferRunnerServiceImpl(
                properties,
                autoSaveClient,
                shareService,
                taskService,
                discoveryService,
                mock(IResourceHubTaskService.class),
                movieService,
                new ObjectMapper());

        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(506L);
        task.setMovieId("tmdb_movie_1275779");
        task.setDiscoveryResultId(1980L);
        task.setOriginalUrl("https://pan.quark.cn/s/76db56bb540c");
        task.setStatus("FAILED");
        task.setAttempts(4);
        task.setRequestPayload("""
                {"taskname":"揭秘日 第1季","shareurl":"https://pan.quark.cn/s/76db56bb540c",
                 "savepath":"/GYing Resource Hub/movie/揭秘日/第1季","update_subdir":".*"}
                """);

        MovieMetadata movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId(task.getMovieId());
        movie.setTitleCn("揭秘日");
        movie.setYear(2026);
        movie.setCategory("mv");
        movie.setSeason(1);

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(task.getDiscoveryResultId());
        discovery.setTitle("揭秘日 4K HDR");

        when(taskService.getById(506L)).thenReturn(task);
        when(movieService.getById(task.getMovieId())).thenReturn(movie);
        when(discoveryService.getById(task.getDiscoveryResultId())).thenReturn(discovery);
        when(autoSaveClient.resolveMovieShareUrl(
                task.getOriginalUrl(),
                movie.getTitleCn(),
                movie.getTitleEn(),
                movie.getAliases(),
                movie.getYear(), discovery.getTitle(), movie.getTmdbId()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(task.getOriginalUrl(), false));
        when(autoSaveClient.buildTaskPayload(anyString(), anyString(), anyString(), any()))
                .thenAnswer(invocation -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("taskname", invocation.getArgument(0));
                    payload.put("shareurl", invocation.getArgument(1));
                    payload.put("savepath", invocation.getArgument(2));
                    payload.put("update_subdir", invocation.getArgument(3));
                    return payload;
                });
        when(autoSaveClient.addTask(any()))
                .thenReturn(new ObjectMapper().createObjectNode().put("code", 200));
        when(shareService.ensureShareUrl(task))
                .thenReturn("https://pan.quark.cn/s/own-share");

        var result = service.submitOne(506L);

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        assertEquals("/GYing Resource Hub/movie/揭秘日 4K (2026)（tmdb_movie_1275779）", task.getSavedPath());
        assertFalse(task.getRequestPayload().contains("第1季"));
        assertFalse(task.getRequestPayload().contains("\"update_subdir\":\".*\""));
        assertFalse(task.getRequestPayload().contains("\"update_subdir\":null"));
        verify(autoSaveClient, never()).resolveSeasonShareUrl(anyString(), anyInt(), any());
    }

    @Test
    void movieCollectionUsesMatchedDirectoryAndRecursiveTransfer() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(false);
        QuarkAutoSaveClient autoSaveClient = mock(QuarkAutoSaveClient.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IQuarkTransferTaskService taskService = mock(IQuarkTransferTaskService.class);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        QuarkTransferRunnerServiceImpl service = new QuarkTransferRunnerServiceImpl(
                properties,
                autoSaveClient,
                shareService,
                taskService,
                discoveryService,
                mock(IResourceHubTaskService.class),
                movieService,
                new ObjectMapper());

        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(766L);
        task.setMovieId("G2ez");
        task.setDiscoveryResultId(2515L);
        task.setOriginalUrl("https://pan.quark.cn/s/c6ba183fdded");
        task.setStatus("FAILED");
        task.setRequestPayload("""
                {"taskname":"人生七年8","shareurl":"https://pan.quark.cn/s/c6ba183fdded",
                 "savepath":"/GYing Resource Hub/movie/人生七年8","update_subdir":""}
                """);

        MovieMetadata movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId(task.getMovieId());
        movie.setTitleCn("人生七年8");
        movie.setTitleEn("56 Up");
        movie.setYear(2012);
        movie.setCategory("mv");

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(task.getDiscoveryResultId());
        discovery.setTitle("人生七年 1-9 部合集");

        String selectedUrl = task.getOriginalUrl() + "#/list/share/4369a83d53f64e8baff518a7fe3bc1d1";
        when(taskService.getById(766L)).thenReturn(task);
        when(movieService.getById(task.getMovieId())).thenReturn(movie);
        when(discoveryService.getById(task.getDiscoveryResultId())).thenReturn(discovery);
        when(autoSaveClient.resolveMovieShareUrl(
                task.getOriginalUrl(),
                movie.getTitleCn(),
                movie.getTitleEn(),
                movie.getAliases(),
                movie.getYear(), discovery.getTitle(), movie.getTmdbId()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(selectedUrl, true));
        when(autoSaveClient.addTask(any()))
                .thenReturn(new ObjectMapper().createObjectNode().put("code", 200));
        when(shareService.ensureShareUrl(task))
                .thenReturn("https://pan.quark.cn/s/own-share");

        var result = service.submitOne(766L);

        assertEquals(1, result.getSubmitted());
        assertEquals(0, result.getFailed());
        assertTrue(task.getRequestPayload().contains(selectedUrl));
        assertTrue(task.getRequestPayload().contains("\"update_subdir\":\".*\""));
        verify(autoSaveClient, never()).resolveSeasonShareUrl(anyString(), anyInt(), any());
    }

    @Test
    void seasonCollectionKeepsWholeShareAndUsesSeriesFolder() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(false);
        QuarkAutoSaveClient autoSaveClient = mock(QuarkAutoSaveClient.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IQuarkTransferTaskService taskService = mock(IQuarkTransferTaskService.class);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        QuarkTransferRunnerServiceImpl service = new QuarkTransferRunnerServiceImpl(
                properties, autoSaveClient, shareService, taskService, discoveryService,
                mock(IResourceHubTaskService.class), movieService, new ObjectMapper());

        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(9001L);
        task.setMovieId("gying_tv_game_of_thrones_s8");
        task.setDiscoveryResultId(9002L);
        task.setOriginalUrl("https://pan.quark.cn/s/all-seasons");
        task.setStatus("PENDING");

        MovieMetadata movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId(task.getMovieId());
        movie.setTitleCn("权力的游戏 第八季");
        movie.setCategory("tv");
        movie.setSeason(8);

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(task.getDiscoveryResultId());
        discovery.setTitle("权力的游戏 1-8季合集 4K");

        when(taskService.getById(task.getId())).thenReturn(task);
        when(movieService.getById(task.getMovieId())).thenReturn(movie);
        when(discoveryService.getById(task.getDiscoveryResultId())).thenReturn(discovery);
        when(autoSaveClient.buildTaskPayload(anyString(), anyString(), anyString(), any()))
                .thenAnswer(invocation -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("taskname", invocation.getArgument(0));
                    payload.put("shareurl", invocation.getArgument(1));
                    payload.put("savepath", invocation.getArgument(2));
                    payload.put("update_subdir", invocation.getArgument(3));
                    return payload;
                });
        when(autoSaveClient.addTask(any()))
                .thenReturn(new ObjectMapper().createObjectNode().put("code", 200));
        when(shareService.ensureShareUrl(task))
                .thenReturn("https://pan.quark.cn/s/owned-collection");

        var result = service.submitOne(task.getId());

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals("/GYing Resource Hub/tv/权力的游戏 第1-8季合集 4K（gying_tv_game_of_thrones_s8）", task.getSavedPath());
        assertTrue(task.getRequestPayload().contains(task.getOriginalUrl()));
        assertTrue(task.getRequestPayload().contains("权力的游戏 第1-8季合集 4K"));
        assertTrue(task.getRequestPayload().contains("\"update_subdir\":\".*\""));
        verify(autoSaveClient, never()).resolveSeasonShareUrl(anyString(), anyInt(), any());
    }

    @Test
    void reportedFiveSeasonCollectionRunsOnceFromItsRootForTheFourthSeasonSearch() throws Exception {
        String title = "✅✅✅单身即地狱（5季合）4K高码率 韩语中字 【类型：爱情 / 真人秀】【440G】";
        var fixture = temporaryFourthSeasonTransfer(title);

        var result = fixture.service().submitOne(fixture.task().getId());

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        ArgumentCaptor<Map> request = ArgumentCaptor.forClass(Map.class);
        verify(fixture.client(), times(1)).runTaskNow(request.capture(), eq("a".repeat(64)));
        Map<?, ?> payload = request.getValue();
        assertEquals(fixture.task().getOriginalUrl(), payload.get("shareurl"));
        assertEquals(".*", payload.get("update_subdir"));
        assertEquals("单身即地狱 第1-5季合集 4K 中文字幕", payload.get("taskname"));
        assertEquals(Map.of("0", "d".repeat(64) + ":10"), payload.get("qq_file_plan"));
        assertEquals("QQ_BOT", payload.get("origin"));
        assertEquals("a".repeat(64), payload.get(QqTransferMarker.QUARK_ACCOUNT_ID));
        assertEquals("/GYing QQ Temp/quark-25940", payload.get("savepath"));
        assertEquals(payload.get("savepath"), fixture.task().getSavedPath());
        var persisted = new ObjectMapper().readTree(fixture.task().getRequestPayload());
        assertEquals(fixture.task().getOriginalUrl(), persisted.path("shareurl").asText());
        assertEquals(".*", persisted.path("update_subdir").asText());
        assertFalse(persisted.has("qq_file_plan"));
        verify(fixture.client(), never()).addTask(any());
        verify(fixture.client(), never()).resolveSeasonShareUrl(anyString(), anyInt(), any());
        verify(fixture.client(), never()).resolveSeasonShareUrl(anyString(), anyInt(), any(), any());
        verify(fixture.hub(), never()).enqueue(any());
    }

    @Test
    void anOrdinaryFourthSeasonCandidateStillUsesItsMatchingSeasonDirectory() {
        String title = "单身即地狱 第四季 4K";
        var fixture = temporaryFourthSeasonTransfer(title);
        String seasonUrl = fixture.task().getOriginalUrl() + "#/list/share/season-four";
        when(fixture.client().resolveSeasonShareUrl(fixture.task().getOriginalUrl(), 4, title, "单身即地狱",
                "单身即地狱第四季", null, null, null))
                .thenReturn(seasonUrl);

        var result = fixture.service().submitOne(fixture.task().getId());

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        verify(fixture.client(), times(1)).resolveSeasonShareUrl(
                fixture.task().getOriginalUrl(), 4, title, "单身即地狱", "单身即地狱第四季", null, null, null);
        ArgumentCaptor<Map> request = ArgumentCaptor.forClass(Map.class);
        verify(fixture.client(), times(1)).runTaskNow(request.capture(), eq("a".repeat(64)));
        assertEquals(seasonUrl, request.getValue().get("shareurl"));
        assertEquals(Map.of("season-four", "d".repeat(64) + ":10"), request.getValue().get("qq_file_plan"));
        assertEquals("单身即地狱 第4季 4K", request.getValue().get("taskname"));
        assertEquals("QQ_BOT", request.getValue().get("origin"));
        assertEquals("a".repeat(64), request.getValue().get(QqTransferMarker.QUARK_ACCOUNT_ID));
        verify(fixture.client(), never()).addTask(any());
    }

    private record TemporarySeasonTransfer(
            QuarkTransferRunnerServiceImpl service,
            QuarkAutoSaveClient client,
            QuarkTransferTask task,
            IResourceHubTaskService hub) { }

    private TemporarySeasonTransfer temporaryFourthSeasonTransfer(String title) {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(true);
        var client = mock(QuarkAutoSaveClient.class);
        var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var hub = mock(IResourceHubTaskService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new QuarkTransferRunnerServiceImpl(
                properties, client, shares, tasks, discoveries, hub, movies, new ObjectMapper());
        var task = new QuarkTransferTask();
        task.setId(25940L);
        task.setMovieId("VPL8");
        task.setDiscoveryResultId(11533L);
        task.setOriginalUrl("https://pan.quark.cn/s/five-season-fixture");
        task.setStatus("PENDING");
        task.setRequestPayload(QqTransferMarker.payload("/GYing QQ Temp/quark-25940"));
        var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId("VPL8");
        movie.setTitleCn("单身即地狱第四季");
        movie.setSeriesName("单身即地狱");
        movie.setCategory("tv");
        movie.setSeason(4);
        var discovery = new ResourceDiscoveryResult();
        discovery.setId(11533L);
        discovery.setMovieId(movie.getId());
        discovery.setProvider("QUARK");
        discovery.setTitle(title);
        when(tasks.getById(task.getId())).thenReturn(task);
        when(tasks.updateById(any(QuarkTransferTask.class))).thenReturn(true);
        when(client.forQqTransfer(anyString())).thenReturn(client);
        when(client.buildQqFilePlan(anyString(), eq(true))).thenAnswer(call -> {
            String url = call.getArgument(0);
            String folder = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "0";
            return Map.of(folder, "d".repeat(64) + ":10");
        });
        when(client.getConfiguredAccountIds()).thenReturn(List.of("a".repeat(64), "b".repeat(64)));
        when(discoveries.getById(discovery.getId())).thenReturn(discovery);
        when(movies.getById(movie.getId())).thenReturn(movie);
        when(client.buildTaskPayload(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskname", call.getArgument(0));
            payload.put("shareurl", call.getArgument(1));
            payload.put("savepath", call.getArgument(2));
            payload.put("update_subdir", call.getArgument(3));
            return payload;
        });
        when(client.runTaskNow(any(), eq("a".repeat(64)))).thenReturn(
                "data: GYING_QQ_TRANSFER_COMPLETE account_bound=true\n\ndata: [DONE]\n\n");
        when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/owned-fixture");
        return new TemporarySeasonTransfer(service, client, task, hub);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void weeklyTransfersNeverRegisterDailyFollowUps(boolean immediate) {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true); properties.getQuark().setRunImmediately(immediate);
        var client = mock(QuarkAutoSaveClient.class);
        var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var hub = mock(IResourceHubTaskService.class);
        var movies = mock(IMovieMetadataService.class);
        var movie = new MovieMetadata(); movie.setRegions(List.of("美国"));
        when(movies.getById(any())).thenReturn(movie);
        when(client.resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection("https://pan.quark.cn/s/fixture", false));
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks,
                mock(IResourceDiscoveryResultService.class), hub, movies, new ObjectMapper());
        var task = new QuarkTransferTask();
        task.setId(51L); task.setMovieId("fixture"); task.setStatus("PENDING");
        task.setOriginalUrl("https://pan.quark.cn/s/fixture");
        task.setRequestPayload("{\"origin\":\"GYING_WEEKLY_ONE_SHOT\"}");
        when(tasks.getById(51L)).thenReturn(task);
        when(client.buildTaskPayload(any(), any(), any(), any())).thenReturn(new LinkedHashMap<>());
        when(client.runTaskNow(any())).thenReturn("ok");
        var result = service.submitOne(51L);
        verify(client, never()).addTask(any());
        verify(client, never()).forQqTransfer(any());
        verify(hub, never()).enqueue(any());
        assertTrue(task.getRequestPayload().contains("GYING_WEEKLY_ONE_SHOT"));
        if (immediate) { verify(client).runTaskNow(any()); assertEquals(1, result.getSubmitted()); }
        else { verify(client, never()).runTaskNow(any()); assertEquals(1, result.getFailed()); }
    }
    @Test void disabledQuarkPolicyBlocksBatchAndDirectCallsBeforeTaskOrAccountAccess() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        properties.getQuark().setTransferEnabled(false);
        var client = mock(QuarkAutoSaveClient.class);
        var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var hub = mock(IResourceHubTaskService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries, hub, movies, new ObjectMapper());
        for (boolean batch : new boolean[] {true, false}) {
            var error = org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> { if (batch) service.submitPending(2); else service.submitOne(42L); });
            assertEquals(409, error.getStatusCode().value());
        }
        org.mockito.Mockito.verifyNoInteractions(client, shares, tasks, discoveries, hub, movies);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"唐朝诡事录 全三部 (2025)", "唐朝诡事录 1-3部合集 (2025)", "唐朝诡事录 两季 (2022)"})
    void verifiedPartCollectionKeepsTheOriginalShareAndSeriesSavePath(String title) throws Exception {
        var fixture = firstSeasonPartTransfer(title);
        when(fixture.client().resolveSeasonShareUrl(fixture.task().getOriginalUrl(), 1, title,
                "唐朝诡事录", "唐朝诡事录", null, "唐朝诡事录之西行 / 唐朝诡事录之长安", 2022))
                .thenReturn(fixture.task().getOriginalUrl());

        var result = fixture.service().submitOne(fixture.task().getId());

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        String name = "唐朝诡事录 " + (title.contains("两季") ? "合集" : "第1-3季合集") + " (2022)";
        assertEquals("/GYing Resource Hub/tv/" + name + "（EbRy）", fixture.task().getSavedPath());
        var request = new ObjectMapper().readTree(fixture.task().getRequestPayload());
        assertEquals(name, request.path("taskname").asText());
        assertEquals(fixture.task().getOriginalUrl(), request.path("shareurl").asText());
        assertEquals(".*", request.path("update_subdir").asText());
        verify(fixture.client()).resolveSeasonShareUrl(fixture.task().getOriginalUrl(), 1, title,
                "唐朝诡事录", "唐朝诡事录", null, "唐朝诡事录之西行 / 唐朝诡事录之长安", 2022);
        verify(fixture.client(), times(1)).addTask(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"唐朝诡事录 全三部 (2025)", "唐朝诡事录 1-3部合集 (2025)", "唐朝诡事录 两季 (2022)"})
    void rejectedPartCollectionNeverStartsRemoteTransfer(String title) {
        var fixture = firstSeasonPartTransfer(title);
        when(fixture.client().resolveSeasonShareUrl(fixture.task().getOriginalUrl(), 1, title,
                "唐朝诡事录", "唐朝诡事录", null, "唐朝诡事录之西行 / 唐朝诡事录之长安", 2022))
                .thenThrow(new IllegalStateException("Quark source has no verified direct video scope for requested season in series collection"));

        var result = fixture.service().submitOne(fixture.task().getId());

        assertEquals(1, result.getFailed());
        assertEquals(0, result.getSubmitted());
        assertEquals("FAILED", fixture.task().getStatus());
        assertTrue(fixture.task().getLastError().contains("no verified direct video scope"));
        verify(fixture.client(), never()).addTask(any());
        verify(fixture.client(), never()).runTaskNow(any());
        verify(fixture.client(), never()).buildTaskPayload(any(), any(), any(), any());
        verify(fixture.hub(), never()).enqueue(any());
    }

    private TemporarySeasonTransfer firstSeasonPartTransfer(String title) {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.getQuark().setRunImmediately(false);
        var client = mock(QuarkAutoSaveClient.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var movies = mock(IMovieMetadataService.class);
        var shares = mock(IQuarkShareService.class);
        var hub = mock(IResourceHubTaskService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries, hub, movies, new ObjectMapper());
        var task = new QuarkTransferTask();
        task.setId(29980L);
        task.setMovieId("EbRy");
        task.setDiscoveryResultId(11707L);
        task.setOriginalUrl("https://pan.quark.cn/s/series-part-fixture");
        task.setStatus("PENDING");
        var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId("EbRy");
        movie.setTitleCn("唐朝诡事录");
        movie.setSeriesName("唐朝诡事录");
        movie.setCategory("tv");
        movie.setSeason(1);
        movie.setYear(2022);
        movie.setAliases("唐朝诡事录之西行 / 唐朝诡事录之长安");
        var discovery = new ResourceDiscoveryResult();
        discovery.setId(11707L);
        discovery.setTitle(title);
        when(tasks.getById(task.getId())).thenReturn(task);
        when(discoveries.getById(discovery.getId())).thenReturn(discovery);
        when(movies.getById(movie.getId())).thenReturn(movie);
        when(client.buildTaskPayload(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskname", call.getArgument(0));
            payload.put("shareurl", call.getArgument(1));
            payload.put("savepath", call.getArgument(2));
            payload.put("update_subdir", call.getArgument(3));
            return payload;
        });
        when(client.addTask(any())).thenReturn(new ObjectMapper().createObjectNode().put("code", 200));
        when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/series-owned-fixture");
        return new TemporarySeasonTransfer(service, client, task, hub);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"tv,真人秀,1,PROGRAM", "tv,剧情,1,SEASON", "tv,真人秀,4,SEASON", "ac,动画,1,SEASON", "mv,真人秀,1,MOVIE"})
    void realityProgramsUseProgramScopeWhileMoviesAndExplicitSeasonsKeepTheirOwnResolvers(
            String category, String genre, int season, String resolver) throws Exception {
        var properties = new ResourceHubProperties(); properties.setEnabled(true); properties.getQuark().setRunImmediately(false);
        var client = mock(QuarkAutoSaveClient.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var movies = mock(IMovieMetadataService.class);
        var shares = mock(IQuarkShareService.class);
        var hub = mock(IResourceHubTaskService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries, hub, movies, new ObjectMapper());
        var task = new QuarkTransferTask(); task.setId(30001L); task.setMovieId("program-scope");
        task.setDiscoveryResultId(11753L); task.setStatus("PENDING"); task.setOriginalUrl("https://pan.quark.cn/s/media-scope");
        var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国")); movie.setId(task.getMovieId()); movie.setTitleCn("后会友期");
        movie.setSeriesName("后会友期"); movie.setCategory(category); movie.setGenres(List.of(genre)); movie.setSeason(season); movie.setYear(2026);
        var discovery = new ResourceDiscoveryResult(); discovery.setId(11753L); discovery.setTitle("后会友期 (2026) 更新20261211期");
        when(tasks.getById(task.getId())).thenReturn(task);
        when(discoveries.getById(discovery.getId())).thenReturn(discovery);
        when(movies.getById(movie.getId())).thenReturn(movie);
        String selected = task.getOriginalUrl() + "#/list/share/video-scope";
        when(client.resolveProgramShareUrl(task.getOriginalUrl(), discovery.getTitle(), "后会友期", "后会友期", null, null, 2026))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(selected, false));
        when(client.resolveMovieShareUrl(task.getOriginalUrl(), "后会友期", null, null, 2026, discovery.getTitle(), movie.getTmdbId()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(selected, false));
        when(client.resolveSeasonShareUrl(task.getOriginalUrl(), season, discovery.getTitle(), "后会友期", "后会友期", null, null, 2026))
                .thenReturn(selected);
        when(client.buildTaskPayload(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskname", call.getArgument(0)); payload.put("shareurl", call.getArgument(1));
            payload.put("savepath", call.getArgument(2)); payload.put("update_subdir", call.getArgument(3)); return payload;
        });
        when(client.addTask(any())).thenReturn(new ObjectMapper().createObjectNode().put("code", 200));
        when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/media-owned");

        var result = service.submitOne(task.getId());

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        var request = new ObjectMapper().readTree(task.getRequestPayload());
        assertEquals(selected, request.path("shareurl").asText());
        if ("PROGRAM".equals(resolver)) {
            verify(client).resolveProgramShareUrl(task.getOriginalUrl(), discovery.getTitle(), "后会友期", "后会友期", null, null, 2026);
            assertFalse(request.path("taskname").asText().contains("第1季"));
            assertFalse(task.getSavedPath().contains("第1季"));
            assertFalse(request.hasNonNull("update_subdir"));
            verify(client, never()).resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any());
            verify(client, never()).resolveSeasonShareUrl(any(), anyInt(), any(), any(), any(), any(), any(), any());
        } else if ("SEASON".equals(resolver)) {
            verify(client).resolveSeasonShareUrl(task.getOriginalUrl(), season, discovery.getTitle(), "后会友期", "后会友期", null, null, 2026);
            assertEquals(".*", request.path("update_subdir").asText());
            verify(client, never()).resolveProgramShareUrl(any(), any(), any(), any(), any(), any(), any());
        } else {
            verify(client).resolveMovieShareUrl(task.getOriginalUrl(), "后会友期", null, null, 2026, discovery.getTitle(), movie.getTmdbId());
            assertFalse(task.getSavedPath().contains("第1季"));
            verify(client, never()).resolveSeasonShareUrl(any(), anyInt(), any(), any(), any(), any(), any(), any());
            verify(client, never()).resolveProgramShareUrl(any(), any(), any(), any(), any(), any(), any());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0"})
    void typedSeriesWithMissingSeasonNeverUsesMovieResolver(String seasonText) {
        var properties = new ResourceHubProperties(); properties.setEnabled(true); properties.getQuark().setRunImmediately(false);
        var client = mock(QuarkAutoSaveClient.class); var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class); var movies = mock(IMovieMetadataService.class);
        var shares = mock(IQuarkShareService.class);
        var service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries,
                mock(IResourceHubTaskService.class), movies, new ObjectMapper());
        var task = new QuarkTransferTask(); task.setId(30005L); task.setMovieId("unspecified-series");
        task.setDiscoveryResultId(11005L); task.setStatus("PENDING"); task.setOriginalUrl("https://pan.quark.cn/s/fixture");
        var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国")); movie.setId(task.getMovieId()); movie.setTitleCn("云初令");
        movie.setCategory("tv"); movie.setTmdbType("tv"); movie.setGenres(List.of("剧情")); movie.setYear(2026);
        movie.setSeason(seasonText == null || seasonText.isEmpty() ? null : Integer.valueOf(seasonText));
        var discovery = new ResourceDiscoveryResult(); discovery.setId(11005L); discovery.setTitle("云初令(2026)更19集");
        when(tasks.getById(task.getId())).thenReturn(task); when(movies.getById(movie.getId())).thenReturn(movie);
        when(discoveries.getById(discovery.getId())).thenReturn(discovery);
        String selected = task.getOriginalUrl() + "#/list/share/series";
        when(client.resolveSeriesShareUrl(task.getOriginalUrl(), discovery.getTitle(), "云初令", "云初令", null, null, 2026))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(selected, true));
        when(client.buildTaskPayload(anyString(), anyString(), anyString(), any())).thenAnswer(call -> new LinkedHashMap<>(
                Map.of("taskname",call.getArgument(0),"shareurl",call.getArgument(1),"savepath",call.getArgument(2),"update_subdir",call.getArgument(3))));
        when(client.addTask(any())).thenReturn(new ObjectMapper().createObjectNode().put("code",200));
        when(shares.ensureShareUrl(task)).thenReturn("https://pan.quark.cn/s/own-fixture");
        var result = service.submitOne(task.getId());
        assertEquals(1,result.getSubmitted(),result.getErrors().toString());
        verify(client).resolveSeriesShareUrl(task.getOriginalUrl(), discovery.getTitle(), "云初令", "云初令", null, null, 2026);
        verify(client,never()).resolveMovieShareUrl(any(),any(),any(),any(),any(),any(),any());
        assertFalse(task.getRequestPayload().contains("第1季"));
        assertFalse(task.getSavedPath().contains("第1季"));
        assertTrue(task.getRequestPayload().contains(selected));
    }

}
