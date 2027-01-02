package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.BaiduScopeTestAssertions.*;
import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IXunleiTransferTaskService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ResourceDiscoveryServiceImplTest {

    private ResourceHubProperties properties;
    private PanSouClient panSouClient;
    private GyingSourceWorkflowService gyingWorkflow;
    private IMovieMetadataService movieService;
    private IResourceHubTaskService taskService;
    private IResourceDiscoveryResultService discoveryService;
    private IQuarkTransferTaskService quarkTransferTaskService;
    private IResourceLinkService resourceLinkService;
    private IXunleiTransferTaskService xunleiTransferTaskService;
    private ResourceDiscoveryServiceImpl service;
    private MovieMetadata movie;
    private ResourceHubTask task;

    @BeforeEach
    void setUp() {
        properties = new ResourceHubProperties();
        properties.getXunlei().setEnabled(true);
        properties.setEnabled(true);
        properties.getGying().setDiscoveryEnabled(true);
        panSouClient = mock(PanSouClient.class);
        gyingWorkflow = mock(GyingSourceWorkflowService.class);
        movieService = mock(IMovieMetadataService.class);
        taskService = mock(IResourceHubTaskService.class);
        discoveryService = mock(IResourceDiscoveryResultService.class);
        quarkTransferTaskService = mock(IQuarkTransferTaskService.class);
        resourceLinkService = mock(IResourceLinkService.class);
        xunleiTransferTaskService = mock(IXunleiTransferTaskService.class);
        service = new ResourceDiscoveryServiceImpl(
                properties,
                panSouClient,
                gyingWorkflow,
                movieService,
                taskService,
                discoveryService,
                quarkTransferTaskService,
                resourceLinkService,
                xunleiTransferTaskService,
                new ObjectMapper());

        movie = new MovieMetadata();
        movie.setId("tmdb_movie_278");
        movie.setTitleCn("肖申克的救赎");
        movie.setCategory("mv");
        movie.setRegions(List.of("美国"));
        movie.setStatus("ACTIVE");
        task = new ResourceHubTask();
        task.setId(1L);
        task.setTaskType("RESOURCE_DISCOVERY");
        task.setMovieId(movie.getId());
        task.setSource("AUTO");
        task.setKeyword("肖申克的救赎 1994");
        when(taskService.getById(1L)).thenReturn(task);
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(panSouClient.checkLink(any(DiscoveredResource.class)))
                .thenReturn(new LinkCheckResult("https://pan.quark.cn/s/test", false, false, "unchecked"));
    }

    @Test
    void usesGyingWithoutCallingPanSouWhenStrictResourcesExist() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(resource(
                "肖申克的救赎 1994 4K", "https://pan.quark.cn/s/gying", "GYING")));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(1, result.getDiscovered());
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        ArgumentCaptor<ResourceDiscoveryResult> saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture());
        assertEquals("GYING", saved.getValue().getSource());
    }

    @Test
    void supplementsGyingQuarkResultsWithXunleiCandidates() {
        DiscoveredResource gying = resource(
                "鑲栫敵鍏嬬殑鏁戣祹 4K", "https://pan.quark.cn/s/gying", "GYING");
        DiscoveredResource xunlei = resource(
                "鑲栫敵鍏嬬殑鏁戣祹 4K 杩呴浄", "https://pan.xunlei.com/s/xunlei", "PANSOU");
        xunlei.setProvider("XUNLEI");
        movie.setTitleCn("Movie");
        movie.setTitleEn("Movie");
        task.setKeyword("Movie");
        gying.setTitle("Movie 4K");
        xunlei.setTitle("Movie 4K XUNLEI");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(gying));
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(xunlei));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(2, result.getDiscovered());
        verify(panSouClient).searchClouds(anyString(), any(), anyInt());
        verify(xunleiTransferTaskService).save(any(XunleiTransferTask.class));
    }

    @Test
    void supplementsGyingXunleiResultsWithQuarkCandidates() {
        DiscoveredResource gying = resource(
                "Movie 4K 迅雷", "https://pan.xunlei.com/s/gying", "GYING");
        gying.setProvider("XUNLEI");
        DiscoveredResource quark = resource(
                "Movie 4K 夸克", "https://pan.quark.cn/s/quark", "PANSOU");
        quark.setProvider("QUARK");
        movie.setTitleCn("Movie");
        movie.setTitleEn("Movie");
        task.setKeyword("Movie");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(gying));
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of(quark));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(2, result.getDiscovered());
        verify(panSouClient).searchQuark(anyString(), anyInt());
        verify(quarkTransferTaskService).save(any(QuarkTransferTask.class));
    }

    @Test
    void fallsBackToPanSouAndCountsUnrelatedResultsWithoutPersistingThem() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of(resource(
                "完美世界 4K 合集 最新", "https://pan.quark.cn/s/noise", "PANSOU")));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(0, result.getDiscovered());
        assertEquals(1, result.getRejected());
        verify(discoveryService, never()).save(any());
    }

    @Test
    void interactiveTelegramRoundUsesOnlySupplementalSourceAndDoesNotTransfer() {
        properties.getPansou().setTelegramFallbackEnabled(true);
        task.setSource("QQ_BOT");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","keyword":"肖申克的救赎","telegramOnly":true,"providers":["QUARK"]}
                """);
        DiscoveredResource telegram = resource(
                "肖申克的救赎 4K", "https://pan.quark.cn/s/fixture-tg", "PANSOU");
        telegram.setSourceRef("TG:fixture:42");
        when(panSouClient.searchTelegram("肖申克的救赎", Set.of("QUARK"), 10)).thenReturn(List.of(telegram));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(1, result.getDiscovered());
        assertEquals(0, result.getTransferTasksCreated());
        verify(panSouClient).searchTelegram("肖申克的救赎", Set.of("QUARK"), 10);
        verifyNoMoreInteractions(panSouClient);
        verifyNoInteractions(gyingWorkflow, quarkTransferTaskService);
        ArgumentCaptor<ResourceDiscoveryResult> saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture());
        assertEquals("TG:fixture:42", saved.getValue().getSourceRef());
    }

    @Test
    void disabledTelegramFallbackDoesNotIssueTelegramQuery() {
        properties.getPansou().setTelegramFallbackEnabled(false);
        task.setSource("QQ_BOT");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","keyword":"肖申克的救赎","telegramOnly":true}
                """);

        assertEquals(0, service.runTask(1L).getDiscovered());
        verifyNoInteractions(panSouClient, gyingWorkflow, discoveryService);
    }

    @Test
    void keepsQuarkAndXunleiCandidatesWhenQuarkHasMoreResults() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        DiscoveredResource quark = resource(
                "肖申克的救赎 4K", "https://pan.quark.cn/s/quark", "PANSOU");
        DiscoveredResource xunlei = resource(
                "肖申克的救赎 4K 迅雷", "https://pan.xunlei.com/s/xunlei", "PANSOU");
        xunlei.setProvider("XUNLEI");
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of(quark));
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(xunlei));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(2, result.getDiscovered());
        verify(discoveryService, org.mockito.Mockito.times(2)).save(any(ResourceDiscoveryResult.class));
        verify(panSouClient).checkLink(quark);
        verify(panSouClient).checkLink(xunlei);
    }

    @Test
    void letsXunleiTransferApiValidateCandidateWhenPanSouReportsBad() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        DiscoveredResource xunlei = resource(
                "肖申克的救赎 4K 迅雷", "https://pan.xunlei.com/s/xunlei", "PANSOU");
        xunlei.setProvider("XUNLEI");
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of());
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(xunlei));
        when(panSouClient.checkLink(xunlei))
                .thenReturn(new LinkCheckResult(xunlei.getUrl(), true, false, "bad"));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(1, result.getDiscovered());
        ArgumentCaptor<ResourceDiscoveryResult> discovery =
                ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(discovery.capture());
        assertEquals("DISCOVERED", discovery.getValue().getStatus());
        verify(xunleiTransferTaskService).save(any(XunleiTransferTask.class));
    }

    @Test
    void deferredDiscoverySavesCandidatesWithoutCreatingTransferTasks() {
        task.setPayload("""
                {
                  "movieId": "tmdb_movie_278",
                  "keyword": "肖申克的救赎 1994",
                  "source": "AUTO",
                  "maxResults": 10,
                  "deferTransfer": true
                }
                """);
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(resource(
                "肖申克的救赎 4K REMUX",
                "https://pan.quark.cn/s/deferred",
                "GYING")));

        ResourceDiscoveryRunResult result = service.runTask(1L);

        assertEquals(1, result.getDiscovered());
        assertEquals(0, result.getTransferTasksCreated());
        verify(discoveryService).save(any(ResourceDiscoveryResult.class));
        verify(quarkTransferTaskService, never()).save(any());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @Test
    void manualEntriesAreNotRediscoveredEvenByAnOldDeferredRequest() {
        var request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId());
        request.setSource("ADMIN_MANUAL");
        request.setDeferTransfer(true);
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.enqueue(request));
        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("影片发布流"));
        request.setDeferTransfer(false);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.enqueue(request));
        task.setSource("ADMIN_MANUAL");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"ADMIN_MANUAL","deferTransfer":true}
                """);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.runTask(task.getId()));
        verify(taskService, never()).enqueue(any());
        verify(taskService, never()).updateById(any(ResourceHubTask.class));
        verifyNoInteractions(gyingWorkflow, panSouClient, discoveryService, resourceLinkService,
                quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void manualEntryCannotCreateATransferByDiscoveryOrOriginId() {
        var row = discovery(77L, "QUARK", "https://pan.quark.cn/s/manual");
        row.setSource("ADMIN_MANUAL");
        when(discoveryService.getById(row.getId())).thenReturn(row);
        assertFalse(service.ensureTransferTask(row.getId()));
        row.setSource("GYING");
        row.setTaskId(task.getId());
        task.setSource("ADMIN_MANUAL");
        assertFalse(service.ensureTransferTask(row.getId()));
        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void externalDiscoveryCannotTransferAShareManuallyAddedSinceTheSearch() {
        String share = "https://pan.quark.cn/s/Existing";
        var row = discovery(78L, "QUARK", share + "/?pwd=demo#sub");
        row.setSource("PANSOU");
        when(discoveryService.getById(row.getId())).thenReturn(row);
        when(resourceLinkService.count(any())).thenAnswer(call -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> filter = call.getArgument(0);
            String sql = filter.getSqlSegment();
            assertTrue(sql.contains("deleted_at IS NULL"));
            assertFalse(sql.contains("last_check_error"));
            assertTrue(filter.getParamNameValuePairs().values().containsAll(
                    List.of(movie.getId(), "ADMIN_MANUAL", "ACTIVE", "DISK", share)));
            return 1L;
        });

        assertFalse(service.ensureTransferTask(row.getId()));
        verify(resourceLinkService).count(any());
        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void aManualSearchWithoutMatchingResourcesCannotChangeFilmAvailability() {
        movie.setResourceStatus("AVAILABLE");
        task.setSource("GYING");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"GYING","keyword":"另一部电影","deferTransfer":true}
                """);
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(resource(
                "另一部电影 4K", "https://pan.quark.cn/s/unrelated", "GYING")));

        var result = service.runTask(1L);

        assertEquals(0, result.getDiscovered());
        assertEquals(1, result.getRejected());
        assertEquals("AVAILABLE", movie.getResourceStatus());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
        verifyNoInteractions(discoveryService, resourceLinkService, quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void manualSearchCanRediscoverAnUnsavedVersionButSkipsAVerifiedShareOfThatSource() {
        task.setSource("GYING");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"GYING","deferTransfer":true}
                """);
        String source = "https://pan.quark.cn/s/candidate";
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(resource("肖申克的救赎", source, "GYING")));
        when(resourceLinkService.count(any())).thenReturn(0L, 0L, 1L);

        assertEquals(1, service.runTask(1L).getDiscovered());
        assertEquals(1, service.runTask(1L).getDiscovered());
        assertEquals(1, service.runTask(1L).getDuplicate());
        var filter = ResourceDiscoveryServiceImpl.savedSelection(movie.getId(), "hash", source + "?pwd=demo#/folder");
        String sql = filter.getSqlSegment();
        assertTrue(sql.contains("source_url =") && sql.contains("rl.id = resource_link.id"));
        assertTrue(sql.contains(SocialPublishingService.SELECTABLE_LINK));
        assertTrue(filter.getParamNameValuePairs().containsValue("ADMIN_MANUAL"));
        assertTrue(filter.getParamNameValuePairs().containsValue(source));
        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void deferredCandidatesStayOutOfReconciliationButCanBeProcessedIndividually() {
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"AUTO","deferTransfer":true}
                """);
        var row = discovery(202L, "XUNLEI", "https://pan.xunlei.com/s/candidate");
        row.setTaskId(1L);
        row.setSource("PANSOU");
        row.setStatus("DISCOVERED");
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(row));
        when(discoveryService.getById(row.getId())).thenReturn(row);
        when(xunleiTransferTaskService.save(any(XunleiTransferTask.class))).thenReturn(true);

        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));
        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
        assertTrue(service.ensureTransferTask(row.getId()));
        verify(xunleiTransferTaskService).save(any(XunleiTransferTask.class));
    }

    @Test
    void ensureTransferTaskCreatesOnlySelectedQuarkTask() {
        ResourceDiscoveryResult discovery = discovery(
                101L,
                "QUARK",
                "https://pan.quark.cn/s/selected");
        when(discoveryService.getById(discovery.getId())).thenReturn(discovery);
        when(quarkTransferTaskService.save(any(QuarkTransferTask.class))).thenReturn(true);

        assertTrue(service.ensureTransferTask(discovery.getId()));

        ArgumentCaptor<QuarkTransferTask> saved = ArgumentCaptor.forClass(QuarkTransferTask.class);
        verify(quarkTransferTaskService).save(saved.capture());
        assertEquals(discovery.getId(), saved.getValue().getDiscoveryResultId());
        assertEquals(discovery.getOriginalUrl(), saved.getValue().getOriginalUrl());
        assertEquals("PENDING", saved.getValue().getStatus());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @Test
    void ensureTransferTaskCreatesOnlySelectedXunleiTask() {
        ResourceDiscoveryResult discovery = discovery(
                102L,
                "XUNLEI",
                "https://pan.xunlei.com/s/selected");
        when(discoveryService.getById(discovery.getId())).thenReturn(discovery);
        when(xunleiTransferTaskService.save(any(XunleiTransferTask.class))).thenReturn(true);

        assertTrue(service.ensureTransferTask(discovery.getId()));

        ArgumentCaptor<XunleiTransferTask> saved = ArgumentCaptor.forClass(XunleiTransferTask.class);
        verify(xunleiTransferTaskService).save(saved.capture());
        assertEquals(discovery.getId(), saved.getValue().getDiscoveryResultId());
        assertEquals(discovery.getOriginalUrl(), saved.getValue().getOriginalUrl());
        assertEquals("PENDING", saved.getValue().getStatus());
        verify(quarkTransferTaskService, never()).save(any());
    }

    @Test
    void ensureTransferTaskReusesExistingTaskWithoutSavingDuplicate() {
        ResourceDiscoveryResult discovery = discovery(
                103L,
                "QUARK",
                "https://pan.quark.cn/s/existing");
        QuarkTransferTask existing = new QuarkTransferTask();
        existing.setId(900L);
        when(discoveryService.getById(discovery.getId())).thenReturn(discovery);
        when(quarkTransferTaskService.getOne(any(), org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(existing);

        assertTrue(service.ensureTransferTask(discovery.getId()));

        verify(quarkTransferTaskService, never()).save(any());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @Test
    void reconcilesDeferredDiscoveredCandidateWithoutCreatingProviderDuplicates() {
        ResourceDiscoveryResult first = discovery(201L, "XUNLEI", "https://pan.xunlei.com/s/first");
        ResourceDiscoveryResult second = discovery(202L, "XUNLEI", "https://pan.xunlei.com/s/second");
        when(discoveryService.list(isA(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenReturn(List.of(first, second));
        when(discoveryService.getById(201L)).thenReturn(first);
        when(xunleiTransferTaskService.save(any(XunleiTransferTask.class))).thenReturn(true);

        assertEquals(1, service.reconcileDiscoveredTransferTasks(10));
        verify(xunleiTransferTaskService).save(any(XunleiTransferTask.class));
    }

    @Test
    void reconciliationSkipsCandidateWhenMovieProviderAlreadyHasActiveTask() {
        ResourceDiscoveryResult candidate = discovery(203L, "QUARK", "https://pan.quark.cn/s/existing-task");
        when(discoveryService.list(isA(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenReturn(List.of(candidate));
        when(quarkTransferTaskService.count(any())).thenReturn(1L);

        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));
        verify(quarkTransferTaskService, never()).save(any(QuarkTransferTask.class));
    }

    @Test
    void keepsGyingResultsWhenPanSouSupplementFails() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(resource(
                "肖申克的救赎 1994 4K", "https://pan.quark.cn/s/gying", "GYING")));
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenThrow(new IllegalStateException("unavailable"));
        assertEquals(1, service.runTask(1L).getDiscovered());
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
    }

    @Test
    void gyingAndOneProviderFailureStillReturnsOtherProvider() {
        when(gyingWorkflow.discoverResources(movie, 10)).thenThrow(new IllegalStateException("unavailable"));
        when(panSouClient.searchQuark(anyString(), anyInt())).thenThrow(new IllegalStateException("unavailable"));
        DiscoveredResource xunlei = resource("肖申克的救赎 1994", "https://pan.xunlei.com/s/fixture", "PANSOU");
        xunlei.setProvider("XUNLEI");
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(xunlei));
        assertEquals(1, service.runTask(1L).getDiscovered());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QUARK", "XUNLEI"})
    void disabledProviderDiscoveryNeverSearchesChecksOrPersistsThatProvider(String provider) {
        if ("QUARK".equals(provider)) properties.getQuark().setDiscoveryEnabled(false);
        else properties.getXunlei().setDiscoveryEnabled(false);
        var disabled = resource("肖申克的救赎 1994", "https://example.invalid/disabled", "GYING");
        disabled.setProvider(provider);
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(disabled));
        var result = service.runTask(1L);
        assertEquals(0, result.getDiscovered());
        if ("QUARK".equals(provider)) verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        else verify(panSouClient, never()).searchClouds(anyString(), any(), anyInt());
        verify(panSouClient, never()).checkLink(disabled);
        verify(discoveryService, never()).save(any());
        verify(quarkTransferTaskService, never()).save(any());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QUARK", "XUNLEI"})
    void disabledTransfersRetainDiscoveryButNeverCreateEvenAnExplicitTask(String provider) {
        if ("QUARK".equals(provider)) properties.getQuark().setTransferEnabled(false);
        else properties.getXunlei().setEnabled(false);
        var candidate = resource("肖申克的救赎 1994", "https://example.invalid/candidate", "GYING");
        candidate.setProvider(provider);
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(candidate));
        var result = service.runTask(1L);
        assertEquals(1, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        verify(discoveryService).save(any(ResourceDiscoveryResult.class));
        var discovered = discovery(999L, provider, candidate.getUrl());
        when(discoveryService.getById(999L)).thenReturn(discovered);
        org.junit.jupiter.api.Assertions.assertFalse(service.ensureTransferTask(999L));
        verify(quarkTransferTaskService, never()).save(any());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @Test void plannedBaiduCandidateCannotCreateDiscoveryOrFallThroughToQuarkTransfer() {
        var baidu = resource("肖申克的救赎 1994", "https://pan.baidu.com/s/candidate", "GYING");
        baidu.setProvider("BAIDU");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(baidu));
        assertEquals(0, service.runTask(1L).getDiscovered());
        when(discoveryService.getById(999L)).thenReturn(discovery(999L, "BAIDU", baidu.getUrl()));
        org.junit.jupiter.api.Assertions.assertFalse(service.ensureTransferTask(999L));
        verify(discoveryService, never()).save(any());
        verify(quarkTransferTaskService, never()).save(any());
        verify(xunleiTransferTaskService, never()).save(any());
    }

    @Test void enabledBaiduCreatesOnlyDedicatedTaskAndValidatesItsSourceHost() {
        properties.getBaidu().setDiscoveryEnabled(true); properties.getBaidu().setEnabled(true);
        properties.getBaidu().setVideoEnabled(true);
        var tasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", tasks);
        var row = discovery(999L, "BAIDU", "https://pan.baidu.com/s/1fixture");
        row.setCode("abcd"); when(discoveryService.getById(999L)).thenReturn(row);
        when(tasks.save(any())).thenReturn(true);
        assertTrue(service.ensureTransferTask(999L));
        var captured = ArgumentCaptor.forClass(com.gying.movie.entity.BaiduTransferTask.class);
        verify(tasks).save(captured.capture());
        assertEquals("NEW", captured.getValue().getPhase()); assertEquals("PENDING", captured.getValue().getStatus());
        assertEquals(movie.getId(), captured.getValue().getMovieId());
        verify(quarkTransferTaskService, never()).save(any()); verify(xunleiTransferTaskService, never()).save(any());
        row.setOriginalUrl("https://example.invalid/s/1fixture");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> service.ensureTransferTask(999L));
        verify(tasks, org.mockito.Mockito.times(1)).save(any());
    }

    @Test void noVideoResultsWithVideoTypesDisabledDoesNotDowngradeAnAvailableMovie() {
        properties.getQuark().setVideoEnabled(false); properties.getXunlei().setVideoEnabled(false);
        properties.getQuark().setTorrentEnabled(true); properties.getXunlei().setTorrentEnabled(true);
        movie.setResourceStatus("AVAILABLE");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        assertEquals("SUCCEEDED", service.runTask(1L).getStatus());
        assertEquals("AVAILABLE", movie.getResourceStatus());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        verify(panSouClient, never()).searchClouds(anyString(), any(), anyInt());
    }

    @Test void disablingAllDiscoveryPreservesExistingMovieResourceStatus() {
        properties.getQuark().setDiscoveryEnabled(false); properties.getXunlei().setDiscoveryEnabled(false);
        movie.setResourceStatus("AVAILABLE");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        var result = service.runTask(1L);
        assertEquals("SUCCEEDED", result.getStatus()); assertEquals(0, result.getDiscovered());
        assertEquals("AVAILABLE", movie.getResourceStatus());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        verify(panSouClient, never()).searchClouds(anyString(), any(), anyInt());
    }

    @Test void baiduQueryFailureDoesNotTurnEmptyLegacyResultsIntoTrailer() {
        properties.getBaidu().setDiscoveryEnabled(true); properties.getBaidu().setVideoEnabled(true);
        movie.setResourceStatus("AVAILABLE");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of());
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of());
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenAnswer(call -> {
            if (((java.util.Set<?>) call.getArgument(1)).contains("BAIDU")) throw new IllegalStateException("Fixture source unavailable");
            return List.of();
        });
        var result = service.runTask(1L);
        assertEquals("SUCCEEDED", result.getStatus()); assertEquals("AVAILABLE", movie.getResourceStatus());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    private ResourceDiscoveryResult discovery(long id, String provider, String url) {
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(id);
        discovery.setMovieId(movie.getId());
        discovery.setProvider(provider);
        discovery.setOriginalUrl(url);
        discovery.setOriginalUrlHash("hash-" + id);
        return discovery;
    }

    private DiscoveredResource resource(String title, String url, String source) {
        DiscoveredResource resource = new DiscoveredResource();
        resource.setTitle(title);
        resource.setUrl(url);
        resource.setProvider("QUARK");
        resource.setSource(source);
        return resource;
    }
    @Test void explicitBaiduScopeQueriesAndPersistsOnlyBaiduWithoutCreatingOtherProviderTasks() {
        properties.getBaidu().setEnabled(true); properties.getBaidu().setDiscoveryEnabled(true); properties.getBaidu().setTorrentEnabled(true);
        task.setSource("PANSOU");
        task.setPayload("{\"movieId\":\"" + movie.getId() + "\",\"source\":\"PANSOU\",\"providers\":[\"BAIDU\"],\"deferTransfer\":true}");
        DiscoveredResource baidu = resource("肖申克的救赎 4K", "https://pan.baidu.com/s/1fixture", "PANSOU"); baidu.setProvider("BAIDU");
        DiscoveredResource quark = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/fixture", "PANSOU");
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(baidu, quark));
        ResourceDiscoveryRunResult result = service.runTask(1L);
        assertEquals(1, result.getDiscovered());
        verify(panSouClient).searchClouds(anyString(), org.mockito.ArgumentMatchers.eq(java.util.Set.of("BAIDU")), anyInt());
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService, gyingWorkflow);
        ArgumentCaptor<ResourceDiscoveryResult> saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture()); assertEquals("BAIDU", saved.getValue().getProvider());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }
    @Test void emptyOrUnknownExplicitProviderScopeIsRejectedBeforeEnqueue() {
        var request = new com.gying.movie.dto.ResourceDiscoveryRequest(); request.setMovieId(movie.getId()); request.setProviders(List.of());
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.enqueue(request));
        request.setProviders(List.of("UNKNOWN"));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.enqueue(request));
        org.mockito.Mockito.verifyNoInteractions(taskService);
    }


    @Test void selectedTemporaryCloneCannotCreateOrReuseAPermanentTask() {
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        var clone = discovery(990L, "BAIDU", "https://pan.baidu.com/s/1fixture");
        clone.setSource("QQ_BOT"); clone.setSourceRef("BAIDU_TEMP:" + TEMP_SCOPE);
        when(discoveryService.getById(990L)).thenReturn(clone);
        assertFalse(service.ensureTransferTask(990L));
        org.mockito.Mockito.verifyNoInteractions(baiduTasks);
        assertEquals("BAIDU_TEMP:" + TEMP_SCOPE, clone.getSourceRef());
    }

    @Test void reconciliationSkipsScopedClonesAndCreatesASeparatePermanentBaiduTask() {
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        var clone = discovery(990L, "BAIDU", "https://pan.baidu.com/s/1fixture");
        clone.setSourceRef("BAIDU_TEMP:" + TEMP_SCOPE);
        var permanent = discovery(991L, "BAIDU", clone.getOriginalUrl());
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenAnswer(call -> { permanentDiscoveryQuery(call.getArgument(0)); return List.of(clone, permanent); });
        when(discoveryService.getById(991L)).thenReturn(permanent);
        when(baiduTasks.count(any())).thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return 0L; });
        when(baiduTasks.getOne(any(), org.mockito.ArgumentMatchers.eq(false)))
                .thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return null; });
        when(baiduTasks.save(any())).thenReturn(true);
        assertEquals(1, service.reconcileDiscoveredTransferTasks(1));
        var saved = ArgumentCaptor.forClass(com.gying.movie.entity.BaiduTransferTask.class);
        verify(baiduTasks).save(saved.capture());
        assertEquals("PERMANENT", saved.getValue().getScopeKey());
        assertEquals(991L, saved.getValue().getDiscoveryResultId());
        verify(discoveryService, never()).getById(990L);
    }

    @Test void permanentInsertRaceOnlyChecksThePermanentScope() {
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        var row = discovery(991L, "BAIDU", "https://pan.baidu.com/s/1fixture");
        when(discoveryService.getById(991L)).thenReturn(row);
        when(baiduTasks.getOne(any(), org.mockito.ArgumentMatchers.eq(false)))
                .thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return null; });
        when(baiduTasks.save(any())).thenThrow(new org.springframework.dao.DuplicateKeyException("fixture race"));
        when(baiduTasks.count(any())).thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return 1L; });
        assertTrue(service.ensureTransferTask(991L));
        var saved = ArgumentCaptor.forClass(com.gying.movie.entity.BaiduTransferTask.class);
        verify(baiduTasks).save(saved.capture()); assertEquals("PERMANENT", saved.getValue().getScopeKey());
    }

    @Test void temporaryLinksCannotBlockPermanentDiscoveryAsDuplicates() {
        when(resourceLinkService.count(any())).thenAnswer(call -> { permanentResourceQuery(call.getArgument(0)); return 0L; });
        Boolean duplicate = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "isDuplicate", movie.getId(), "fixture-hash", "https://pan.baidu.com/s/1fixture");
        assertFalse(duplicate);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"中国大陆", "香港", "台湾", "UNKNOWN"})
    void restrictedRegionNeverSearchesChecksPersistsOrQueuesQuarkButCanUseXunlei(String region) {
        movie.setRegions("UNKNOWN".equals(region) ? List.of() : List.of(region));
        movie.setResourceStatus("AVAILABLE");
        var quark = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/restricted", "GYING");
        var xunlei = resource("肖申克的救赎 1080P", "https://pan.xunlei.com/s/allowed", "GYING");
        xunlei.setProvider("XUNLEI");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(quark, xunlei));

        var result = service.runTask(1L);

        assertEquals(1, result.getDiscovered()); assertEquals(1, result.getTransferTasksCreated());
        verify(panSouClient, never()).searchQuark(anyString(), anyInt());
        verify(panSouClient, never()).checkLink(quark);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService);
        var saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture()); assertEquals("XUNLEI", saved.getValue().getProvider());
        verify(xunleiTransferTaskService).save(any(XunleiTransferTask.class));
        assertEquals("AVAILABLE", movie.getResourceStatus());
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    @Test void domesticDiscoveryDoesNotEnableAlternativesOrDowngradeMovieWhenTheyAreClosed() {
        movie.setRegions(List.of("中国大陆")); movie.setResourceStatus("AVAILABLE");
        properties.getXunlei().setEnabled(false); properties.getXunlei().setDiscoveryEnabled(false);
        properties.getBaidu().setEnabled(false); properties.getBaidu().setDiscoveryEnabled(false);

        assertEquals(0, service.runTask(1L).getDiscovered());

        assertEquals("AVAILABLE", movie.getResourceStatus());
        assertFalse(properties.getBaidu().isEnabled()); assertFalse(properties.getXunlei().isEnabled());
        org.mockito.Mockito.verifyNoInteractions(panSouClient, quarkTransferTaskService, xunleiTransferTaskService);
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    @Test void domesticExplicitSelectionCannotReuseAnExistingQuarkTask() {
        movie.setRegions(List.of("CN"));
        var row = discovery(700L, "QUARK", "https://pan.quark.cn/s/old");
        when(discoveryService.getById(700L)).thenReturn(row);

        assertFalse(service.ensureTransferTask(700L));

        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test void domesticReconciliationDoesNotResetOrQueueHistoricalQuarkDiscovery() {
        movie.setRegions(List.of("中国大陆", "美国"));
        var row = discovery(701L, "QUARK", "https://pan.quark.cn/s/old");
        row.setStatus("DISCOVERED"); row.setFailureReason("old failure");
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(row));

        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));

        assertEquals("DISCOVERED", row.getStatus()); assertEquals("old failure", row.getFailureReason());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
        verify(discoveryService, never()).updateById(any());
    }

    @Test void originalLinkDiscoveryReturnsDomesticQuarkWithoutAnyTransferOrOwnedShareChecks() {
        movie.setRegions(List.of("中国大陆")); movie.setResourceStatus("AVAILABLE");
        properties.getQuark().setVideoEnabled(false); properties.getQuark().setTransferEnabled(false);
        task.setSource(ResourceDiscoveryServiceImpl.ORIGINAL_LINK_SOURCE);
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"QQ_BOT_ORIGINAL_LINK","deferTransfer":false}
                """);
        var candidate = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/original", "GYING");
        candidate.setSourceRef("SRC1");
        when(gyingWorkflow.discoverOriginalResources(movie, 10)).thenReturn(List.of(candidate));

        var result = service.runTask(1L);

        assertEquals(1, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        var saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture());
        assertEquals("QQ_BOT_ORIGINAL_LINK", saved.getValue().getSource());
        assertEquals("ORIGINAL:GYING:SRC1", saved.getValue().getSourceRef());
        assertEquals(candidate.getUrl(), saved.getValue().getOriginalUrl());
        assertEquals("DISCOVERED", saved.getValue().getStatus());
        verify(gyingWorkflow, never()).discoverResources(any(), anyInt());
        verify(panSouClient, never()).checkLink(any(com.gying.movie.dto.DiscoveredResource.class));
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, xunleiTransferTaskService);
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    @Test void originalLinkPayloadForcesDeferTransferEvenIfCallerAsksForAutomaticTransfer() throws Exception {
        var request = new com.gying.movie.dto.ResourceDiscoveryRequest(); request.setMovieId(movie.getId());
        request.setSource("QQ_BOT_ORIGINAL_LINK"); request.setDeferTransfer(false);
        when(taskService.enqueue(any())).thenAnswer(call -> call.getArgument(0));

        var queued = service.enqueue(request);

        assertTrue(new ObjectMapper().readTree(queued.getPayload()).get("deferTransfer").asBoolean());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test void originalLinkTaskWithoutPayloadStillSearchesButCannotTransferOrChangeMovieStatus() {
        movie.setResourceStatus("AVAILABLE");
        task.setSource("QQ_BOT_ORIGINAL_LINK");
        var candidate = resource("肖申克的救赎 1080P", "https://pan.quark.cn/s/pansou", "PANSOU");
        when(panSouClient.searchQuark(anyString(), anyInt())).thenReturn(List.of(candidate));

        var result = service.runTask(1L);

        assertEquals(1, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, xunleiTransferTaskService);
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QUARK", "XUNLEI", "BAIDU"})
    void originalLinkMarkerAndOriginCannotCreateOrReuseAnyProviderTransfer(String provider) {
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        var marker = discovery(702L, provider, "https://example.invalid/original"); marker.setSource("QQ_BOT_ORIGINAL_LINK");
        when(discoveryService.getById(702L)).thenReturn(marker);
        assertFalse(service.ensureTransferTask(702L));
        marker.setSource("GYING"); marker.setTaskId(1L); task.setSource("QQ_BOT_ORIGINAL_LINK");
        assertFalse(service.ensureTransferTask(702L));
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(marker));
        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));
        org.mockito.Mockito.verifyNoInteractions(baiduTasks, quarkTransferTaskService, xunleiTransferTaskService);
        verify(discoveryService, never()).updateById(any());
    }

    @Test void originalLinkDiscoveryKeepsGyingAheadOfFallbackBeforeResultLimit() {
        task.setSource("QQ_BOT_ORIGINAL_LINK");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"QQ_BOT_ORIGINAL_LINK","maxResults":2}
                """);
        var first = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/gying1", "GYING");
        var second = resource("肖申克的救赎 1080P", "https://pan.quark.cn/s/gying2", "GYING");
        var fallback = resource("肖申克的救赎 4K", "https://pan.xunlei.com/s/fallback", "PANSOU");
        fallback.setProvider("XUNLEI");
        when(gyingWorkflow.discoverOriginalResources(movie, 2)).thenReturn(List.of(first, second));
        when(panSouClient.searchClouds(anyString(), any(), anyInt())).thenReturn(List.of(fallback));

        assertEquals(2, service.runTask(1L).getDiscovered());

        var saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService, org.mockito.Mockito.times(2)).save(saved.capture());
        assertEquals(List.of(first.getUrl(), fallback.getUrl()), saved.getAllValues().stream().map(ResourceDiscoveryResult::getOriginalUrl).toList());
        assertTrue(saved.getAllValues().get(0).getSourceRef().startsWith("ORIGINAL:GYING:"));
        assertTrue(saved.getAllValues().get(1).getSourceRef().startsWith("ORIGINAL:PANSOU:"));
    }
    @Test
    void qqTaskKeepsAllSameProviderGyingLinksAndBackupWithoutPreflightOrAutomaticTransfer() {
        movie.setRegions(List.of("中国大陆"));
        task.setSource("QQ_BOT");
        task.setPayload("""
                {"movieId":"tmdb_movie_278","source":"AUTO","maxResults":300,"deferTransfer":false}
                """);
        var gying = new java.util.ArrayList<DiscoveredResource>();
        for (int n = 1; n <= 65; n++) {
            var candidate = resource("肖申克的救赎 4K 版本" + n, "https://pan.quark.cn/s/qq-source-" + n, "GYING");
            candidate.setSourceRef("QQSRC" + n); gying.add(candidate);
        }
        var backup = resource("肖申克的救赎 1080P 备用", "https://pan.quark.cn/s/qq-backup", "PANSOU");
        when(gyingWorkflow.discoverOriginalResources(movie, 300)).thenReturn(gying);
        when(panSouClient.searchQuark(anyString(), org.mockito.ArgumentMatchers.eq(300))).thenReturn(List.of(backup));

        var result = service.runTask(1L);

        assertEquals("QQ_BOT", result.getSource());
        assertEquals(66, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        var saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService, org.mockito.Mockito.times(66)).save(saved.capture());
        assertEquals(gying.stream().map(DiscoveredResource::getUrl).toList(),
                saved.getAllValues().subList(0, 65).stream().map(ResourceDiscoveryResult::getOriginalUrl).toList());
        assertEquals(backup.getUrl(), saved.getAllValues().get(65).getOriginalUrl());
        assertTrue(saved.getAllValues().stream().allMatch(row -> movie.getId().equals(row.getMovieId()) && "DISCOVERED".equals(row.getStatus())));
        assertTrue(saved.getAllValues().subList(0, 65).stream().allMatch(row -> "GYING".equals(row.getSource())));
        verify(gyingWorkflow, never()).discoverResources(any(), anyInt());
        verify(panSouClient, never()).checkLink(any(DiscoveredResource.class));
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void aLegacyQqTaskWithoutPayloadStillDefersTransferAndUsesInteractiveSources() {
        task.setSource("QQ_BOT"); task.setPayload(null);
        var candidate = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/qq-legacy", "GYING");
        when(gyingWorkflow.discoverOriginalResources(movie, 10)).thenReturn(List.of(candidate));

        var result = service.runTask(1L);

        assertEquals(1, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        verify(gyingWorkflow).discoverOriginalResources(movie, 10);
        verify(gyingWorkflow, never()).discoverResources(any(), anyInt());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService, resourceLinkService);
    }

    @Test
    void qqEnqueueAndPayloadRereadKeepThreeHundredAndForceDeferWhileBackendStillClampsToFifty() throws Exception {
        when(taskService.enqueue(any())).thenAnswer(call -> call.getArgument(0));
        var request = new com.gying.movie.dto.ResourceDiscoveryRequest(); request.setMovieId(movie.getId());
        request.setSource("QQ_BOT"); request.setMaxResults(300); request.setDeferTransfer(false);
        var queued = service.enqueue(request);
        var qqPayload = new ObjectMapper().readTree(queued.getPayload());
        assertEquals(300, qqPayload.path("maxResults").asInt()); assertTrue(qqPayload.path("deferTransfer").asBoolean());
        queued.setId(1L); when(taskService.getById(1L)).thenReturn(queued);
        service.runTask(1L);
        verify(gyingWorkflow).discoverOriginalResources(movie, 300);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);

        request.setSource("AUTO");
        var backend = service.enqueue(request);
        var backendPayload = new ObjectMapper().readTree(backend.getPayload());
        assertEquals(50, backendPayload.path("maxResults").asInt());
        assertFalse(backendPayload.path("deferTransfer").asBoolean());
    }

    @Test
    void interactiveQqDiscoveriesCannotBeReconciledIntoPermanentTransfers() {
        task.setSource("QQ_BOT");
        var row = discovery(703L, "QUARK", "https://pan.quark.cn/s/qq-only");
        row.setTaskId(1L); row.setSource("GYING"); row.setStatus("DISCOVERED");
        when(discoveryService.getById(row.getId())).thenReturn(row);
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(row));
        assertFalse(service.ensureTransferTask(row.getId()));
        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
        verify(discoveryService, never()).updateById(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QQ_BOT", "QQ_BOT_ORIGINAL_LINK"})
    void scopedQqGuangyaDiscoveryPersistsOnlyOriginalSourceWithoutOwnedShareWork(String source) throws Exception {
        var guangya = new com.gying.movie.config.GuangyaProperties();
        guangya.setEnabled(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "guangyaSettings", guangya);
        movie.setRegions(List.of("中国大陆"));
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        when(taskService.enqueue(any())).thenAnswer(call -> call.getArgument(0));
        ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId()); request.setKeyword("肖申克的救赎 1994");
        request.setSource(source); request.setProviders(List.of("guangya"));
        request.setMaxResults(300); request.setDeferTransfer(false);
        var queued = service.enqueue(request);
        var payload = new ObjectMapper().readTree(queued.getPayload());
        assertEquals(1, payload.path("providers").size());
        assertEquals("GUANGYA", payload.path("providers").get(0).asText());
        assertTrue(payload.path("deferTransfer").asBoolean());
        queued.setId(1L); when(taskService.getById(1L)).thenReturn(queued);
        var candidate = resource("肖申克的救赎 4K",
                "https://www.guangyapan.com/s/qq-public-source?code=AB12", "PANSOU");
        candidate.setProvider("GUANGYA"); candidate.setCode("AB12"); candidate.setSourceRef("raw-guangya-ref");
        var malformed = resource("肖申克的救赎 4K",
                "https://www.guangyapan.com.evil.test/s/invalid-source", "PANSOU");
        malformed.setProvider("GUANGYA");
        var otherProvider = resource("肖申克的救赎 4K", "https://pan.quark.cn/s/outside-scope", "PANSOU");
        when(panSouClient.searchClouds(eq(request.getKeyword()), eq(Set.of("GUANGYA")), eq(300)))
                .thenReturn(List.of(candidate, malformed, otherProvider));

        var result = service.runTask(queued.getId());

        assertEquals(source, result.getSource()); assertEquals("SUCCEEDED", result.getStatus());
        assertEquals(1, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        assertEquals(0, result.getFailed());
        var saved = ArgumentCaptor.forClass(ResourceDiscoveryResult.class);
        verify(discoveryService).save(saved.capture());
        ResourceDiscoveryResult row = saved.getValue();
        assertEquals(movie.getId(), row.getMovieId()); assertEquals(queued.getId(), row.getTaskId());
        assertEquals("GUANGYA", row.getProvider()); assertEquals("DISCOVERED", row.getStatus());
        assertEquals(candidate.getUrl(), row.getOriginalUrl()); assertEquals("AB12", row.getCode());
        assertEquals("QQ_BOT_ORIGINAL_LINK".equals(source) ? source : "PANSOU", row.getSource());
        assertEquals("QQ_BOT_ORIGINAL_LINK".equals(source)
                ? "ORIGINAL:PANSOU:raw-guangya-ref" : "raw-guangya-ref", row.getSourceRef());
        verify(panSouClient).searchClouds(eq(request.getKeyword()), eq(Set.of("GUANGYA")), eq(300));
        verifyNoMoreInteractions(panSouClient);
        verify(gyingWorkflow).discoverOriginalResources(movie, 300);
        verify(gyingWorkflow, never()).discoverResources(any(), anyInt());
        verifyNoInteractions(resourceLinkService, quarkTransferTaskService, xunleiTransferTaskService, baiduTasks);
        verify(movieService, never()).updateById(any(MovieMetadata.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"AUTO", "PANSOU", "GYING"})
    void ordinaryBackendRejectsExplicitGuangyaScopeBeforeEnqueueOrExternalQuery(String source) {
        ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId()); request.setSource(source); request.setProviders(List.of("GUANGYA"));

        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.enqueue(request));

        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, error.getStatusCode());
        verifyNoInteractions(taskService, panSouClient, gyingWorkflow, discoveryService,
                quarkTransferTaskService, xunleiTransferTaskService, resourceLinkService);
    }

    @Test
    void ordinaryBackendDoesNotQueryOrPersistGuangyaReturnedByGying() {
        movie.setResourceStatus("TRAILER");
        var candidate = resource("肖申克的救赎 4K", "https://www.guangyapan.com/s/backend-source", "GYING");
        candidate.setProvider("GUANGYA");
        when(gyingWorkflow.discoverResources(movie, 10)).thenReturn(List.of(candidate));

        var result = service.runTask(1L);

        assertEquals("AUTO", result.getSource()); assertEquals("SUCCEEDED", result.getStatus());
        assertEquals(0, result.getDiscovered()); assertEquals(0, result.getTransferTasksCreated());
        verify(panSouClient, never()).searchClouds(anyString(),
                org.mockito.ArgumentMatchers.argThat(providers -> providers != null && providers.contains("GUANGYA")), anyInt());
        verify(panSouClient).searchQuark(anyString(), eq(10));
        verify(panSouClient).searchClouds(anyString(), eq(Set.of("XUNLEI")), eq(10));
        verify(panSouClient, never()).checkLink(candidate);
        verify(discoveryService, never()).save(any(ResourceDiscoveryResult.class));
        verify(resourceLinkService, never()).save(any());
        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService);
    }

    @Test
    void guangyaDiscoveryCannotCreateOrReconcilePermanentTransferWithoutQqMarker() {
        var baiduTasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", baiduTasks);
        var row = discovery(801L, "GUANGYA", "https://www.guangyapan.com/s/permanent-source");
        row.setSource("PANSOU"); row.setTaskId(1L); row.setStatus("DISCOVERED");
        when(discoveryService.getById(row.getId())).thenReturn(row);
        when(discoveryService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(row));

        assertFalse(service.ensureTransferTask(row.getId()));
        assertEquals(0, service.reconcileDiscoveredTransferTasks(10));

        verifyNoInteractions(quarkTransferTaskService, xunleiTransferTaskService, baiduTasks);
        verify(discoveryService, never()).updateById(any());
        verifyNoInteractions(resourceLinkService);
    }

    @Test
    void skipGyingSkipsRedundantGyingFetchWhileRunningInteractivePanSouProviders() {
        ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId());
        request.setKeyword("肖申克的救赎");
        request.setSource("QQ_BOT");
        request.setSkipGying(true);
        request.setProviders(List.of("QUARK", "XUNLEI"));
        when(taskService.enqueue(any(ResourceHubTask.class))).thenAnswer(inv -> inv.getArgument(0));
        ResourceHubTask enqueued = service.enqueue(request);
        enqueued.setId(99L);
        when(taskService.getById(99L)).thenReturn(enqueued);
        when(panSouClient.searchQuark("肖申克的救赎", 10)).thenReturn(List.of());
        when(panSouClient.searchClouds("肖申克的救赎", Set.of("XUNLEI"), 10)).thenReturn(List.of());

        var result = service.runTask(99L);

        assertEquals("SUCCEEDED", result.getStatus());
        verify(gyingWorkflow, never()).discoverOriginalResources(any(), anyInt());
        verify(gyingWorkflow, never()).discoverResources(any(), anyInt());
        verify(panSouClient).searchQuark("肖申克的救赎", 10);
        verify(panSouClient).searchClouds("肖申克的救赎", Set.of("XUNLEI"), 10);
    }

}
