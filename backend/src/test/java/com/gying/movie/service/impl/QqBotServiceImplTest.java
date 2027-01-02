package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.NapCatClient;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.client.QqOfficialBotClient;
import com.gying.movie.client.TransferFailureDiagnosisClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.dto.MovieSearchCandidate;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQqBotSearchLogService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.ITmdbMetadataSyncService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

class QqBotServiceImplTest {

    private QqBotProperties qqBotProperties;
    private ResourceHubProperties resourceHubProperties;
    private IMovieMetadataService movieService;
    private IResourceLinkService resourceLinkService;
    private IResourceDiscoveryService resourceDiscoveryService;
    private IResourceDiscoveryResultService discoveryResultService;
    private IQuarkTransferTaskService quarkTransferTaskService;
    private IQuarkTransferRunnerService quarkTransferRunnerService;
    private IQuarkShareService quarkShareService;
    private IXunleiTransferTaskService xunleiTransferTaskService;
    private IXunleiTransferRunnerService xunleiTransferRunnerService;
    private IResourceHubPublishService resourceHubPublishService;
    private ITmdbMetadataSyncService tmdbMetadataSyncService;
    private GyingSourceWorkflowService gyingSourceWorkflowService;
    private PanSouClient panSouClient;
    private IQqBotSearchLogService searchLogs;
    private NapCatClient napCatClient;
    private QqBotServiceImpl service;
    private RedisRateLimiter rateLimiter;
    private java.util.Map<String, MovieMetadata> fixtureMovies;
    private java.util.Map<Long, ResourceDiscoveryResult> fixtureDiscoveries;

    @BeforeEach
    void setUp() {
        qqBotProperties = new QqBotProperties();
        qqBotProperties.setRateLimitPerMinute(1000);
        resourceHubProperties = new ResourceHubProperties();
        movieService = mock(IMovieMetadataService.class);
        fixtureMovies = new java.util.HashMap<>();
        when(movieService.getById(any())).thenAnswer(call -> fixtureMovies.get(String.valueOf((Object) call.getArgument(0))));
        resourceLinkService = mock(IResourceLinkService.class);
        resourceDiscoveryService = mock(IResourceDiscoveryService.class);
        discoveryResultService = mock(IResourceDiscoveryResultService.class);
        fixtureDiscoveries = new java.util.HashMap<>();
        when(discoveryResultService.getById(any())).thenAnswer(call -> fixtureDiscoveries.get((Long) call.getArgument(0)));
        quarkTransferTaskService = mock(IQuarkTransferTaskService.class);
        quarkTransferRunnerService = mock(IQuarkTransferRunnerService.class);
        quarkShareService = mock(IQuarkShareService.class);
        xunleiTransferTaskService = mock(IXunleiTransferTaskService.class);
        xunleiTransferRunnerService = mock(IXunleiTransferRunnerService.class);
        resourceHubPublishService = mock(IResourceHubPublishService.class);
        tmdbMetadataSyncService = mock(ITmdbMetadataSyncService.class);
        gyingSourceWorkflowService = mock(GyingSourceWorkflowService.class);
        panSouClient = mock(PanSouClient.class);
        napCatClient = mock(NapCatClient.class);
        rateLimiter = mock(RedisRateLimiter.class);
        searchLogs = mock(IQqBotSearchLogService.class);
        when(rateLimiter.retryAfterMillis(anyString(), anyString(), anyInt(), any())).thenReturn(0L);
        service = new QqBotServiceImpl(
                qqBotProperties,
                resourceHubProperties,
                napCatClient,
                panSouClient,
                mock(QqOfficialBotClient.class),
                movieService,
                resourceLinkService,
                resourceDiscoveryService,
                discoveryResultService,
                quarkShareService,
                quarkTransferTaskService,
                quarkTransferRunnerService,
                xunleiTransferTaskService,
                xunleiTransferRunnerService,
                resourceHubPublishService,
                tmdbMetadataSyncService,
                searchLogs,
                gyingSourceWorkflowService,
                null,
                rateLimiter);
        enableGuangya(service);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of());
    }

    @Test
    void webSearchUsesLiveSettingsAndIndependentRateBucket() {
        var config=mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("resource.search.rate_limit_per_minute","5")).thenReturn("12","2","0","bad");
        for(int expected:new int[]{12,2,1,5}) {
            assertEquals(true,org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"allowSearch","web:42"));
            verify(rateLimiter).retryAfterMillis(eq("web-search-user"),anyString(),eq(expected),any());
        }
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"allowSearch","qq:42");
        verify(rateLimiter).retryAfterMillis(eq("qq-user"),anyString(),eq(1000),any());
        when(rateLimiter.retryAfterMillis(eq("web-search-user"),anyString(),anyInt(),any())).thenReturn(1000L);
        assertEquals(false,org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"allowSearch","web:42"));
    }

    @Test
    void resolvesCandidateNumberBeforeMinimumKeywordLengthValidation() {
        MovieSearchCandidate first = candidate(1L, "福尔摩斯先生", 2015, 140);
        MovieSearchCandidate second = candidate(2L, "福尔摩斯：基本演绎法", 2012, 130);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("福尔摩斯", 10))
                .thenReturn(List.of(first, second));
        MovieMetadata selectedMovie = movie("tv_2", "福尔摩斯：基本演绎法", 2012);
        when(tmdbMetadataSyncService.syncSelectedCandidate(second))
                .thenReturn(selectedMovie);

        String candidates = service.buildSearchReply("福尔摩斯", "user-1");
        String selected = service.buildSearchReply("2", "user-1");

        assertTrue(candidates.contains("2. 剧集 福尔摩斯：基本演绎法 (2012)"));
        assertTrue(candidates.contains("直接回复序号即可，例如：1"));
        assertEquals("暂无视频资源", selected);
        verify(tmdbMetadataSyncService).syncSelectedCandidate(second);
    }

    @Test
    void showsGyingCandidatesBeforeTransferAndUsesSelectedSourceIdentity() {
        MovieSearchCandidate gyingCandidate = new MovieSearchCandidate(
                null,
                "tv",
                "伦敦生活",
                "Fleabag",
                2016,
                180,
                "GYING",
                "tv",
                "test-mid",
                null);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(gyingSourceWorkflowService.suggestCandidates("伦敦生活", 10))
                .thenReturn(List.of(gyingCandidate));
        MovieMetadata selectedMovie = movie("gying_london_life", "伦敦生活", 2016);
        when(gyingSourceWorkflowService.ensureMovieMetadata("tv", "test-mid"))
                .thenReturn(java.util.Map.of(
                        "status", "METADATA_READY",
                        "localMovieId", selectedMovie.getId()));
        when(movieService.getById(selectedMovie.getId())).thenReturn(selectedMovie);
        ResourceLink published = link(
                "QUARK",
                "伦敦生活 GYING",
                "https://pan.quark.cn/s/gying-london-life");
        published.setSource("GYING_PUBLISHED");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(published));
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), true, true, "ok"));

        String candidates = service.buildSearchReply("伦敦生活", "gying-candidate-user");

        assertTrue(candidates.contains("1. 剧集 伦敦生活 (2016) [GYING]"));
        verify(gyingSourceWorkflowService, never())
                .ensureMovieResource(anyString(), anyString());
        verify(gyingSourceWorkflowService, never())
                .ensureMovieMetadata(anyString(), anyString());

        String selected = service.buildSearchReply("1", "gying-candidate-user");

        assertTrue(selected.contains(published.getName()));
        assertTrue(selected.contains(published.getUrl()));
        verify(gyingSourceWorkflowService).ensureMovieMetadata("tv", "test-mid");
        verify(gyingSourceWorkflowService, never())
                .ensureMovieResource(anyString(), anyString());
        assertTrue(service.buildSearchReply("1", "gying-candidate-user").contains(published.getUrl()));
    }

    @Test
    void showsCandidatesWhenExactLocalTitleHasSameNamedGyingMovie() {
        MovieMetadata localSeries = movie("tv_london-life", "伦敦生活", 2016);
        localSeries.setTmdbType("tv");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(localSeries));
        MovieSearchCandidate gyingMovie = new MovieSearchCandidate(
                null,
                "movie",
                "伦敦生活",
                "National Theatre Live: Fleabag",
                2019,
                220,
                "GYING",
                "mv",
                "739Y",
                null);
        MovieSearchCandidate gyingSeries = new MovieSearchCandidate(
                null,
                "tv",
                "伦敦生活 第一季",
                "Fleabag Season 1",
                2016,
                210,
                "GYING",
                "tv",
                "wxLe",
                null);
        when(gyingSourceWorkflowService.suggestCandidates("伦敦生活", 10))
                .thenReturn(List.of(gyingMovie, gyingSeries));
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("伦敦生活", 10))
                .thenReturn(List.of());

        String reply = service.buildSearchReply("伦敦生活", "ambiguous-london-user");

        assertTrue(reply.contains("请选择要搜索的影片"));
        assertTrue(reply.contains("电影 伦敦生活 (2019) [GYING]"));
        assertTrue(reply.contains("剧集 伦敦生活 第一季 (2016) [GYING]"));
        verify(gyingSourceWorkflowService, org.mockito.Mockito.never())
                .ensureMovieResource(anyString(), anyString());
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void retriesPanSouWithoutYearWhenYearQueryFindsNoQuarkResources(org.springframework.boot.test.system.CapturedOutput output) {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("tv_2", "福尔摩斯：基本演绎法", 2012);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(1L), task(2L));
        when(resourceDiscoveryService.runTask(1L)).thenReturn(emptyDiscovery(1L));
        when(resourceDiscoveryService.runTask(2L)).thenReturn(emptyDiscovery(2L));

        service.buildSearchReply("福尔摩斯：基本演绎法", "user-2");

        String event = output.getOut().lines().filter(line -> line.contains("event=qq_search_completed")).findFirst().orElseThrow();
        assertFalse(event.contains("user-2"));
        assertFalse(event.contains("福尔摩斯"));
        assertTrue(event.contains("stage_calls="));
        String calls = event.substring(event.indexOf("stage_calls="));
        assertTrue(calls.contains("discovery_enqueue=2"));
        assertTrue(calls.contains("discovery_execute=2"));
        assertTrue(calls.contains("discovery_candidate_load=2"));
        assertFalse(calls.contains("discovery_candidate_validation"));

        ArgumentCaptor<ResourceDiscoveryRequest> requests = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService, times(2)).enqueue(requests.capture());
        assertEquals(
                List.of("福尔摩斯：基本演绎法 2012", "福尔摩斯：基本演绎法"),
                requests.getAllValues().stream().map(ResourceDiscoveryRequest::getKeyword).toList());
        assertTrue(requests.getAllValues().stream().allMatch(ResourceDiscoveryRequest::getDeferTransfer));
        assertTrue(requests.getAllValues().stream().allMatch(request -> "AUTO".equals(request.getSource())));
    }

    @Test
    void prefersGyingWorkflowBeforePanSouDiscovery() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("tmdb_movie_1275779", "蜘蛛侠：英雄无归", 2021);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceWorkflowService.ensureLocalMovieResource(movie.getId()))
                .thenReturn(java.util.Map.of("status", "PUBLISHED"));
        ResourceLink published = link(
                "QUARK",
                "蜘蛛侠：英雄无归 GYING",
                "https://pan.quark.cn/s/gying-share");
        published.setSource("GYING_PUBLISHED");
        ResourceLink publishedXunlei = link(
                "XUNLEI",
                "蜘蛛侠：英雄无归 GYING 迅雷",
                "https://pan.xunlei.com/s/gying-share");
        publishedXunlei.setSource("GYING_PUBLISHED");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(published, publishedXunlei));
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), true, true, "ok"));
        when(panSouClient.checkLink(publishedXunlei.getUrl()))
                .thenReturn(new LinkCheckResult(publishedXunlei.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("蜘蛛侠英雄无归", "gying-first-user");

        assertTrue(reply.contains(published.getName()));
        assertTrue(reply.contains("https://pan.quark.cn/s/gying-share"));
        verify(gyingSourceWorkflowService, org.mockito.Mockito.never()).ensureLocalMovieResource(movie.getId());
    }

    @Test
    void fallsBackToPanSouWhenGyingTransferFails() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("tmdb_movie_1275779", "蜘蛛侠：英雄无归", 2021);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceWorkflowService.ensureLocalMovieResource(movie.getId()))
                .thenThrow(new IllegalStateException("GYING transfer failed"));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(101L));
        when(resourceDiscoveryService.runTask(101L)).thenReturn(emptyDiscovery(101L));

        service.buildSearchReply("蜘蛛侠英雄无归", "gying-fallback-user");

        verify(gyingSourceWorkflowService, org.mockito.Mockito.never()).ensureLocalMovieResource(movie.getId());
        verify(resourceDiscoveryService, org.mockito.Mockito.times(3)).enqueue(any());
    }

    @Test
    void compactKeywordOffersIdentityBeforeFetchingOnlyTheSelectedMovie() {
        MovieMetadata movie = movie("tmdb_movie_1275779", "蜘蛛侠：英雄无归", 2021);
        MovieSearchCandidate selected = candidate(1275779L, "蜘蛛侠：英雄无归", 2021, 180);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("蜘蛛侠英雄无归", 10)).thenReturn(List.of(selected));
        when(tmdbMetadataSyncService.syncSelectedCandidate(selected)).thenReturn(movie);
        String reply = service.buildSearchReply("蜘蛛侠英雄无归", "compact-title-user");
        assertTrue(reply.contains("蜘蛛侠：英雄无归"));
        verify(tmdbMetadataSyncService, never()).syncExactByKeyword(anyString());
        verify(tmdbMetadataSyncService, never()).syncSelectedCandidate(any());
        assertEquals("暂无视频资源", service.buildSearchReply("1", "compact-title-user"));
        verify(tmdbMetadataSyncService).syncSelectedCandidate(selected);
    }

    @Test
    void selectedTmdbDetailsFailureReturnsSafeReplyAndPreservesCandidateSelection() {
        resourceHubProperties.setEnabled(true);
        MovieSearchCandidate first = candidate(1L, "福尔摩斯先生", 2015, 140);
        MovieSearchCandidate second = candidate(2L, "福尔摩斯：基本演绎法", 2012, 130);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("福尔摩斯", 10))
                .thenReturn(List.of(first, second));
        when(tmdbMetadataSyncService.syncSelectedCandidate(first))
                .thenThrow(new IllegalStateException("TMDB request failed: https://example.test/?api_key=fixture-key"));
        when(tmdbMetadataSyncService.syncSelectedCandidate(second))
                .thenReturn(movie("tv_2", "福尔摩斯：基本演绎法", 2012));

        service.buildSearchReply("福尔摩斯", "tmdb-failure-user");
        String failedReply = service.buildSearchReply("1", "tmdb-failure-user");

        assertTrue(failedReply.contains("所选候选无法建立可信影片元数据：福尔摩斯先生"));
        assertTrue(failedReply.contains("请重新回复其他候选序号"));
        assertFalse(failedReply.contains("fixture-key"));
        verify(resourceDiscoveryService, never()).enqueue(any());
        assertEquals("暂无视频资源", service.buildSearchReply("2", "tmdb-failure-user"));
        verify(tmdbMetadataSyncService).syncSelectedCandidate(first);
        verify(tmdbMetadataSyncService).syncSelectedCandidate(second);
    }

    @Test
    void baiduProviderWithNoCandidateDoesNotReturnThirdPartyLinks() {
        MovieMetadata movie = movie("tv_112732", "哈哈哈哈哈", 2020);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        ResourceLink ownedQuark = link(
                "QUARK",
                "哈哈哈哈哈 自有分享",
                "https://pan.quark.cn/s/owned-share");
        ownedQuark.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(ownedQuark), List.of(ownedQuark), List.of());
        when(panSouClient.checkLink(ownedQuark.getUrl()))
                .thenReturn(new LinkCheckResult(ownedQuark.getUrl(), true, true, "ok"));
        service.buildSearchReply("哈哈哈哈哈", "user-3");
        String reply = service.buildSearchReply("百度 1", "user-3");

        assertTrue(reply.contains("百度"));
        assertFalse(reply.contains("暂不支持百度网盘服务"));
        assertFalse(reply.contains("https://pan.baidu.com"));
        verify(panSouClient, org.mockito.Mockito.never())
                .searchClouds(anyString(), eq(Set.of("BAIDU")), anyInt());
    }

    @Test
    void returnsGyingPublishedQuarkWithoutUploader() {
        MovieMetadata movie = movie("tmdb_movie_1081003", "超级少女", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink published = link(
                "QUARK",
                "超级少女 2026",
                "https://pan.quark.cn/s/d89781f22043");
        published.setSource("GYING_PUBLISHED");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(published));
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("超级少女", "gying-published-user");

        assertTrue(reply.contains(published.getName()));
        assertTrue(reply.contains(published.getUrl()));
        assertTrue(reply.contains("资源库已有资源（可直接使用）"));
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void returnsTransferredGyingShareAfterLegacySourceOverwrite() {
        MovieMetadata movie = movie("tmdb_tv_67070", "伦敦生活 第一季", 2016);
        movie.setTmdbType("tv");
        movie.setSeason(1);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink published = link(
                "QUARK",
                "伦敦生活 第1季 (2016)",
                "https://pan.quark.cn/s/92d2370ddc08");
        published.setId(1959L);
        published.setSource("GYING");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(published));
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(3599L);
        when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(discovery);
        when(quarkTransferTaskService.count(any(QueryWrapper.class))).thenReturn(1L);
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("伦敦生活 第一季", "legacy-gying-owned-user");

        assertTrue(reply.contains(published.getName()));
        assertTrue(reply.contains(published.getUrl()));
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void keepsKnownNormalQuarkWhenLiveValidationIsUnavailable() {
        MovieMetadata movie = movie("tmdb_movie_1081003", "超级少女", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink published = link(
                "QUARK",
                "超级少女 2026",
                "https://pan.quark.cn/s/d89781f22043");
        published.setSource("GYING_PUBLISHED");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(published));
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), false, false, "service timeout"));

        String reply = service.buildSearchReply("超级少女", "validation-timeout-user");

        assertTrue(reply.contains(published.getName()));
        assertTrue(reply.contains(published.getUrl()));
        assertEquals("NORMAL", published.getLinkStatus());
        assertTrue(published.getLastCheckError().contains("service timeout"));
        verify(resourceLinkService).updateById(published);
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void treatsSeasonQualifiedKeywordAsTheBaseShowAndKeepsSeasonInDiscovery() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("tv_271408", "密室大逃脱", 2019);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(tmdbMetadataSyncService.syncExactByKeyword("密室大逃脱")).thenReturn(movie);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(11L));
        ResourceDiscoveryRunResult discovered = emptyDiscovery(11L);
        discovered.setDiscovered(1);
        when(resourceDiscoveryService.runTask(11L)).thenReturn(discovered);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery(
                11911L, movie.getId(), "QUARK", "密室大逃脱 第7季 1080P", "https://pan.quark.cn/s/season-seven-fixture")));

        String reply = service.buildSearchReply("密室大逃脱第七季", "season-user");

        ArgumentCaptor<ResourceDiscoveryRequest> request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals("密室大逃脱第七季", request.getValue().getKeyword());
        assertTrue(reply.contains("片名：密室大逃脱"));
        verify(tmdbMetadataSyncService).syncExactByKeyword("密室大逃脱");
        verify(tmdbMetadataSyncService, org.mockito.Mockito.never())
                .searchCandidatesByKeyword(anyString(), anyInt());
    }

    @Test
    void returnsRequestedProviderAndCountFromRecentMovieContext() {
        MovieMetadata movie = movie("tv_112732", "哈哈哈哈哈", 2020);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        ResourceLink ownedQuark = link(
                "QUARK",
                "哈哈哈哈哈 自有分享",
                "https://pan.quark.cn/s/context-share");
        ownedQuark.setSource("RESOURCE_HUB");
        ResourceLink ownedXunlei = link(
                "XUNLEI",
                "哈哈哈哈哈 迅雷自有分享",
                "https://pan.xunlei.com/s/context-share");
        ownedXunlei.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(ownedQuark, ownedXunlei), List.of(ownedQuark, ownedXunlei),
                        List.of(ownedQuark, ownedXunlei), List.of(ownedQuark, ownedXunlei),
                        List.of(ownedQuark, ownedXunlei), List.of(ownedQuark, ownedXunlei));
        when(panSouClient.checkLink(ownedQuark.getUrl()))
                .thenReturn(new LinkCheckResult(ownedQuark.getUrl(), true, true, "ok"));
        when(panSouClient.checkLink(ownedXunlei.getUrl()))
                .thenReturn(new LinkCheckResult(ownedXunlei.getUrl(), true, true, "ok"));
        service.buildSearchReply("哈哈哈哈哈", "preference-user");

        String reply = service.buildSearchReply("迅雷 2", "preference-user");

        assertTrue(reply.contains(ownedXunlei.getName()));
        assertTrue(reply.contains("https://pan.xunlei.com/s/context-share"));
        assertFalse(reply.contains("https://pan.baidu.com"));
        assertTrue(service.buildSearchReply("1", "preference-user")
                .contains("https://pan.xunlei.com/s/context-share"));
    }

    @Test
    void ignoresQuarkCountCommandAndWaitsForOneResourceSelection() {
        MovieMetadata movie = movie("movie_batch_guard", "批量保护测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        ResourceLink quark = link(
                "QUARK",
                "批量保护测试 4K HDR",
                "https://pan.quark.cn/s/batch-guard");
        quark.setSource("RESOURCE_HUB");
        ResourceLink xunlei = link(
                "XUNLEI",
                "批量保护测试 1080P",
                "https://pan.xunlei.com/s/batch-guard");
        xunlei.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(quark, xunlei));
        when(panSouClient.checkLink(quark.getUrl()))
                .thenReturn(new LinkCheckResult(quark.getUrl(), true, true, "ok"));
        when(panSouClient.checkLink(xunlei.getUrl()))
                .thenReturn(new LinkCheckResult(xunlei.getUrl(), true, true, "ok"));

        String initial = service.buildSearchReply("批量保护测试", "batch-guard-user");
        String filtered = service.buildSearchReply("夸克10", "batch-guard-user");
        String switched = service.buildSearchReply("迅雷", "batch-guard-user");
        String restored = service.buildSearchReply("资源", "batch-guard-user");

        assertTrue(initial.contains(quark.getName()));
        assertTrue(initial.contains(xunlei.getName()));
        assertNeutral(filtered);
        assertTrue(filtered.contains(quark.getName()));
        assertFalse(filtered.contains(xunlei.getName()));
        assertTrue(filtered.contains(quark.getUrl()));
        assertTrue(switched.contains(xunlei.getName()));
        assertFalse(switched.contains(quark.getName()));
        assertTrue(restored.contains(quark.getName()));
        assertTrue(restored.contains(xunlei.getName()));
        verify(quarkTransferRunnerService, never()).submitOne(any());
        verify(xunleiTransferRunnerService, never()).submitOne(any());

        assertTrue(service.buildSearchReply("1", "batch-guard-user").contains(quark.getUrl()));
        verify(quarkTransferRunnerService, never()).submitOne(any());
        verify(xunleiTransferRunnerService, never()).submitOne(any());
    }

    @Test
    void tellsUserWhenResourceCandidatesHaveExpired() {
        QqBotServiceImpl timedService = spy(service);
        Instant initialTime = Instant.parse("2026-08-20T03:00:00Z");
        doReturn(initialTime).when(timedService).now();
        MovieMetadata movie = movie("movie_expired_choice", "过期候选测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink quark = link(
                "QUARK",
                "过期候选测试 4K",
                "https://pan.quark.cn/s/expired-choice");
        quark.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(quark));
        when(panSouClient.checkLink(quark.getUrl()))
                .thenReturn(new LinkCheckResult(quark.getUrl(), true, true, "ok"));

        assertTrue(timedService.buildSearchReply("过期候选测试", "expired-user")
                .contains(quark.getName()));
        doReturn(initialTime.plusSeconds(301)).when(timedService).now();

        assertTrue(timedService.buildSearchReply("1", "expired-user")
                .contains("资源候选已过期，请重新搜索影片并选择资源"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"qq:stable-numbers", "web:stable-numbers"})
    void selectingMiddleOwnedResourcePreservesRemainingNumbers(String userKey) {
        MovieMetadata local = movie("stable-numbers", "固定序号测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        List<ResourceLink> resources = new java.util.ArrayList<>();
        for (int number = 1; number <= 6; number++) {
            ResourceLink owned = link("QUARK", "固定序号测试 版本" + number,
                    "https://pan.quark.cn/s/stable-" + number);
            owned.setSource("RESOURCE_HUB");
            resources.add(owned);
            when(panSouClient.checkLink(owned.getUrl())).thenReturn(new LinkCheckResult(owned.getUrl(), true, true, "ok"));
        }
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(resources);
        assertTrue(service.buildSearchReply(local.getTitleCn(), userKey).contains("6. 固定序号测试 版本6"));

        String selected = service.buildSearchReply("3", userKey);

        assertTrue(selected.contains(resources.get(2).getUrl()));
        assertTrue(selected.contains("4. 固定序号测试 版本4"));
        assertFalse(selected.contains("3. 固定序号测试 版本4"));
        assertTrue(selected.contains("当前页序号 1、2、4、5、6"));
        assertFalse(selected.contains("当前页序号 1-5"));
        assertTrue(service.buildSearchReply("3", userKey).contains("无效或已选择"));
        String next = service.buildSearchReply("4", userKey);
        assertTrue(next.contains(resources.get(3).getUrl()));
        assertFalse(next.contains(resources.get(4).getUrl()));
        assertTrue(next.contains("当前页序号 1、2、5、6"));
        String refreshed = service.buildSearchReply("资源", userKey);
        assertTrue(refreshed.contains("5. 固定序号测试 版本5"));
        assertFalse(refreshed.contains("3. 固定序号测试 版本3"));
        assertFalse(refreshed.contains("4. 固定序号测试 版本4"));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void selectingBaiduResourceDoesNotShiftPagesOrDuplicateTransfers() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("stable-baidu-pages", "百度分页序号测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(12000L));
        ResourceDiscoveryRunResult found = emptyDiscovery(12000L);
        found.setDiscovered(12);
        when(resourceDiscoveryService.runTask(12000L)).thenReturn(found);
        List<ResourceDiscoveryResult> discoveries = new java.util.ArrayList<>();
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        for (int number = 1; number <= 12; number++) {
            ResourceDiscoveryResult source = discovery(12000L + number, local.getId(), "BAIDU",
                    "百度分页序号测试 版本" + number, "https://pan.baidu.com/s/source-" + number);
            discoveries.add(source);
            ResourceLink owned = link("BAIDU", source.getTitle(), "https://pan.baidu.com/s/own-" + number);
            when(baidu.select(source.getId(), "qq:stable-baidu-pages")).thenReturn(
                    new BaiduTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 13000L + number,
                            java.time.LocalDateTime.of(2026, 12, 2, 13, 0)));
        }
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(discoveries);
        assertTrue(service.buildSearchReply(local.getTitleCn(), "qq:stable-baidu-pages").contains("当前第 1/2 页"));
        assertTrue(service.buildSearchReply("3", "qq:stable-baidu-pages").contains("4. 百度分页序号测试 版本4"));
        assertTrue(service.buildSearchReply("下一页", "qq:stable-baidu-pages").contains("1. 百度分页序号测试 版本11"));
        String pageTwo = service.buildSearchReply("1", "qq:stable-baidu-pages");
        assertTrue(pageTwo.contains("2. 百度分页序号测试 版本12"));
        assertTrue(pageTwo.contains("当前页序号 2；当前第 2/2 页"));
        String pageOne = service.buildSearchReply("上一页", "qq:stable-baidu-pages");
        assertTrue(pageOne.contains("4. 百度分页序号测试 版本4"));
        assertFalse(pageOne.contains("3. 百度分页序号测试 版本4"));
        for (int number : new int[] {1, 2, 4, 5, 6, 7, 8, 9, 10}) {
            service.buildSearchReply(String.valueOf(number), "qq:stable-baidu-pages");
        }
        String finalSelection = service.buildSearchReply("2", "qq:stable-baidu-pages");
        assertTrue(finalSelection.contains("https://pan.baidu.com/s/own-12"));
        assertFalse(finalSelection.contains("请选择资源"));
        for (ResourceDiscoveryResult discovery : discoveries) {
            verify(baidu).select(discovery.getId(), "qq:stable-baidu-pages");
        }
        verify(resourceHubPublishService, never()).publishDiscovery(any());
    }

    @Test
    void createsAndRunsOnlySelectedQuarkTransferTask() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("movie_quark_choice", "夸克候选测试", 2026);
        movie.setGenres(List.of("剧情", "悬疑"));
        movie.setRegions(List.of("美国"));
        movie.setTmdbVoteAverage(new java.math.BigDecimal("8.6"));
        movie.setSummary("这是一段用于验证资源回复包含影片元数据的简介。");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(301L));
        ResourceDiscoveryRunResult run = emptyDiscovery(301L);
        run.setDiscovered(1);
        when(resourceDiscoveryService.runTask(301L)).thenReturn(run);

        ResourceDiscoveryResult discovery = discovery(
                401L,
                movie.getId(),
                "QUARK",
                "夸克候选测试 REMUX",
                "https://pan.quark.cn/s/source-choice");
        discovery.setQuality("4K HDR");
        discovery.setResourceLinkId(601L);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery));
        when(discoveryResultService.getById(discovery.getId())).thenReturn(discovery);

        QuarkTransferTask transfer = new QuarkTransferTask();
        transfer.setId(501L);
        transfer.setDiscoveryResultId(discovery.getId());
        transfer.setMovieId(movie.getId());
        transfer.setStatus("PENDING");
        transfer.setShareUrl("https://pan.quark.cn/s/my-choice");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false)))
                .thenReturn(null, transfer, transfer);
        when(quarkTransferTaskService.getById(transfer.getId())).thenReturn(transfer);
        when(resourceDiscoveryService.ensureTransferTask(discovery.getId())).thenReturn(true);
        when(quarkTransferRunnerService.submitOne(transfer.getId())).thenReturn(successfulTransfer());

        ResourceLink ready = link("QUARK", "夸克候选测试 4K HDR REMUX", transfer.getShareUrl());
        ready.setId(601L);
        ready.setSource("RESOURCE_HUB");
        when(resourceLinkService.getById(ready.getId())).thenReturn(ready);
        when(panSouClient.checkLink(ready.getUrl()))
                .thenReturn(new LinkCheckResult(ready.getUrl(), true, true, "ok"));

        String candidates = service.buildSearchReply("夸克候选测试", "quark-choice-user");
        String selected = service.buildSearchReply("1", "quark-choice-user");

        assertTrue(candidates.contains("夸克候选测试 REMUX · 4K HDR"));
        assertFalse(candidates.contains(discovery.getOriginalUrl()));
        assertTrue(candidates.contains("片名：夸克候选测试 (2026)"));
        assertTrue(candidates.contains("类型：剧情 / 悬疑"));
        assertTrue(candidates.contains("地区：美国"));
        assertTrue(candidates.contains("评分：TMDB 8.6"));
        assertTrue(candidates.contains("简介：这是一段用于验证资源回复包含影片元数据的简介。"));
        assertTrue(selected.contains("片名：夸克候选测试 (2026)"));
        assertTrue(selected.contains("类型：剧情 / 悬疑"));
        assertTrue(selected.contains("地区：美国"));
        assertTrue(selected.contains("评分：TMDB 8.6"));
        assertTrue(selected.contains("简介：这是一段用于验证资源回复包含影片元数据的简介。"));
        assertTrue(selected.contains(ready.getName()));
        assertTrue(selected.contains(ready.getUrl()));
        verify(resourceDiscoveryService).ensureTransferTask(discovery.getId());
        verify(quarkTransferRunnerService).submitOne(transfer.getId());
        verify(xunleiTransferRunnerService, never()).submitOne(any());
        ArgumentCaptor<ResourceDiscoveryRequest> request =
                ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(request.capture());
        assertTrue(request.getValue().getDeferTransfer());
    }

    @Test
    void runsOnlySelectedXunleiTransferTask() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("movie_xunlei_choice", "迅雷候选测试", 2026);
        movie.setRegions(List.of("中国大陆"));
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(302L));
        ResourceDiscoveryRunResult run = emptyDiscovery(302L);
        run.setDiscovered(1);
        when(resourceDiscoveryService.runTask(302L)).thenReturn(run);

        ResourceDiscoveryResult discovery = discovery(
                402L,
                movie.getId(),
                "XUNLEI",
                "迅雷候选测试 WEB-DL 1080P",
                "https://pan.xunlei.com/s/source-choice");
        discovery.setResourceLinkId(602L);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery));
        when(discoveryResultService.getById(discovery.getId())).thenReturn(discovery);

        XunleiTransferTask transfer = new XunleiTransferTask();
        transfer.setId(502L);
        transfer.setDiscoveryResultId(discovery.getId());
        transfer.setMovieId(movie.getId());
        transfer.setStatus("PENDING");
        transfer.setShareUrl("https://pan.xunlei.com/s/my-choice");
        when(xunleiTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(xunleiTransferTaskService.getById(transfer.getId())).thenReturn(transfer);
        when(xunleiTransferRunnerService.submitOne(transfer.getId())).thenReturn(successfulTransfer());

        ResourceLink ready = link("XUNLEI", "迅雷候选测试 WEB-DL 1080P", transfer.getShareUrl());
        ready.setId(602L);
        ready.setSource("RESOURCE_HUB");
        when(resourceLinkService.getById(ready.getId())).thenReturn(ready);
        when(panSouClient.checkLink(ready.getUrl()))
                .thenReturn(new LinkCheckResult(ready.getUrl(), true, true, "ok"));

        String candidates = service.buildSearchReply("迅雷候选测试", "xunlei-choice-user");
        String selected = service.buildSearchReply("1", "xunlei-choice-user");

        assertTrue(candidates.contains(discovery.getTitle()));
        assertFalse(candidates.contains(discovery.getOriginalUrl()));
        assertTrue(selected.contains(ready.getUrl()));
        verify(xunleiTransferRunnerService).submitOne(transfer.getId());
        verify(quarkTransferRunnerService, never()).submitOne(any());
        verify(resourceDiscoveryService, never()).ensureTransferTask(discovery.getId());
    }

    @Test
    void explainsWhenSelectedShareContainsNoVideoFiles() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("movie_no_video", "无视频测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(303L));
        ResourceDiscoveryRunResult run = emptyDiscovery(303L);
        run.setDiscovered(1);
        when(resourceDiscoveryService.runTask(303L)).thenReturn(run);
        ResourceDiscoveryResult discovery = discovery(
                403L,
                movie.getId(),
                "QUARK",
                "无视频测试 4K",
                "https://pan.quark.cn/s/no-video");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery));
        when(discoveryResultService.getById(discovery.getId())).thenReturn(discovery);
        QuarkTransferTask transfer = new QuarkTransferTask();
        transfer.setId(503L);
        transfer.setStatus("PENDING");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(quarkTransferRunnerService.submitOne(transfer.getId()))
                .thenThrow(new IllegalStateException("no transferred media files"));

        service.buildSearchReply("无视频测试", "no-video-user");
        String reply = service.buildSearchReply("1", "no-video-user");
        assertTrue((reply.contains("https://pan.quark.cn/s/") || reply.contains("https://pan.xunlei.com/s/")) || reply.contains("暂未找到可用链接"), reply);
        assertNeutral(reply);
    }

    @Test
    void explainsWhenSelectedShareIsBlockedForPolicyViolation() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("movie_violation", "违规测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(304L));
        ResourceDiscoveryRunResult run = emptyDiscovery(304L);
        run.setDiscovered(1);
        when(resourceDiscoveryService.runTask(304L)).thenReturn(run);
        ResourceDiscoveryResult discovery = discovery(
                404L,
                movie.getId(),
                "XUNLEI",
                "违规测试 1080P",
                "https://pan.xunlei.com/s/violation");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery));
        when(discoveryResultService.getById(discovery.getId())).thenReturn(discovery);
        XunleiTransferTask transfer = new XunleiTransferTask();
        transfer.setId(504L);
        transfer.setStatus("PENDING");
        when(xunleiTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(xunleiTransferRunnerService.submitOne(transfer.getId()))
                .thenThrow(new IllegalStateException("policy violation: forbidden share"));

        service.buildSearchReply("违规测试", "violation-user");
        String reply = service.buildSearchReply("1", "violation-user");
        assertTrue((reply.contains("https://pan.quark.cn/s/") || reply.contains("https://pan.xunlei.com/s/")) || reply.contains("暂未找到可用链接"), reply);
        assertNeutral(reply);
    }

    @Test
    void searchesMissingQuarkAfterInitialLibraryResourceHit() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("tv_1399", "权力的游戏", 2011);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        ResourceLink libraryBaidu = link(
                "BAIDU",
                "权力的游戏 全八季",
                "https://pan.baidu.com/s/library");
        ResourceLink ownedQuark = link(
                "QUARK",
                "权力的游戏 全八季",
                "https://pan.quark.cn/s/owned-share");
        ownedQuark.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(libraryBaidu, ownedQuark), List.of(libraryBaidu, ownedQuark),
                        List.of(libraryBaidu, ownedQuark), List.of(libraryBaidu, ownedQuark),
                        List.of(libraryBaidu, ownedQuark), List.of(libraryBaidu, ownedQuark));
        when(panSouClient.checkLink(ownedQuark.getUrl()))
                .thenReturn(new LinkCheckResult(ownedQuark.getUrl(), true, true, "ok"));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(21L));
        ResourceDiscoveryRunResult discovered = emptyDiscovery(21L);
        discovered.setDiscovered(1);
        when(resourceDiscoveryService.runTask(21L)).thenReturn(discovered);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery(
                11921L, movie.getId(), "QUARK", "权力的游戏 2011 普通资源", "https://pan.quark.cn/s/after-library-fixture")));

        String initialReply = service.buildSearchReply("权力的游戏", "library-user");
        String quarkReply = service.buildSearchReply("夸克 2", "library-user");

        assertTrue(initialReply.contains(ownedQuark.getName()));
        assertTrue(initialReply.contains("https://pan.quark.cn/s/owned-share"));
        assertFalse(initialReply.contains("https://pan.baidu.com/s/library"));
        assertTrue(quarkReply.contains(ownedQuark.getName()));
        assertTrue(quarkReply.contains("https://pan.quark.cn/s/owned-share"));
        ArgumentCaptor<ResourceDiscoveryRequest> request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals("权力的游戏 2011", request.getAllValues().get(0).getKeyword());
    }

    @Test
    void staysSilentForMentionedChatter() throws Exception {
        qqBotProperties.setEnabled(true);
        JsonNode event = new ObjectMapper().readTree("""
                {
                  "post_type": "message",
                  "message_type": "group",
                  "group_id": 123,
                  "user_id": 456,
                  "self_id": 789,
                  "message": [
                    {"type": "at", "data": {"qq": "789"}},
                    {"type": "text", "data": {"text": " 不认识的指令"}}
                  ]
                }
                """);

        assertFalse(service.handleOneBotEvent(event));
        org.mockito.Mockito.verifyNoInteractions(napCatClient, movieService, panSouClient);
    }

    @Test
    void sendsImmediatePleaseWaitMessageForMentionedSearch() throws Exception {
        qqBotProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenThrow(new IllegalStateException("test failure"));
        JsonNode event = new ObjectMapper().readTree("""
                {
                  "post_type": "message",
                  "message_type": "group",
                  "group_id": 123,
                  "user_id": 456,
                  "self_id": 789,
                  "message": [
                    {"type": "at", "data": {"qq": "789"}},
                    {"type": "text", "data": {"text": " 搜索蜘蛛侠英雄无归"}}
                  ]
                }
                """);

        assertTrue(service.handleOneBotEvent(event));
        verify(napCatClient, org.mockito.Mockito.timeout(1000))
                .sendGroupMessage(123L, 456L, "正在搜索资源，请稍后...");
    }

    @Test
    void bareMovieTitleSearchRequiresMention() throws Exception {
        qqBotProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenThrow(new IllegalStateException("test failure"));
        JsonNode mentioned = new ObjectMapper().readTree("""
                {"post_type":"message","message_type":"group","group_id":123,"user_id":456,"self_id":789,
                 "message":[{"type":"at","data":{"qq":"789"}},{"type":"text","data":{"text":" 星际穿越"}}]}
                """);
        JsonNode ordinary = mentioned.deepCopy();
        ((com.fasterxml.jackson.databind.node.ArrayNode) ordinary.path("message")).remove(0);

        assertTrue(service.handleOneBotEvent(mentioned));
        verify(napCatClient, org.mockito.Mockito.timeout(1000))
                .sendGroupMessage(123L, 456L, "正在搜索资源，请稍后...");
        assertFalse(service.handleOneBotEvent(ordinary));
        for (String text : List.of("搜 星际穿越", "找 星际穿越", "考公 行测", "转存资料 abc12345")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) ordinary).put("message", text);
            assertFalse(service.handleOneBotEvent(ordinary));
        }
    }

    @Test
    void ignoresUnknownGroupMessageThatDoesNotMentionBot() throws Exception {
        qqBotProperties.setEnabled(true);
        JsonNode event = new ObjectMapper().readTree("""
                {
                  "post_type": "message",
                  "message_type": "group",
                  "group_id": 123,
                  "user_id": 456,
                  "self_id": 789,
                  "message": "普通聊天"
                }
                """);

        assertFalse(service.handleOneBotEvent(event));
    }

    @Test
    void repliesWithoutCatalogDetailsWhenNoVideoOrSeedShareExists() {
        useTemporaryLibraryService();
        resourceHubProperties.setEnabled(true);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(101L));
        when(resourceDiscoveryService.runTask(101L)).thenReturn(emptyDiscovery(101L));
        MovieMetadata movie = libraryLoki();
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        assertEquals("暂无视频资源", service.buildSearchReply(movie.getTitleCn(), "qq:archives-only"));
        assertEquals("暂无视频资源", service.buildSearchReply("资源", "qq:archives-only"));
        verify(resourceLinkService, never()).count(any(QueryWrapper.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"qq:restaurant", "web:restaurant"})
    void extraWordInLocalTitleRequiresConfirmationBeforeReturningResources(String userKey) {
        useTemporaryLibraryService();
        var film = movie("restaurant", "欢迎来龙餐馆", 2026);
        film.setCategory("mv");
        film.setRegions(List.of("中国大陆"));
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(
                movie("neighbor", "欢迎来到我的世界", 2015), film));
        ResourceLink stored = link("XUNLEI", film.getTitleCn(), "https://example.invalid/restaurant");
        stored.setId(5701L);
        stored.setMovieId(film.getId());
        stored.setSource("USER");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(stored));

        String prompt = service.buildSearchReply("欢迎来到龙餐馆", userKey);
        assertTrue(prompt.contains("相近的作品") && prompt.contains("1. 电影 欢迎来龙餐馆 (2026)"), prompt);
        assertTrue(service.hasContinuation("1", userKey));
        assertFalse(prompt.contains("我的世界") || prompt.contains("https://"));
        verify(resourceLinkService, never()).list(any(QueryWrapper.class));
        verify(resourceDiscoveryService, never()).enqueue(any());
        assertTrue(service.buildSearchReply("1", userKey).contains(stored.getUrl()));
        verify(movieService).getById(film.getId());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void numberedQueryKeepsNormalCandidateFlowWithoutDroppingTheNumberOrSearchingResources() {
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie("restaurant", "欢迎来龙餐馆", 2026)));
        String reply = service.buildSearchReply("欢迎来到龙餐馆2", "qq:numbered");
        // A numeric query can already prompt for confirmation from the regular prefix results.
        assertFalse(reply.contains("相近的作品") || reply.contains("https://"), reply);
        verify(resourceLinkService, never()).list(any(QueryWrapper.class));
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"欢迎来到龙餐馆第二季", "欢迎来新龙餐馆", "欢迎来到龙旅馆", "欢迎来到龙餐馆二"})
    void extraWordSuggestionDoesNotDiscardVersionsOrDifferentTitles(String query) {
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie("restaurant", "欢迎来龙餐馆", 2026)));
        String reply = service.buildSearchReply(query, "qq:variant");
        assertTrue(reply.contains("没有找到可信影片元数据"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @Test
    void extraWordSuggestionDoesNotOverrideNormalCandidatesOrRevealBlockedFilms() {
        var film = movie("restaurant", "欢迎来龙餐馆", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("欢迎来到龙餐馆", 10))
                .thenReturn(List.of(candidate(15L, "欢迎来到龙餐馆", 2025, 140)), List.of());
        String reply = service.buildSearchReply("欢迎来到龙餐馆", "qq:normal");
        assertTrue(reply.contains("欢迎来到龙餐馆 (2025)"), reply);
        assertFalse(reply.contains("欢迎来龙餐馆 (2026)"));
        qqBotProperties.setBlockedKeywords("欢迎来龙餐馆");
        String blocked = service.buildSearchReply("欢迎来到龙餐馆", "qq:blocked-title");
        assertFalse(blocked.contains("欢迎来龙餐馆"), blocked);
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @Test
    void explicitSeasonSearchDoesNotOfferKnownDifferentSeasonAsFallback() {
        MovieMetadata first = libraryLoki();
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(first));

        String reply = service.buildSearchReply("洛基第二季", "qq:season-guard");

        assertTrue(reply.contains("没有找到可信影片元数据"), reply);
        assertFalse(reply.contains("请选择要搜索的影片"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @Test
    void searchesSupplementalChannelsOnceAfterRegularCandidatesAreRejected() {
        useTemporaryLibraryService();
        resourceHubProperties.setEnabled(true);
        resourceHubProperties.getPansou().setTelegramFallbackEnabled(true);
        MovieMetadata movie = libraryLoki();
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        var rejected = discovery(13101L, movie.getId(), "QUARK", "洛基 第二季", "https://pan.quark.cn/s/wrong-season");
        var match = discovery(13102L, movie.getId(), "QUARK", "洛基 第一季 1080P", "https://pan.quark.cn/s/fixture-tg-season1");
        match.setSourceRef("TG:sample:42");
        var supplemental = new java.util.concurrent.atomic.AtomicBoolean();
        when(resourceDiscoveryService.enqueue(any())).thenAnswer(call -> {
            ResourceDiscoveryRequest request = call.getArgument(0);
            if (Boolean.TRUE.equals(request.getTelegramOnly())) supplemental.set(true);
            return task(101L);
        });
        var discovered = emptyDiscovery(101L);
        discovered.setDiscovered(1);
        when(resourceDiscoveryService.runTask(101L)).thenReturn(discovered);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenAnswer(call ->
                supplemental.get() ? List.of(rejected, match) : List.of(rejected));

        String reply = service.buildSearchReply(movie.getTitleCn(), "qq:one-telegram-round");

        assertTrue(reply.contains(match.getTitle()), reply);
        assertFalse(reply.contains(rejected.getTitle()), reply);
        var calls = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService, org.mockito.Mockito.atLeast(2)).enqueue(calls.capture());
        var requests = calls.getAllValues();
        assertEquals(1, requests.stream().filter(request -> Boolean.TRUE.equals(request.getTelegramOnly())).count());
        assertTrue(Boolean.TRUE.equals(requests.get(requests.size() - 1).getTelegramOnly()));
        assertTrue(Boolean.TRUE.equals(requests.get(requests.size() - 1).getDeferTransfer()));
        assertEquals("洛基", requests.get(requests.size() - 1).getKeyword());
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void doesNotReturnOtherProvidersWithoutAValidOwnedQuarkShare() {
        MovieMetadata movie = movie("movie_404", "没有夸克的影片", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of());
        DiscoveredResource baidu = cloud(
                "BAIDU",
                "没有夸克的影片 1080P",
                "https://pan.baidu.com/s/should-not-send");
        when(panSouClient.searchClouds(anyString(), anySet(), anyInt())).thenReturn(List.of(baidu));

        String initial = service.buildSearchReply("没有夸克的影片", "no-quark-user");
        String requested = service.buildSearchReply("百度 1", "no-quark-user");

        assertEquals("暂无视频资源", initial);
        assertEquals("暂无视频资源", requested);
        assertFalse(initial.contains(baidu.getUrl()));
        assertFalse(requested.contains(baidu.getUrl()));
        verify(panSouClient, org.mockito.Mockito.never())
                .searchClouds(anyString(), anySet(), anyInt());
    }

    @Test
    void noVideoReplyAddsOnlyCurrentGyingSeedShareLinksAndCodes() {
        useTemporaryLibraryService();
        var movie = movie("riverdale-s1", "河谷镇 第一季", 2017);
        movie.setSeason(1); movie.setCategory("tv"); movie.setSeriesName("河谷镇"); movie.setTmdbType("tv");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        var seed = archive(movie, "QUARK", "https://pan.quark.cn/s/riverdale-seed");
        var duplicate = archive(movie, "QUARK", seed.getUrl());
        duplicate.setCode("7284");
        var second = archive(movie, "XUNLEI", "https://pan.xunlei.com/s/current");
        second.setCode("脏码");
        var wrongSeason = archive(movie, "QUARK", "https://pan.quark.cn/s/other-season");
        wrongSeason.setMovieId("riverdale-s2");
        var invalid = archive(movie, "QUARK", "https://pan.quark.cn/s/expired");
        invalid.setLinkStatus("INVALID");
        var magnet = archive(movie, "QUARK", "https://pan.quark.cn/s/magnet-metadata");
        magnet.setType("MAGNET");
        var unverified = archive(movie, "QUARK", "https://pan.quark.cn/s/unverified");
        unverified.setValidatedAt(null);
        var badUrl = archive(movie, "QUARK", "https://evil.example/s/untrusted");
        var malformedSharePath = archive(movie, "QUARK", "https://pan.quark.cn/s/share/subroute");
        var missingProvider = archive(movie, null, "https://pan.quark.cn/s/missing-provider");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(
                seed, duplicate, second, wrongSeason, invalid, magnet, unverified, badUrl, malformedSharePath,
                missingProvider));
        String expected = "暂无视频资源\n" + seed.getUrl() + "\n提取码：7284\n" + second.getUrl();
        assertEquals(expected, service.buildSearchReply(movie.getTitleCn(), "qq:seed"));
        assertEquals(expected, service.buildSearchReply("资源", "qq:seed"));
        assertEquals(expected, service.buildSearchReply("夸克原链 " + movie.getTitleCn(), "qq:seed-original"));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    private ResourceLink archive(MovieMetadata movie, String provider, String url) {
        ResourceLink seed = link(provider, "河谷镇 磁力种子", url);
        seed.setMovieId(movie.getId());
        seed.setType("TORRENT");
        seed.setSource("GYING_P2P_ARCHIVE");
        seed.setValidatedAt(java.time.LocalDateTime.now());
        return seed;
    }

    @Test
    void prefersUserConfirmedCompleteShareOverAutomaticShareWithSameTitle() {
        MovieMetadata eighthSeason = movie("season_8", "\u6743\u529b\u7684\u6e38\u620f \u7b2c\u516b\u5b63", 2019);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(eighthSeason));
        ResourceLink singleEpisode = link(
                "QUARK",
                "\u6743\u529b\u7684\u6e38\u620f \u51688\u5b63 4K 1TB",
                "https://pan.quark.cn/s/single-episode");
        singleEpisode.setSource("RESOURCE_HUB");
        ResourceLink completeSeries = link(
                "QUARK",
                "\u6743\u529b\u7684\u6e38\u620f \u51688\u5b63 4K 1TB",
                "https://pan.quark.cn/s/complete-user-share");
        completeSeries.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(singleEpisode, completeSeries));
        when(panSouClient.checkLink(completeSeries.getUrl()))
                .thenReturn(new LinkCheckResult(completeSeries.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("\u6743\u529b\u7684\u6e38\u620f \u7b2c\u516b\u5b63", "season-eight-user");

        assertTrue(reply.contains(completeSeries.getName()));
        assertTrue(reply.contains(completeSeries.getUrl()));
        assertTrue(reply.contains(singleEpisode.getUrl()));
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void reusesOwnedCompleteSeriesShareFromAnotherSeason() {
        MovieMetadata firstSeason = movie("season_1", "权力的游戏 第一季", 2011);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(firstSeason));
        ResourceLink completeSeries = link(
                "QUARK",
                "权力的游戏 全8季 4K",
                "https://pan.quark.cn/s/complete-series");
        completeSeries.setSource("RESOURCE_HUB");
        ResourceLink prequel = link(
                "QUARK",
                "权力的游戏前传：龙族 4K",
                "https://pan.quark.cn/s/unrelated-prequel");
        prequel.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(completeSeries));
        when(panSouClient.checkLink(completeSeries.getUrl()))
                .thenReturn(new LinkCheckResult(completeSeries.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("权力的游戏 第一季", "series-user");

        assertTrue(reply.contains(completeSeries.getName()));
        assertTrue(reply.contains("https://pan.quark.cn/s/complete-series"));
        assertFalse(reply.contains("https://pan.quark.cn/s/unrelated-prequel"));
        verify(resourceDiscoveryService, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void keepsResourceCandidatesAfterInvalidShareSoUserCanChooseAnotherNumber() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("retry_selection", "候选重试测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(701L));
        ResourceDiscoveryRunResult run = emptyDiscovery(701L);
        run.setDiscovered(2);
        when(resourceDiscoveryService.runTask(701L)).thenReturn(run);

        ResourceDiscoveryResult invalid = discovery(
                801L, movie.getId(), "QUARK", "候选重试测试 4K 失效", "https://pan.quark.cn/s/invalid");
        ResourceDiscoveryResult valid = discovery(
                802L, movie.getId(), "XUNLEI", "候选重试测试 1080P 可用", "https://pan.xunlei.com/s/valid");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(invalid, valid));
        when(discoveryResultService.getById(invalid.getId())).thenReturn(invalid);
        when(discoveryResultService.getById(valid.getId())).thenReturn(valid);

        QuarkTransferTask quarkTask = new QuarkTransferTask();
        quarkTask.setId(901L);
        quarkTask.setStatus("PENDING");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(quarkTask);
        when(quarkTransferRunnerService.submitOne(quarkTask.getId()))
                .thenThrow(new IllegalStateException("好友已取消分享"));

        XunleiTransferTask xunleiTask = new XunleiTransferTask();
        xunleiTask.setId(902L);
        xunleiTask.setStatus("SUCCEEDED");
        xunleiTask.setShareUrl("https://pan.xunlei.com/s/valid-owned");
        when(xunleiTransferTaskService.getById(xunleiTask.getId())).thenReturn(xunleiTask);
        when(xunleiTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(xunleiTask);
        when(xunleiTransferRunnerService.submitOne(xunleiTask.getId())).thenReturn(successfulTransfer());
        ResourceLink ready = link(
                "XUNLEI", "候选重试测试 1080P 可用", "https://pan.xunlei.com/s/valid-owned");
        valid.setResourceLinkId(1001L);
        when(resourceLinkService.getById(1001L)).thenReturn(ready);
        when(panSouClient.checkLink(ready.getUrl()))
                .thenReturn(new LinkCheckResult(ready.getUrl(), true, true, "ok"));

        String candidates = service.buildSearchReply("候选重试测试", "retry-selection-user");
        String invalidReply = service.buildSearchReply("1", "retry-selection-user");
        String selectedReply = service.buildSearchReply("2", "retry-selection-user");

        assertTrue(candidates.contains("1. 候选重试测试 4K 失效"));
        assertTrue(candidates.contains("2. 候选重试测试 1080P 可用"));
        assertTrue(invalidReply.contains("暂未找到可用链接") || invalidReply.contains("https://pan.quark.cn/s/"), invalidReply);
        assertNeutral(invalidReply);
        assertTrue(selectedReply.contains("https://pan.xunlei.com/s/valid-owned"));
        verify(xunleiTransferRunnerService).submitOne(xunleiTask.getId());
    }

    @Test
    void showsTenResourceChoicesPerPageAndSupportsPagination() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata movie = movie("ten_choices", "十条候选测试", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(702L));
        ResourceDiscoveryRunResult run = emptyDiscovery(702L);
        run.setDiscovered(12);
        when(resourceDiscoveryService.runTask(702L)).thenReturn(run);
        List<ResourceDiscoveryResult> discoveries = new java.util.ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            discoveries.add(discovery(810L + i, movie.getId(), "QUARK", "夸克候选 " + i,
                    "https://pan.quark.cn/s/q" + i));
        }
        for (int i = 1; i <= 4; i++) {
            discoveries.add(discovery(820L + i, movie.getId(), "XUNLEI", "迅雷候选 " + i,
                    "https://pan.xunlei.com/s/x" + i));
        }
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(discoveries);

        String reply = service.buildSearchReply("十条候选测试", "ten-choice-user");
        long numbered = reply.lines().filter(line -> line.matches("\\d+\\. .*" )).count();

        assertEquals(10, numbered);
        assertTrue(reply.indexOf("夸克候选 7") < reply.indexOf("迅雷候选 1"));
        assertTrue(reply.contains("迅雷候选 3"));
        assertFalse(reply.contains("夸克候选 8"));
        assertFalse(reply.contains("迅雷候选 4"));

        String nextPage = service.buildSearchReply("下一页", "ten-choice-user");
        assertTrue(nextPage.contains("当前第 2/2 页"));
        assertTrue(nextPage.contains("夸克候选 8"));
        assertTrue(nextPage.contains("迅雷候选 4"));
    }

    @Test
    void builtInAndConfiguredBlocklistStopsWebAndQqBeforeAnySearch() {
        for (String key : List.of("web:blocked", "qq:blocked")) {
            assertTrue(service.buildSearchReply("ＰＯＲＮ", key).contains("不支持的内容"));
            qqBotProperties.setBlockedKeywords("禁搜测试");
            assertTrue(service.buildSearchReply("禁 搜 测 试", key).contains("不支持的内容"));
        }
        org.mockito.Mockito.verifyNoInteractions(movieService, resourceLinkService, gyingSourceWorkflowService,
                tmdbMetadataSyncService, panSouClient, resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void blocklistChangesInvalidateCachedLibraryContinuation() {
        MovieMetadata local = movie("policy-cache", "缓存影片", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink saved = link("QUARK", "缓存影片资源", "https://pan.quark.cn/s/policy-fixture");
        saved.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(saved));
        assertTrue(service.buildSearchReply("缓存影片", "web:policy").contains("资源库已有资源"));
        qqBotProperties.setBlockedKeywords("缓存影片");
        assertTrue(service.buildSearchReply("资源", "web:policy").contains("不支持的内容"));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqReturnsApprovedLibraryResourcesEvenWhenReleaseDateIsFuture() {
        MovieMetadata local = movie("outbreak", "生化危机：爆发夜", 2099);
        local.setReleaseDates("2099-10-05(中国大陆)"); local.setResourceStatus("TRAILER");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink saved = link("QUARK", "爆发夜 已入库资源", "https://pan.quark.cn/s/outbreak-fixture");
        saved.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(saved));
        String reply = service.buildSearchReply("生化危机：爆发夜", "qq:outbreak");
        assertTrue(reply.contains(saved.getUrl())); assertFalse(reply.contains("尚未上映"));
        org.mockito.Mockito.verifyNoInteractions(tmdbMetadataSyncService, gyingSourceWorkflowService,
                resourceDiscoveryService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void regionalReleaseDateUsesEarliestValidDateNotFirstRegion() {
        MovieMetadata local = movie("regions", "跨地区上映", 2026);
        local.setReleaseDates("2099-10-05(中国大陆) / 2020-09-16(法国) / 2020-09-18(美国)");
        assertEquals(false, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "isUpcoming", local));
        local.setReleaseDates("2099-10-05(中国大陆)");
        assertEquals(true, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "isUpcoming", local));
    }

    @Test
    void readsCurrentSystemBlocklistForEveryRequestWithoutReloadOrRestart() {
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("qq.bot.blocked_keywords", "")).thenReturn("临时禁词甲", "临时禁词乙");
        assertTrue(service.buildSearchReply("临时禁词甲", "web:live-config").contains("不支持的内容"));
        assertTrue(service.buildSearchReply("临时禁词乙", "qq:live-config").contains("不支持的内容"));
        verify(config, org.mockito.Mockito.times(2)).getConfigValue("qq.bot.blocked_keywords", "");
        org.mockito.Mockito.verifyNoInteractions(movieService, resourceDiscoveryService, panSouClient);
    }

    @Test
    void qqStaleTrailerStatusReturnsExistingResourcesBeforeExternalMovieCandidates() {
        MovieMetadata local = movie("stale-trailer", "生化危机：爆发夜", 2026);
        local.setReleaseDates("2099-10-05(中国大陆) / 2020-09-16(法国)");
        local.setResourceStatus("TRAILER");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink quark = link("QUARK", "已审核夸克资源", "https://pan.quark.cn/s/stale-fixture");
        quark.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(quark));
        String reply = service.buildSearchReply("生化危机：爆发夜", "qq:stale-trailer");
        assertTrue(reply.contains(quark.getUrl())); assertFalse(reply.contains("尚未上映"));
        org.mockito.Mockito.verifyNoInteractions(tmdbMetadataSyncService, gyingSourceWorkflowService,
                resourceDiscoveryService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService);
    }


    @Test
    void qqLibraryExcludesP2pAndCloudMetadataArchivesBeforeTheQueryLimit() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("qq-disk-only", "网盘类型测试", 2099);
        local.setResourceStatus("TRAILER");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        java.util.ArrayList<ResourceLink> excluded = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            ResourceLink archive = link(i % 2 == 0 ? "QUARK" : "XUNLEI", "种子归档" + i,
                    "https://pan.quark.cn/s/metadata-" + i);
            archive.setMovieId(local.getId()); archive.setType("TORRENT");
            archive.setSource("GYING_P2P_ARCHIVE"); excluded.add(archive);
        }
        ResourceLink magnet = link("P2P", "原始磁力", "magnet:?xt=urn:btih:qq-magnet");
        magnet.setType("MAGNET"); excluded.add(magnet);
        ResourceLink torrent = link("P2P", "原始种子", "https://example.test/qq.torrent");
        torrent.setType("TORRENT"); excluded.add(torrent);
        ResourceLink online = link("ONLINE", "在线播放", "https://example.test/online");
        online.setType("ONLINE"); excluded.add(online);
        excluded.add(link("QUARK", "错误类型磁力", "magnet:?xt=urn:btih:mislabeled"));
        excluded.forEach(link -> link.setMovieId(local.getId()));
        ResourceLink quark = link("QUARK", "已有夸克视频", "https://pan.quark.cn/s/qq-video");
        ResourceLink xunlei = link("XUNLEI", "已有迅雷视频", "https://pan.xunlei.com/s/qq-video");
        quark.setMovieId(local.getId()); xunlei.setMovieId(local.getId());
        java.util.ArrayList<ResourceLink> rows = new java.util.ArrayList<>(excluded);
        rows.add(quark); rows.add(xunlei);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(rows);

        String reply = service.buildSearchReply("网盘类型测试", "qq:disk-only");

        assertTrue(reply.contains("资源库已有资源"));
        assertTrue(reply.contains(quark.getUrl())); assertTrue(reply.contains(xunlei.getUrl()));
        for (ResourceLink link : excluded) {
            assertFalse(reply.contains(link.getUrl()), link.getName());
            assertFalse(reply.contains(link.getName()), link.getName());
        }
        ArgumentCaptor<QueryWrapper> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(resourceLinkService).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("type ="));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("DISK"));
        assertTrue(query.getValue().getSqlSegment().contains("LIMIT 50"));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, panSouClient,
                quarkTransferRunnerService, xunleiTransferRunnerService);
        verify(resourceLinkService, never()).updateById(any());
    }

    @Test
    void qqOwnedResourceCandidatesAlsoExcludeCloudHostedTorrents() {
        MovieMetadata local = movie("qq-owned-disk", "自有网盘类型测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink video = link("QUARK", "自有网盘类型测试 1080P", "https://pan.quark.cn/s/owned-video");
        video.setSource("RESOURCE_HUB"); video.setMovieId(local.getId());
        ResourceLink archive = link("XUNLEI", "自有网盘类型测试 磁力种子", "https://pan.xunlei.com/s/owned-archive");
        archive.setSource("RESOURCE_HUB"); archive.setType("TORRENT"); archive.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(archive, video));
        when(panSouClient.checkLink(video.getUrl()))
                .thenReturn(new LinkCheckResult(video.getUrl(), true, true, "ok"));

        String reply = service.buildSearchReply("自有网盘类型测试", "qq:owned-disk");

        assertTrue(reply.contains(video.getName())); assertTrue(reply.contains(video.getUrl()));
        assertFalse(reply.contains(archive.getName())); assertFalse(reply.contains(archive.getUrl()));
        verify(panSouClient, never()).checkLink(archive.getUrl());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqBareResourceFollowupSearchesOtherVersionsAfterFutureDatedLibraryReply() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("qq-library-more", "资源继续测试", 2099);
        local.setResourceStatus("TRAILER");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink saved = link("QUARK", "已入库版本", "https://pan.quark.cn/s/library-more");
        saved.setMovieId(local.getId()); saved.setSource("MANUAL");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(saved));
        assertTrue(service.buildSearchReply("资源继续测试", "qq:library-more").contains(saved.getUrl()));
        verify(resourceDiscoveryService, never()).enqueue(any());
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(9910L));
        ResourceDiscoveryRunResult found = new ResourceDiscoveryRunResult(); found.setDiscovered(1);
        when(resourceDiscoveryService.runTask(9910L)).thenReturn(found);
        ResourceDiscoveryResult alternative = discovery(9911L, local.getId(), "XUNLEI",
                "资源继续测试 4K 中文字幕", "https://pan.xunlei.com/s/alternative");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(alternative));

        String reply = service.buildSearchReply("资源", "qq:library-more");

        assertTrue(reply.contains("资源继续测试 4K 中文字幕"));
        assertFalse(reply.contains("资源库已有资源")); assertFalse(reply.contains("尚未上映"));
        ArgumentCaptor<ResourceDiscoveryRequest> request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals(local.getId(), request.getValue().getMovieId());
        assertEquals("资源继续测试 2099", request.getValue().getKeyword());
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
        assertTrue(service.buildSearchReply("资源", "qq:another-user").contains("请先发送"));
    }

    @Test
    void qqUpcomingMovieWithOnlyP2pArchivesDoesNotClaimVideoAvailability() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("qq-upcoming-p2p", "仅种子测试", 2099);
        local.setResourceStatus("TRAILER");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink archive = link("QUARK", "磁力种子归档", "https://pan.quark.cn/s/only-metadata");
        archive.setType("TORRENT"); archive.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(archive));

        String reply = service.buildSearchReply("仅种子测试", "qq:upcoming-p2p");

        assertTrue(reply.contains("尚未上映")); assertFalse(reply.contains("资源库已有资源"));
        assertFalse(reply.contains(archive.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqUpcomingContinuationRechecksThatTheLibraryVideoStillExists() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("qq-library-revoked", "库内失效测试", 2099);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink saved = link("QUARK", "已有视频", "https://pan.quark.cn/s/revoked");
        saved.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(saved));
        assertTrue(service.buildSearchReply("库内失效测试", "qq:revoked").contains(saved.getUrl()));
        saved.setLinkStatus("INVALID");

        String reply = service.buildSearchReply("资源", "qq:revoked");

        assertTrue(reply.contains("尚未上映")); assertFalse(reply.contains(saved.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qq:expired-share", "web:expired-share"})
    void searchFallsThroughToFreshCandidatesWhenLibrarySharesAreExcluded(String userKey) {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("expired-share", "临时分享测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(tmdbMetadataSyncService.searchCandidatesByKeyword(local.getTitleCn(), 10))
                .thenReturn(List.of(candidate(9909L, "临时分享测试之外", 2023, 120)));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(9912L));
        ResourceDiscoveryRunResult found = new ResourceDiscoveryRunResult();
        found.setDiscovered(1);
        when(resourceDiscoveryService.runTask(9912L)).thenReturn(found);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery(
                9913L, local.getId(), "QUARK", "临时分享测试 4K", "https://pan.quark.cn/s/fresh-source")));

        String reply = service.buildSearchReply(local.getTitleCn(), userKey);

        assertTrue(reply.contains("请选择资源"));
        assertTrue(reply.contains("临时分享测试 4K"));
        assertFalse(reply.contains("资源库已有资源"));
        verify(resourceDiscoveryService).enqueue(any());
        ArgumentCaptor<QueryWrapper> queries = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(resourceLinkService, times(3)).list(queries.capture());
        for (QueryWrapper query : queries.getAllValues()) {
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("NOT EXISTS (SELECT 1 FROM qq_transfer_cleanup_job"));
            assertTrue(sql.contains("cleanup.resource_link_id = resource_link.id"));
            assertTrue(sql.contains("cleanup.status = 'SUCCEEDED' OR cleanup.delete_after <= #{"));
            assertTrue(sql.contains("quark.share_url_hash = resource_link.url_hash"));
            assertTrue(sql.contains("xunlei.share_url_hash = resource_link.url_hash"));
        }
    }

    @Test
    void exactTitleWithDifferentYearStillRequiresFilmConfirmationWhenLibraryIsEmpty() {
        MovieMetadata local = movie("exact-title-local", "同名确认测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(tmdbMetadataSyncService.searchCandidatesByKeyword(local.getTitleCn(), 10))
                .thenReturn(List.of(candidate(9915L, local.getTitleCn(), 2023, 120)));

        String reply = service.buildSearchReply(local.getTitleCn(), "qq:exact-title-confirmation");

        assertTrue(reply.contains("请选择要搜索的影片"));
        assertTrue(reply.contains("2023"));
        assertTrue(reply.contains("2024"));
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @Test
    void cachedOwnedChoiceIsNotReturnedAfterItExpires() {
        MovieMetadata local = movie("expired-choice", "候选到期测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink cached = link("QUARK", "候选到期测试 4K", "https://pan.quark.cn/s/expiring-choice");
        cached.setId(9914L);
        cached.setMovieId(local.getId());
        cached.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn(List.of(), List.of(cached), List.of());
        when(panSouClient.checkLink(cached.getUrl()))
                .thenReturn(new LinkCheckResult(cached.getUrl(), true, true, "ok"));
        assertTrue(service.buildSearchReply(local.getTitleCn(), "qq:expired-choice").contains(cached.getUrl()));

        String reply = service.buildSearchReply("1", "qq:expired-choice");

        assertTrue(reply.contains("暂未找到可用链接"), reply);
        assertFalse(reply.contains(cached.getUrl()));
        verify(panSouClient).checkLink(cached.getUrl());
        ArgumentCaptor<QueryWrapper> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(resourceLinkService).count(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("NOT EXISTS (SELECT 1 FROM qq_transfer_cleanup_job"));
    }

    @Test
    void qqLibraryContinuationStillHonorsChangedModerationPolicy() {
        MovieMetadata local = movie("qq-library-policy", "库内策略测试", 2099);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink saved = link("QUARK", "已有视频", "https://pan.quark.cn/s/qq-policy");
        saved.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(saved));
        assertTrue(service.buildSearchReply("库内策略测试", "qq:policy").contains(saved.getUrl()));
        qqBotProperties.setBlockedKeywords("库内策略测试");
        assertTrue(service.buildSearchReply("资源", "qq:policy").contains("不支持的内容"));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    private MovieSearchCandidate candidate(Long tmdbId, String title, int year, int score) {
        return new MovieSearchCandidate(tmdbId, "tv", title, null, year, score);
    }

    private ResourceLink magnet(MovieMetadata movie, int number) {
        ResourceLink link = link("P2P", "版本 " + number, "magnet:?xt=urn:btih:" + "%040x".formatted(number));
        link.setMovieId(movie.getId());
        link.setType("MAGNET");
        return link;
    }

    @Test
    void magnetSearchReturnsOnlyDistinctPublicNativeLinksWithoutDiscoveryOrTransfer() {
        MovieMetadata local = movie("native-only", "磁力测试影片", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        List<ResourceLink> rows = java.util.stream.IntStream.rangeClosed(1, 15).mapToObj(i -> magnet(local, i)).toList();
        rows.get(1).setUrl("magnet:?xt=urn:btih:" + "AJ3K".repeat(8));
        rows.get(2).setUrl(rows.get(0).getUrl() + "&dn=another-name");
        rows.get(3).setUrl("https://example.invalid/archived-magnet.txt");
        rows.get(4).setUrl("magnet:?xt=urn:btih:invalid");
        rows.get(5).setUrl(rows.get(5).getUrl() + "&dn=%");
        rows.get(6).setType("DISK");
        rows.get(7).setAuditStatus(0);
        rows.get(8).setStatus("DELETED");
        rows.get(9).setDeletedAt(java.time.LocalDateTime.now());
        rows.get(10).setLinkStatus("INVALID");
        rows.get(11).setSource("BAIDU_TEMP");
        rows.get(12).setMovieId("other");
        rows.get(13).setName("隐藏资源");
        rows.get(14).setUrl(rows.get(14).getUrl() + "&dn=" + "a".repeat(4096));
        qqBotProperties.setBlockedKeywords("隐藏资源");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(rows);

        var result = service.searchMagnets(local.getTitleCn(), "web:1");

        assertEquals(2, result.links().size());
        assertEquals(rows.get(0).getName(), result.links().get(0).name());
        assertEquals(rows.get(0).getUrl(), result.links().get(0).url());
        assertEquals(rows.get(1).getUrl(), result.links().get(1).url());
        assertTrue(result.text().contains("2024"));
        assertFalse(result.text().contains("magnet:"));
        assertEquals(1, result.current());
        assertEquals(1, result.pages());
        ArgumentCaptor<QueryWrapper> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(movieService).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("movie_id = movie_metadata.id"));
        verify(resourceLinkService).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("type = 'MAGNET'"));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("BAIDU_TEMP"));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService, resourceDiscoveryService,
                discoveryResultService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void magnetSearchSeparatesAccountAndDiskChoicesAndRejectsMaterialCommands() {
        MovieMetadata first = movie("edition-1", "同名影片测试", 2023);
        MovieMetadata second = movie("edition-2", "同名影片测试", 2025);
        ResourceLink disk = link("QUARK", "正片", "https://pan.quark.cn/s/fixture");
        disk.setMovieId(first.getId());
        ResourceLink selected = magnet(second, 2);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(first, second));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(disk, magnet(first, 1), selected));
        String key = "web:2";
        assertTrue(service.buildSearchReply(first.getTitleCn(), key).contains("请选择要搜索的影片"));
        assertTrue(service.searchMagnets("1", key).links().isEmpty());
        assertTrue(service.searchMagnets("资料 Python", key).text().contains("片名"));
        var choices = service.searchMagnets(first.getTitleCn(), key);
        assertTrue(choices.text().contains("请选择要搜索的影片"));
        assertTrue(choices.links().isEmpty());
        assertEquals(0, choices.pages());
        assertTrue(service.searchMagnets("2", "web:other").links().isEmpty());
        assertTrue(service.searchMagnets("3", key).links().isEmpty());
        var result = service.searchMagnets("2", key);
        assertEquals(1, result.links().size());
        assertEquals(selected.getUrl(), result.links().get(0).url());
        assertTrue(service.buildSearchReply("1", key).contains(disk.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, panSouClient,
                quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void magnetPagesRecheckAvailabilityAndExpireWithoutLeavingDiskContinuations() {
        QqBotServiceImpl timed = spy(service);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        doReturn(start).when(timed).now();
        MovieMetadata local = movie("many", "多个磁力版本", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        var links = java.util.stream.IntStream.rangeClosed(1, 12).mapToObj(i -> magnet(local, i)).toList();
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(links);
        String key = "web:3";
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        timed.configureSearchLimits(config);
        when(config.getConfigValue("resource.search.rate_limit_per_minute", "5")).thenReturn("1");
        when(rateLimiter.retryAfterMillis(eq("web-search-user"), eq(key), eq(1), any())).thenReturn(0L, 1000L);
        var first = timed.searchMagnets(local.getTitleCn(), key);
        assertEquals(10, first.links().size());
        assertTrue(first.text().contains("当前第 1/2 页"));
        assertFalse(timed.hasContinuation("下一页", key));
        assertTrue(timed.searchMagnets("下一页", "web:other").links().isEmpty());
        links.get(10).setAuditStatus(0);
        var second = timed.searchMagnets("下一页", key);
        assertEquals(2, second.current());
        assertEquals(2, second.pages());
        assertEquals(1, second.links().size());
        assertEquals(links.get(11).getUrl(), second.links().get(0).url());
        assertEquals(first.links(), timed.searchMagnets("上一页", key).links());
        doReturn(start.plusSeconds(301)).when(timed).now();
        assertTrue(timed.searchMagnets("下一页", key).links().isEmpty());
        verify(resourceLinkService, times(3)).list(any(QueryWrapper.class));
        verify(rateLimiter).retryAfterMillis(eq("web-search-user"), eq(key), eq(1), any());
        assertTrue(timed.searchMagnets(local.getTitleCn(), key).text().contains("太频繁"));
    }

    @Test
    void rateLimitedNewMagnetTitleDropsThePreviousPageContext() {
        String key = "web:limited";
        MovieMetadata movie = movie("prior-title", "上次搜索的影片", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        var links = java.util.stream.IntStream.rangeClosed(1, 11).mapToObj(i -> magnet(movie, i)).toList();
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(links);
        when(rateLimiter.retryAfterMillis(eq("web-search-user"), eq(key), anyInt(), any())).thenReturn(0L, 1000L);

        assertEquals(2, service.searchMagnets(movie.getTitleCn(), key).pages());
        assertTrue(service.searchMagnets("另一部影片", key).text().contains("太频繁"));
        assertTrue(service.searchMagnets("下一页", key).links().isEmpty());
        verify(resourceLinkService).list(any(QueryWrapper.class));
    }

    @ParameterizedTest
    @CsvSource({"沙丘 2021, 2", "沙丘（2021）, 1", "《沙丘》 (2021), 1"})
    void magnetSearchUsesTheRequestedEditionAndBindsYearAndTitle(String query, int lookups) {
        MovieMetadata older = movie("first-edition", "沙丘", 1984);
        MovieMetadata selected = movie("new-edition", "沙丘", 2021);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(older, selected));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(magnet(older, 1), magnet(selected, 2)));
        var result = service.searchMagnets(query, "web:edition");
        assertTrue(result.text().contains("2021"));
        assertEquals(1, result.links().size());
        assertEquals("版本 2", result.links().get(0).name());
        ArgumentCaptor<QueryWrapper> lookup = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(movieService, times(lookups)).list(lookup.capture());
        var condition = lookup.getValue();
        assertFalse(condition.getSqlSegment().contains("沙丘"));
        assertTrue(condition.getParamNameValuePairs().containsValue("沙丘"));
        assertTrue(condition.getParamNameValuePairs().containsValue(2021));
    }

    @ParameterizedTest
    @CsvSource({"Wonder Woman 1984, 2020", "Blade Runner 2049, 2017", "Cars 2, 2011", "Avengers 5, 2026"})
    void magnetSearchKeepsNumbersInAnExactEnglishTitle(String title, int releaseYear) {
        MovieMetadata movie = movie("literal-number", "数字片名", releaseYear);
        movie.setTitleEn(title);
        movie.setCategory("mv");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink version = magnet(movie, 1);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(version));

        var result = service.searchMagnets(title, "web:literal");

        assertTrue(result.text().contains("(" + releaseYear + ")"));
        assertEquals(1, result.links().size());
        assertEquals(version.getUrl(), result.links().get(0).url());
        ArgumentCaptor<QueryWrapper> lookup = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(movieService).list(lookup.capture());
        assertFalse(lookup.getValue().getSqlSegment().contains(title));
        assertTrue(lookup.getValue().getParamNameValuePairs().containsValue(title));
    }

    @Test
    void magnetSeasonLookupFallsBackAfterDiscardingTheSameNamedFilm() {
        MovieMetadata film = movie("film", "冰血暴", 1996);
        film.setCategory("mv");
        MovieMetadata series = movie("second", "冰血暴 第二季", 2015);
        series.setCategory("tv");
        series.setSeason(2);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film), List.of(film, series));
        ResourceLink wrong = magnet(series, 1);
        wrong.setName("冰血暴 第一季");
        ResourceLink valid = magnet(series, 2);
        valid.setName("冰血暴 第二季");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(magnet(film, 3), wrong, valid));

        var result = service.searchMagnets("冰血暴 第2季", "web:season");

        assertTrue(result.text().contains("冰血暴 第二季 (2015)"));
        assertEquals(1, result.links().size());
        assertEquals(valid.getUrl(), result.links().get(0).url());
        verify(movieService, times(2)).list(any(QueryWrapper.class));
    }

    @Test
    void magnetSearchMatchesExplicitSeasonAndRejectsMislabeledRows() {
        MovieMetadata first = movie("season-1", "星桥", 2024);
        first.setCategory("tv");
        first.setSeason(1);
        MovieMetadata second = movie("season-2", "星桥", 2025);
        second.setCategory("tv");
        second.setSeason(2);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(first, second));
        ResourceLink valid = magnet(second, 1);
        valid.setName("星桥 第2季 4K");
        ResourceLink wrong = magnet(second, 2);
        wrong.setName("星桥 第1季 4K");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(valid, wrong));
        var result = service.searchMagnets("星桥 第2季", "web:4");
        assertTrue(result.text().contains("第2季"));
        assertEquals(1, result.links().size());
        assertEquals(valid.getUrl(), result.links().get(0).url());
    }

    @Test
    void magnetSearchReusesCurrentWebAccountLimitAndContentPolicy() {
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue(eq("qq.bot.blocked_keywords"), anyString())).thenReturn("临时禁词甲");
        when(config.getConfigValue("resource.search.rate_limit_per_minute", "5")).thenReturn("2");
        when(rateLimiter.retryAfterMillis(eq("web-search-user"), eq("web:5"), eq(2), any())).thenReturn(1000L);
        assertTrue(service.searchMagnets("临时禁词甲", "web:5").text().contains("不支持的内容"));
        assertTrue(service.searchMagnets("星际穿越", "web:5").text().contains("太频繁"));
        assertTrue(service.buildSearchReply("星际穿越", "web:5").contains("太频繁"));
        verify(rateLimiter, times(2)).retryAfterMillis(eq("web-search-user"), eq("web:5"), eq(2), any());
        org.mockito.Mockito.verifyNoInteractions(movieService, resourceLinkService, resourceDiscoveryService);
    }

    @Test
    void webReturnsApprovedLibraryResourcesBeforeAnyExternalSearchOrValidation() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("local-first", "库内优先测试", 2024);
        local.setTmdbId(null); // Missing external identity must not delay a ready library result.
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink manual = link("QUARK", "人工发布 4K", "https://pan.quark.cn/s/library-first");
        manual.setMovieId(local.getId()); manual.setSource("MANUAL"); manual.setCode("1234");
        ResourceLink magnet = link("P2P", "磁力版", "magnet:?xt=urn:btih:fixture");
        magnet.setMovieId(local.getId()); magnet.setType("MAGNET");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(manual, manual, magnet));
        String reply = service.buildSearchReply("库内优先测试", "web:201");
        assertTrue(reply.contains("资源库已有资源"));
        assertTrue(reply.contains(manual.getUrl())); assertTrue(reply.contains(magnet.getUrl()));
        assertTrue(reply.contains("提取码：1234")); assertTrue(reply.contains("搜索其他资源"));
        assertEquals(reply.indexOf(manual.getUrl()), reply.lastIndexOf(manual.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService,
                resourceDiscoveryService, discoveryResultService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void hidesEmojiOrMalformedPasscodesInQqRepliesWhileKeepingValidCodes() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("dirty-code-movie", "云初令", 2026);
        local.setTmdbId(null);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink dirty = link("QUARK", "云初令 4K", "https://pan.quark.cn/s/dirty-code-only");
        dirty.setMovieId(local.getId()); dirty.setSource("MANUAL"); dirty.setCode("🎉🎉🎉");
        ResourceLink valid = link("QUARK", "云初令 4K 备用", "https://pan.quark.cn/s/valid-code-only");
        valid.setMovieId(local.getId()); valid.setSource("MANUAL"); valid.setCode("6688");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(dirty, valid));

        String reply = service.buildSearchReply("云初令", "web:202");
        assertTrue(reply.contains("https://pan.quark.cn/s/dirty-code-only"));
        assertTrue(reply.contains("https://pan.quark.cn/s/valid-code-only"));
        assertFalse(reply.contains("🎉🎉🎉"));
        assertFalse(reply.contains("提取码：🎉"));
        assertTrue(reply.contains("提取码：6688"));
    }

    @Test
    void webLibraryHidesAccountTorrentLinksButKeepsMagnetsAndOwnArchives() {
        MovieMetadata local = movie("account-torrent-web", "种子入口测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink account = link("P2P", "需账号种子", "https://www.xn--wcv59z.com/dbt/BT1");
        account.setType("TORRENT"); account.setSource("GYING");
        ResourceLink magnet = link("P2P", "可用磁力", "magnet:?xt=urn:btih:" + "a".repeat(40));
        magnet.setType("MAGNET");
        ResourceLink archive = link("QUARK", "磁力种子不含视频", "https://pan.quark.cn/s/p2p-archive");
        archive.setType("TORRENT"); archive.setSource("GYING_P2P_ARCHIVE");
        List<ResourceLink> rows = List.of(account, magnet, archive);
        rows.forEach(link -> link.setMovieId(local.getId()));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(rows);
        String reply = service.buildSearchReply("种子入口测试", "web:account-torrent");
        assertTrue(reply.contains("资源库已有资源"));
        assertFalse(reply.contains(account.getUrl())); assertFalse(reply.contains(account.getName()));
        assertTrue(reply.contains(magnet.getUrl())); assertTrue(reply.contains(archive.getUrl()));
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(resourceLinkService).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("NOT REGEXP"));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("^https?://[^/]+/dbt(/|[?#]|$)"));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, panSouClient,
                quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void webLibraryDoesNotExposeUnapprovedDeletedInvalidUnsafeOrOtherMovieResources() {
        MovieMetadata local = movie("visible-only", "资源可见性测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        java.util.ArrayList<ResourceLink> links = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ResourceLink link = link("QUARK", "资源" + i, "https://pan.quark.cn/s/visibility-" + i);
            link.setMovieId(local.getId()); links.add(link);
        }
        links.get(1).setAuditStatus(0); links.get(2).setStatus("DELETED");
        links.get(3).setDeletedAt(java.time.LocalDateTime.now()); links.get(4).setLinkStatus("INVALID");
        links.get(5).setMovieId("different"); links.get(6).setUrl("javascript:alert(1)");
        links.get(7).setLinkStatus("SUSPECTED");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(links);
        String reply = service.buildSearchReply("资源可见性测试", "web:202");
        assertTrue(reply.contains(links.get(0).getUrl()));
        for (int i = 1; i < links.size(); i++) assertFalse(reply.contains(links.get(i).getUrl()));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, panSouClient);
    }

    @Test
    void webSameNamedLocalMoviesRequireConfirmationThenReturnLibraryResources() {
        MovieMetadata first = movie("same-2024", "同名影片测试", 2024);
        MovieMetadata second = movie("same-2025", "同名影片测试", 2025);
        ResourceLink firstLink = link("XUNLEI", "旧版", "https://pan.xunlei.com/s/old"); firstLink.setMovieId(first.getId());
        ResourceLink secondLink = link("QUARK", "新版", "https://pan.quark.cn/s/new"); secondLink.setMovieId(second.getId());
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(first, second));
        when(movieService.getById(second.getId())).thenReturn(second);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(firstLink, secondLink));
        String candidates = service.buildSearchReply("同名影片测试", "web:203");
        assertTrue(candidates.contains("请选择要搜索的影片"));
        assertFalse(candidates.contains(firstLink.getUrl())); assertFalse(candidates.contains(secondLink.getUrl()));
        String reply = service.buildSearchReply("2", "web:203");
        assertTrue(reply.contains(secondLink.getUrl())); assertFalse(reply.contains(firstLink.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService, resourceDiscoveryService, panSouClient);
    }

    @Test
    void webOnlySearchesExternalVersionsWhenExplicitlyRequestedAfterLibraryReply() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("explicit-more", "其他版本测试", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink manual = link("QUARK", "已有版本", "https://pan.quark.cn/s/explicit-more");
        manual.setMovieId(local.getId()); manual.setSource("MANUAL");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(manual));
        service.buildSearchReply("其他版本测试", "web:204");
        verify(resourceDiscoveryService, never()).enqueue(any());
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(9991L));
        ResourceDiscoveryRunResult found = new ResourceDiscoveryRunResult(); found.setDiscovered(1);
        when(resourceDiscoveryService.runTask(9991L)).thenReturn(found);
        var version = discovery(11991L, local.getId(), "QUARK", "其他版本测试 2024 新版", "https://pan.quark.cn/s/explicit-version-fixture");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(version));
        String reply = service.buildSearchReply("资源", "web:204");
        assertTrue(reply.contains(version.getTitle()), reply);
        verify(resourceDiscoveryService).enqueue(any());
    }

    private void assertNeutral(String reply) {
        assertFalse(reply.contains("转存") || reply.contains("账号") || reply.contains("账户")
                || reply.contains("AI辅助") || reply.contains("自有"), reply);
    }

    private String lastDiagnostic() {
        var logs = ArgumentCaptor.forClass(com.gying.movie.entity.QqBotSearchLog.class);
        verify(searchLogs, org.mockito.Mockito.atLeastOnce()).save(logs.capture());
        return java.util.Objects.toString(logs.getValue().getFailureReason(), "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"qq:reader", "web:reader"})
    void materialsUseNumberedChoicesAndSwitchCleanlyToMovies(String user) {
        var transfer = mock(MaterialTransferService.class);
        var materials = new MaterialSearchService(panSouClient, transfer);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "materials", materials);
        var hit = cloud("QUARK", "猎魔人全集.epub", "https://pan.quark.cn/s/fixture");
        hit.setSource("PANSOU");
        when(panSouClient.searchWithStatus(eq("猎魔人"), anySet(), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(hit), false));
        when(transfer.select(anyString(), any(), any()))
                .thenReturn(MaterialTransferService.Result.pending(MaterialTransferService.Status.WAITING));
        String reply = service.search("搜 电子书 猎魔人", user).text();
        assertTrue(reply.contains("请选择资源（") && reply.contains("1. 猎魔人全集.epub [夸克]"), reply);
        assertTrue(service.hasContinuation("1", user));
        assertFalse(service.hasContinuation("1", "someone-else"));
        assertTrue(service.hasContinuation("夸克", user));
        assertTrue(service.buildSearchReply("夸克", user).contains("1. 猎魔人全集.epub [夸克]"));
        assertTrue(service.buildSearchReply("2", user).contains("序号无效"));
        org.mockito.Mockito.verifyNoInteractions(transfer);
        assertTrue(service.buildSearchReply("1", user).contains("同一序号"));
        verify(transfer).select(anyString(), any(), any());
        service.buildSearchReply("搜 另一个片名", user);
        assertFalse(materials.hasChoices(user));
    }

    @Test
    void franchiseWithUndottedQueryKeepsBothLocalizedEditionsDespiteFullUpstreamList() {
        MovieMetadata exact = movie("short", "哈利·波特", 2026);
        exact.setTmdbType("tv");
        MovieMetadata series = movie("show", "哈利·波特与魔法石", 2026);
        series.setTmdbType("tv");
        MovieMetadata film = movie("film", "哈利·波特与魔法石", 2001);
        film.setTmdbType("movie");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(exact, film, series));
        var busy = java.util.stream.IntStream.range(0, 10).mapToObj(i -> new MovieSearchCandidate(
                null, "movie", "哈利·波特番外" + i, null, 2010+i, 200, "GYING", "mv", "g"+i, null)).toList();
        when(gyingSourceWorkflowService.suggestCandidates(anyString(), eq(10))).thenReturn(busy);
        String reply = service.buildSearchReply("搜 哈利波特", "franchise-reader");
        assertTrue(reply.contains("剧集 哈利·波特与魔法石 (2026)"), reply);
        assertTrue(reply.contains("电影 哈利·波特与魔法石 (2001)"), reply);
        assertEquals(10, reply.lines().filter(line -> line.matches("[0-9]+[.].*")).count());
        assertTrue(service.hasContinuation("1", "franchise-reader"));
        verify(resourceLinkService, never()).list(any(QueryWrapper.class));
    }

    private MovieMetadata movie(String id, String title, int year) {
        MovieMetadata movie = new MovieMetadata();
        movie.setId(id);
        movie.setTitleCn(title);
        movie.setYear(year);
        movie.setStatus("ACTIVE");
        movie.setTmdbId(2L);
        movie.setRegions(List.of("美国"));
        fixtureMovies.put(id, movie);
        return movie;
    }

    private DiscoveredResource cloud(String provider, String title, String url) {
        DiscoveredResource resource = new DiscoveredResource();
        resource.setProvider(provider);
        resource.setTitle(title);
        resource.setUrl(url);
        return resource;
    }

    private ResourceLink link(String provider, String name, String url) {
        ResourceLink link = new ResourceLink();
        link.setProvider(provider);
        link.setType("DISK");
        link.setName(name);
        link.setUrl(url);
        link.setStatus("ACTIVE");
        link.setLinkStatus("NORMAL");
        link.setAuditStatus(1);
        return link;
    }

    private ResourceDiscoveryResult discovery(
            long id,
            String movieId,
            String provider,
            String title,
            String url) {
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(id);
        discovery.setMovieId(movieId);
        discovery.setProvider(provider);
        discovery.setTitle(title);
        discovery.setOriginalUrl(url);
        discovery.setOriginalUrlHash("hash-" + id);
        discovery.setStatus("DISCOVERED");
        fixtureDiscoveries.put(id, discovery);
        return discovery;
    }

    private QuarkTransferRunResult successfulTransfer() {
        QuarkTransferRunResult result = new QuarkTransferRunResult();
        result.setSubmitted(1);
        return result;
    }

    private ResourceHubTask task(long id) {
        ResourceHubTask task = new ResourceHubTask();
        task.setId(id);
        return task;
    }

    private ResourceDiscoveryRunResult emptyDiscovery(long taskId) {
        ResourceDiscoveryRunResult result = new ResourceDiscoveryRunResult();
        result.setTaskId(taskId);
        result.setErrors(List.of());
        return result;
    }

    @Test
    void qqReleasedMovieReturnsAllApprovedLibraryDisksBeforeAnyExternalWork() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("88mD", "疯狂动物城", 2016);
        local.setTitleEn("Zootopia"); local.setResourceStatus("AVAILABLE");
        local.setReleaseDates("2016-03-04(中国大陆/美国)");
        local.setTmdbId(null);
        MovieMetadata sequel = movie("22B3", "疯狂动物城2", 2025);
        sequel.setSeriesName("疯狂动物城"); sequel.setAliases("疯狂动物城/Zootopia 2");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(sequel, local));
        ResourceLink quark = link("QUARK", "第一部 4K", "https://pan.quark.cn/s/library-regression");
        ResourceLink xunlei = link("XUNLEI", "第一部 1080P", "https://pan.xunlei.com/s/library-regression");
        ResourceLink baidu = link("BAIDU", "第一部原盘", "https://pan.baidu.com/s/library-regression");
        List<ResourceLink> links = List.of(quark, xunlei, baidu);
        links.forEach(link -> { link.setMovieId(local.getId()); link.setSource("ADMIN_MANUAL"); });
        baidu.setSource("USER");
        var baiduTransfers = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baiduTransfers);
        when(baiduTransfers.validateOwnedResource(baidu)).thenReturn(true);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(links);

        String reply = service.buildSearchReply("疯狂动物城", "qq:released-library");

        assertTrue(reply.contains("资源库已有资源"));
        links.forEach(link -> assertTrue(reply.contains(link.getUrl())));
        verify(baiduTransfers).validateOwnedResource(baidu);
        assertTrue(reply.contains("发送“资源”继续"));
        assertFalse(reply.contains("请选择资源"));
        org.mockito.Mockito.verifyNoInteractions(tmdbMetadataSyncService, gyingSourceWorkflowService,
                resourceDiscoveryService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService,
                resourceHubPublishService, quarkShareService);
    }

    @Test
    void qqReleasedLibraryOnlyDiscoversAlternativesAfterExplicitResourceContinuation() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("released-more", "疯狂动物城", 2016);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink manual = link("QUARK", "已有视频", "https://pan.quark.cn/s/existing-regression");
        manual.setMovieId(local.getId()); manual.setSource("ADMIN_MANUAL");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(manual));
        assertTrue(service.buildSearchReply("疯狂动物城", "qq:released-more").contains(manual.getUrl()));
        verify(resourceDiscoveryService, never()).enqueue(any());
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(9801L));
        ResourceDiscoveryRunResult result = emptyDiscovery(9801L); result.setDiscovered(1);
        when(resourceDiscoveryService.runTask(9801L)).thenReturn(result);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(discovery(
                9802L, local.getId(), "QUARK", "疯狂动物城 2016 其他版本", "https://pan.quark.cn/s/alternative-regression")));

        String reply = service.buildSearchReply("资源", "qq:released-more");

        assertTrue(reply.contains("请选择资源")); assertTrue(reply.contains("其他版本"));
        assertFalse(reply.contains("资源库已有资源（优先展示"));
        verify(resourceDiscoveryService).enqueue(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void emptyTransferDestinationIsNotMisreportedAsAnEmptyOriginalShareOrPublishedAgain() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("empty-destination", "目标目录测试", 2016);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(9811L));
        ResourceDiscoveryRunResult found = emptyDiscovery(9811L); found.setDiscovered(1);
        when(resourceDiscoveryService.runTask(9811L)).thenReturn(found);
        ResourceDiscoveryResult choice = discovery(9812L, local.getId(), "QUARK", "目标目录测试 4K", "https://pan.quark.cn/s/empty-target");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(choice));
        when(discoveryResultService.getById(choice.getId())).thenReturn(choice);
        QuarkTransferTask transfer = new QuarkTransferTask();
        transfer.setId(9813L); transfer.setStatus("PENDING");
        transfer.setSavedPath("/GYing QQ Temp/quark-9813");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(quarkTransferTaskService.getById(transfer.getId())).thenReturn(transfer);
        when(quarkTransferRunnerService.submitOne(transfer.getId())).thenAnswer(invocation -> {
            String error = "Saved Quark folder has no transferred media files: /GYing QQ Temp/quark-9813";
            transfer.setStatus("FAILED"); transfer.setLastError(error);
            QuarkTransferRunResult failed = new QuarkTransferRunResult();
            failed.setFailed(1); failed.setErrors(List.of("task 9813 share: " + error));
            return failed;
        });
        service.buildSearchReply("目标目录测试", "qq:empty-destination");
        String reply = service.buildSearchReply("1", "qq:empty-destination");
        assertTrue(reply.contains("https://pan.quark.cn/s/") || reply.contains("暂未找到可用链接"), reply); assertNeutral(reply);
        assertFalse(reply.contains("分享内没有视频文件"));
        assertFalse(reply.contains("Saved Quark")); assertFalse(reply.contains("/GYing QQ Temp"));
        assertFalse(reply.contains("已转存到"));
        assertTrue(reply.contains(choice.getOriginalUrl()), reply);
        ArgumentCaptor<com.gying.movie.entity.QqBotSearchLog> events = ArgumentCaptor.forClass(com.gying.movie.entity.QqBotSearchLog.class);
        verify(searchLogs, org.mockito.Mockito.atLeastOnce()).save(events.capture());
        assertTrue(events.getAllValues().stream().anyMatch(event -> event.getFailureReason() != null
                && event.getFailureReason().contains("Saved Quark folder has no transferred media files")));
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, resourceHubPublishService);
    }

    @Test
    void transferErrorsSeparateDestinationSourceAndUnresolvedMovieScopeWithoutLeakingDetails() {
        for (String prefix : List.of("", "任务说明".repeat(60))) {
            String destination = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "Saved Quark folder has no transferred media files: /private/path");
            assertTrue(destination.contains("本次未转入视频"));
            assertFalse(destination.contains("/private"));
            String scope = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "Quark source target movie directory could not be identified");
            assertTrue(scope.contains("未能确认目标影片子目录"));
            assertFalse(scope.contains("分享内没有视频文件"));
        }
        String actualEmptySource = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "Quark source has no video files");
        assertTrue(actualEmptySource.contains("原分享目录未检测到"));
        Boolean unavailableIsInvalid = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "isInvalidShareError", "quark-auto-save share detail request failed");
        assertFalse(unavailableIsInvalid);
        String unknown = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "provider failure: /private/path secret=not-for-qq");
        assertFalse(unknown.contains("private")); assertFalse(unknown.contains("secret"));
    }
    @Test
    void shareDirectoryErrorsPreferConcreteCausesOverTheFailedOperation() {
        for (String prefix : List.of("task 2130: read Quark share directory failed: ", "任务说明".repeat(60))) {
            String cancelled = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "好友已取消了分享");
            assertEquals("该分享已失效，不可访问", cancelled);
            String login = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "登录已失效");
            assertTrue(login.contains("重新登录"));
            assertFalse(login.contains("暂时无法读取分享目录"));
            String violation = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "文件违规");
            assertTrue(violation.contains("违规"));
            String passcode = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", prefix + "需要提取码");
            assertTrue(passcode.contains("提取码"));
        }
        String unknown = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "task 2130: read Quark share directory failed");
        assertTrue(unknown.contains("读取原分享目录"));
        assertTrue(unknown.contains("read Quark share directory failed"));
        assertTrue(unknown.contains("稍后重试"));
        assertFalse(unknown.contains("具体原因尚未确认"));
        Boolean invalid = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "isInvalidShareError", "read Quark share directory failed: 好友已取消了分享");
        assertTrue(invalid);
    }

    @Test
    void aLegacyFailedStatelessQuarkTaskGetsAFreshTemporaryTaskWithoutChangingItsHistory() {
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        when(config.getConfigValue(eq(QqTransferCleanupSettings.KEY_QUARK_ROOT), any())).thenReturn("/GYing QQ Temp");
        var cleanup = new QqTransferCleanupService(new QqTransferCleanupSettings(config),
                mock(com.gying.movie.service.IQqTransferCleanupJobService.class), quarkTransferTaskService,
                xunleiTransferTaskService, discoveryResultService, resourceLinkService,
                mock(com.gying.movie.client.QuarkAutoSaveClient.class), mock(com.gying.movie.client.XunleiClient.class));
        var withCleanup = qqServiceWithCleanup(cleanup);
        var source = discovery(23101L, "VPL8", "QUARK", "单身即地狱（5季合）4K", "https://pan.quark.cn/s/legacy-fixture");
        var historical = new QuarkTransferTask();
        historical.setId(23102L);
        historical.setDiscoveryResultId(source.getId());
        historical.setMovieId(source.getMovieId());
        historical.setStatus("FAILED");
        historical.setSavedPath("/GYing QQ Temp/quark-23102");
        historical.setRequestPayload(QqTransferMarker.payload(historical.getSavedPath()));
        historical.setLastError("previous source directory failure");
        String previousPayload = historical.getRequestPayload();
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(historical);
        when(quarkTransferTaskService.save(any(QuarkTransferTask.class))).thenAnswer(call -> {
            ((QuarkTransferTask) call.getArgument(0)).setId(23103L);
            return true;
        });
        when(quarkTransferTaskService.updateById(any(QuarkTransferTask.class))).thenReturn(true);

        QuarkTransferTask fresh = org.springframework.test.util.ReflectionTestUtils.invokeMethod(withCleanup,
                "findOrCreateQqQuarkTask", source);

        org.junit.jupiter.api.Assertions.assertNotSame(historical, fresh);
        assertEquals(23103L, fresh.getId());
        assertEquals("PENDING", fresh.getStatus());
        assertEquals(source.getId(), fresh.getDiscoveryResultId());
        assertEquals(source.getOriginalUrl(), fresh.getOriginalUrl());
        assertEquals("/GYing QQ Temp/quark-23103", QqTransferMarker.targetPath(fresh.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(fresh.getRequestPayload()));
        assertEquals(null, QqTransferMarker.quarkAccountId(fresh.getRequestPayload()));
        assertEquals("FAILED", historical.getStatus());
        assertEquals("/GYing QQ Temp/quark-23102", historical.getSavedPath());
        assertEquals(previousPayload, historical.getRequestPayload());
        assertEquals("previous source directory failure", historical.getLastError());
        verify(quarkTransferTaskService, never()).updateById(historical);
        verify(resourceDiscoveryService, never()).ensureTransferTask(source.getId());
        verify(quarkTransferTaskService).save(fresh);
        verify(quarkTransferTaskService).updateById(fresh);
    }

    @Test
    void aFailedNewProtocolQuarkTaskKeepsItsIdAndMarkerForAccountBoundRetry() {
        var cleanup = mock(QqTransferCleanupService.class);
        var withCleanup = qqServiceWithCleanup(cleanup);
        var source = discovery(23201L, "VPL8", "QUARK", "单身即地狱（5季合）4K", "https://pan.quark.cn/s/retry-fixture");
        var pendingRetry = new QuarkTransferTask();
        pendingRetry.setId(23202L);
        pendingRetry.setDiscoveryResultId(source.getId());
        pendingRetry.setMovieId(source.getMovieId());
        pendingRetry.setOriginalUrl(source.getOriginalUrl());
        pendingRetry.setStatus("FAILED");
        pendingRetry.setSavedPath("/GYing QQ Temp/quark-23202");
        pendingRetry.setRequestPayload(QqTransferMarker.quarkPayload(pendingRetry.getSavedPath()));
        String marker = pendingRetry.getRequestPayload();
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(pendingRetry);

        QuarkTransferTask selected = org.springframework.test.util.ReflectionTestUtils.invokeMethod(withCleanup,
                "findOrCreateQqQuarkTask", source);

        org.junit.jupiter.api.Assertions.assertSame(pendingRetry, selected);
        assertEquals(marker, selected.getRequestPayload());
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(selected.getRequestPayload()));
        verify(quarkTransferTaskService, never()).save(any(QuarkTransferTask.class));
        verify(cleanup).isQuarkTaskExpiredOrCleaned(pendingRetry.getId());
        org.mockito.Mockito.verifyNoMoreInteractions(cleanup);
    }

    private QqBotServiceImpl qqServiceWithCleanup(QqTransferCleanupService cleanup) {
        var configured = new QqBotServiceImpl(qqBotProperties, resourceHubProperties, napCatClient, panSouClient,
                mock(QqOfficialBotClient.class), movieService, resourceLinkService, resourceDiscoveryService,
                discoveryResultService, quarkShareService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService, tmdbMetadataSyncService,
                mock(IQqBotSearchLogService.class), gyingSourceWorkflowService, cleanup, rateLimiter);
        enableGuangya(configured);
        return configured;
    }

    private void enableGuangya(QqBotServiceImpl target) {
        var properties = new com.gying.movie.config.GuangyaProperties();
        properties.setEnabled(true);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "guangya", properties);
    }

    @Test
    void pausedGuangyaFilterRejectsOldSelections() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "guangya", new com.gying.movie.config.GuangyaProperties());
        assertTrue(service.buildSearchReply("光鸭网盘", "qq:user").contains("暂停"));
        org.mockito.Mockito.verifyNoInteractions(panSouClient);
    }

    @Test
    void qqReportsTheActualSourceOwnerRestrictionWithoutCallingAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(client));
        String diagnostic = "task 2130: read Quark share directory failed: 分享者用户封禁链接查看受限; upstream code 500";

        String reply = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", diagnostic);

        assertTrue(reply.contains("原分享者账号或分享链接被平台限制访问"));
        assertTrue(reply.contains("分享者用户封禁链接查看受限"));
        assertTrue(reply.contains("500"));
        assertFalse(reply.contains("当前转存账号的登录"));
        assertFalse(reply.contains("具体原因尚未确认"));
        assertFalse(reply.contains("AI辅助判断"));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void qqExplainsTwoExpiredQuarkSessionsWithoutCallingAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(client));

        String reply = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", "QUARK_PRIMARY_AND_BACKUP_LOGIN_EXPIRED: 主账号和备用账号登录均已失效，请管理员重新登录");

        assertTrue(reply.contains("主夸克账号和备用夸克账号的登录均已失效"));
        assertTrue(reply.contains("重新登录这两个账号"));
        assertFalse(reply.contains("原分享已失效"));
        assertFalse(reply.contains("AI辅助判断"));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void qqMarksAnEvidenceGroundedAmbiguousDiagnosisAsAiAssistedAndSanitizesItsInput() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(new TransferFailureDiagnosisClient.Result(
                TransferFailureDiagnosisClient.Status.ACCEPTED, "LOGIN_EXPIRED", "session as inactive"));
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(client));
        String diagnostic = "read Quark share directory failed: directory response rejected the session as inactive; upstream code 500\n"
                + "Cookie: " + "__uid" + "=fixture-session; credential=private-session\n"
                + "Authorization: Bearer private-auth\n"
                + "sourceUrl=https://pan.quark.cn/s/private-share?pwd=private-code\n"
                + "savedPath=/GYing QQ Temp/private-folder\n"
                + "nickname=private-person";

        String reply = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", diagnostic);

        assertTrue(reply.contains("读取原分享目录"));
        assertTrue(reply.contains("directory response rejected the session as inactive"));
        assertTrue(reply.contains("500"));
        assertTrue(reply.contains("AI辅助判断：可能是"));
        ArgumentCaptor<TransferFailureDiagnosisClient.Evidence> request = ArgumentCaptor.forClass(TransferFailureDiagnosisClient.Evidence.class);
        verify(client, times(1)).diagnose(request.capture());
        assertEquals("QUARK", request.getValue().provider());
        assertEquals("SOURCE_DIRECTORY", request.getValue().stage());
        String sent = String.join("\n", request.getValue().upstreamMessages());
        for (String secret : List.of("private-session", "fixture-session", "private-auth", "private-share", "private-code", "private-folder", "private-person")) {
            assertFalse(sent.contains(secret), secret);
            assertFalse(reply.contains(secret), secret);
        }
    }

    @Test
    void qqRejectsFabricatedOrSemanticallyUnsupportedAiQuotesWhileKeepingTheKnownFailure() {
        String fact = "provider returned an unspecified directory failure";
        for (String quote : List.of("cookie expired", fact)) {
            var client = mock(TransferFailureDiagnosisClient.class);
            when(client.diagnose(any())).thenReturn(new TransferFailureDiagnosisClient.Result(
                    TransferFailureDiagnosisClient.Status.ACCEPTED, "LOGIN_EXPIRED", quote));
            service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(client));

            String reply = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "userFacingTransferError", "QUARK", "read Quark share directory failed: " + fact + "; upstream code 500");

            assertTrue(reply.contains("读取原分享目录"));
            assertTrue(reply.contains(fact));
            assertTrue(reply.contains("500"));
            assertFalse(reply.contains("AI辅助判断：可能是"));
            assertFalse(reply.contains("登录会话已失效"));
            verify(client, times(1)).diagnose(any());
        }
    }

    @Test
    void qqKeepsTheKnownStageAndProviderMessageWhenAiTimesOut() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(
                TransferFailureDiagnosisClient.Status.TIMED_OUT));
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(client));

        String reply = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", "read Quark share directory failed: upstream directory response incomplete; upstream code 500");

        assertTrue(reply.contains("读取原分享目录"));
        assertTrue(reply.contains("upstream directory response incomplete"));
        assertTrue(reply.contains("500"));
        assertTrue(reply.contains("AI辅助诊断超时"));
        assertFalse(reply.contains("具体原因尚未确认"));
        verify(client, times(1)).diagnose(any());
    }

    @Test
    void qqGenuineSamePrimaryTitlesStillRequireYearConfirmation() {
        MovieMetadata first = movie("same-2024", "同名影片测试", 2024);
        MovieMetadata second = movie("same-2025", "同名影片测试", 2025);
        ResourceLink firstLink = link("XUNLEI", "旧版", "https://pan.xunlei.com/s/old"); firstLink.setMovieId(first.getId());
        ResourceLink secondLink = link("QUARK", "新版", "https://pan.quark.cn/s/new"); secondLink.setMovieId(second.getId());
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(first, second));
        when(movieService.getById(second.getId())).thenReturn(second);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(firstLink, secondLink));
        String candidates = service.buildSearchReply("同名影片测试", "qq:203");
        assertTrue(candidates.contains("请选择要搜索的影片"));
        assertFalse(candidates.contains(firstLink.getUrl())); assertFalse(candidates.contains(secondLink.getUrl()));
        String reply = service.buildSearchReply("2", "qq:203");
        assertTrue(reply.contains(secondLink.getUrl())); assertFalse(reply.contains(firstLink.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService, resourceDiscoveryService, panSouClient);
    }

    @Test
    void qqLibraryCanStillResolveAnUnambiguousAliasWithoutAPrimaryTitleHit() {
        MovieMetadata local = movie("zootopia-alias", "疯狂动物城", 2016);
        local.setAliases("动物乌托邦/优兽大都会");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink manual = link("QUARK", "第一部", "https://pan.quark.cn/s/alias-fixture");
        manual.setMovieId(local.getId()); manual.setSource("ADMIN_MANUAL");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(manual));
        String reply = service.buildSearchReply("动物乌托邦", "qq:alias-priority");
        assertTrue(reply.contains("资源库已有资源")); assertTrue(reply.contains(manual.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, tmdbMetadataSyncService);
    }

    @Test
    void qqShortFilmTitleBeforeSubtitleUsesExistingResourcesWithoutSearchingUpstreams() {
        MovieMetadata avengers = movie("m3vj", "复仇者联盟2：奥创纪元", 2015);
        avengers.setAliases("复仇者联盟2：奥创纪元/The Avengers 2"); avengers.setSeriesName("复仇者联盟");
        MovieMetadata sequel = movie("avengers-3", "复仇者联盟3：无限战争", 2018); sequel.setSeriesName("复仇者联盟");
        MovieMetadata unrelated = movie("tokyo", "东京复仇者", 2021);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(unrelated, sequel, avengers));
        ResourceLink resource = link("QUARK", "奥创纪元", "https://pan.quark.cn/s/avengers-two");
        resource.setMovieId(avengers.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(resource));

        String reply = service.buildSearchReply("复仇者联盟2", "qq:avengers-short");

        assertTrue(reply.contains("资源库已有资源")); assertTrue(reply.contains(resource.getUrl()));
        assertTrue(reply.contains("复仇者联盟2：奥创纪元")); assertFalse(reply.contains("东京复仇者"));
        assertFalse(reply.contains("请选择要搜索的影片"));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService,
                resourceDiscoveryService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqFranchiseStemExpandsLocalSubtitleMatchWithAllRelatedSeriesCandidates() {
        MovieMetadata localMovie = movie("lotr-film", "指环王：护戒使者", 2001);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(localMovie));
        ResourceLink localResource = link("QUARK", "护戒使者", "https://pan.quark.cn/s/lotr-fellowship");
        localResource.setMovieId(localMovie.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(localResource));

        MovieSearchCandidate series = new MovieSearchCandidate(
                1001L, "tv", "指环王：力量之戒", "The Lord of the Rings: The Rings of Power", 2022, 160);
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("指环王", 10)).thenReturn(List.of(series));
        when(gyingSourceWorkflowService.suggestCandidates("指环王", 10)).thenReturn(List.of());
        when(gyingSourceWorkflowService.suggestCandidates("指环王：力量之戒", 10)).thenReturn(List.of(
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第一季", null, 2022, 160,
                        "GYING", "tv", "lotr-s1", null),
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第二季", null, 2024, 155,
                        "GYING", "tv", "lotr-s2", null),
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第三季", null, 2026, 150,
                        "GYING", "tv", "lotr-s3", null)));

        String reply = service.buildSearchReply("指环王", "qq:lotr-franchise");

        assertTrue(reply.contains("检索到多个相关影片，请先选择"));
        assertTrue(reply.contains("指环王：护戒使者"));
        assertTrue(reply.contains("指环王：力量之戒 第一季 (2022)"));
        assertTrue(reply.contains("指环王：力量之戒 第二季 (2024)"));
        assertTrue(reply.contains("指环王：力量之戒 第三季 (2026)"));
        assertFalse(reply.contains(localResource.getUrl()));
        verify(tmdbMetadataSyncService).searchCandidatesByKeyword("指环王", 10);
        verify(gyingSourceWorkflowService).suggestCandidates("指环王：力量之戒", 10);
    }

    @Test
    void qqFranchiseStemExpandsSeriesCandidatesWithoutLocalLibraryMatch() {
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of());

        MovieSearchCandidate series = new MovieSearchCandidate(
                1001L, "tv", "指环王：力量之戒", "The Lord of the Rings: The Rings of Power", 2022, 160);
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("指环王", 10)).thenReturn(List.of(series));
        when(gyingSourceWorkflowService.suggestCandidates("指环王", 10)).thenReturn(List.of());
        when(gyingSourceWorkflowService.suggestCandidates("指环王：力量之戒", 10)).thenReturn(List.of(
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第一季", null, 2022, 160,
                        "GYING", "tv", "lotr-s1", null),
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第二季", null, 2024, 155,
                        "GYING", "tv", "lotr-s2", null),
                new MovieSearchCandidate(null, "tv", "指环王：力量之戒 第三季", null, 2026, 150,
                        "GYING", "tv", "lotr-s3", null)));

        String reply = service.buildSearchReply("指环王", "qq:lotr-franchise-no-library");

        assertTrue(reply.contains("请选择要搜索的影片："), reply);
        assertTrue(reply.contains("指环王：力量之戒 第一季 (2022)"));
        assertTrue(reply.contains("指环王：力量之戒 第二季 (2024)"));
        assertTrue(reply.contains("指环王：力量之戒 第三季 (2026)"));
        verify(tmdbMetadataSyncService).searchCandidatesByKeyword("指环王", 10);
        verify(gyingSourceWorkflowService).suggestCandidates("指环王：力量之戒", 10);
    }

    @Test
    void qqSubtitleStemKeepsSequelDigitsAndDoesNotUseSharedSeriesOrSubstrings() {
        MovieMetadata twenty = movie("avengers-twenty", "复仇者联盟20：未来篇", 2030);
        twenty.setSeriesName("复仇者联盟");
        MovieMetadata three = movie("avengers-three", "复仇者联盟3：无限战争", 2018);
        three.setSeriesName("复仇者联盟");
        for (MovieMetadata candidate : List.of(twenty, three)) {
            Boolean match = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                    "isSubtitleStemMatch", candidate, "复仇者联盟2");
            assertFalse(match);
        }
        MovieMetadata two = movie("avengers-two", "复仇者联盟2:奥创纪元", 2015);
        Boolean exactStem = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "isSubtitleStemMatch", two, "复仇者联盟2");
        assertTrue(exactStem);
        Boolean sharedPrefix = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "isSubtitleStemMatch", two, "复仇者联盟");
        assertFalse(sharedPrefix);
    }

    @Test
    void qqShortSubtitleTitleWithMultipleYearsRequiresOnlyLocalConfirmation() {
        MovieMetadata original = movie("subtitle-2024", "重生2：归来", 2024);
        MovieMetadata remake = movie("subtitle-2025", "重生2：归来", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(original, remake));
        ResourceLink resource = link("QUARK", "旧版", "https://pan.quark.cn/s/subtitle-original");
        resource.setMovieId(original.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(resource));

        String reply = service.buildSearchReply("重生2", "qq:subtitle-ambiguity");

        assertTrue(reply.contains("请先确认年份或类型")); assertTrue(reply.contains("2024")); assertTrue(reply.contains("2025"));
        assertFalse(reply.contains(resource.getUrl()));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService,
                resourceDiscoveryService, panSouClient);
    }

    @Test
    void qqCredibleShortSubtitleTitleWithoutResourcesConfirmsLocallyBeforeUpstreamWork() {
        MovieMetadata avengers = movie("m3vj", "复仇者联盟2：奥创纪元", 2015);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(avengers));

        String reply = service.buildSearchReply("复仇者联盟2", "qq:subtitle-no-resource");

        assertTrue(reply.contains("请先确认影片")); assertTrue(reply.contains("复仇者联盟2：奥创纪元"));
        assertTrue(reply.contains("2015"));
        org.mockito.Mockito.verifyNoInteractions(gyingSourceWorkflowService, tmdbMetadataSyncService,
                resourceDiscoveryService, panSouClient, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test void libraryReplySeparatesVideoDisksMagnetsAndTorrentArchives() {
        MovieMetadata local = movie("mixed-links", "分类资源影片", 2024);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        ResourceLink disk = link("QUARK", "正片", "https://pan.quark.cn/s/video");
        ResourceLink magnet = link(null, "原始磁力", "magnet:?xt=urn:btih:fixture");
        ResourceLink torrent = link("XUNLEI", "种子归档", "https://pan.xunlei.com/s/torrent");
        disk.setType("DISK"); magnet.setType("MAGNET"); torrent.setType("TORRENT");
        for (ResourceLink link : List.of(disk, magnet, torrent)) link.setMovieId(local.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(torrent, magnet, disk));
        String reply = service.buildSearchReply("分类资源影片", "web:mixed-links");
        assertTrue(reply.contains("网盘资源："));
        assertTrue(reply.contains("磁力资源："));
        assertTrue(reply.contains("种子资源（仅种子/磁力文件，不含视频）："));
        assertTrue(reply.indexOf(disk.getUrl()) < reply.indexOf("磁力资源："));
        assertTrue(reply.indexOf(magnet.getUrl()) > reply.indexOf("磁力资源："));
        assertTrue(reply.indexOf(torrent.getUrl()) > reply.indexOf("种子资源（"));
        assertFalse(reply.contains("原始磁力 [网盘]"));
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, tmdbMetadataSyncService, panSouClient);
    }


    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void baiduFilterOnlyListsCandidatesUntilASingleResourceIsSelected(boolean cleanupEnabled) {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("baidu-filter", "百度筛选测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local));
        when(movieService.getById(local.getId())).thenReturn(local);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(11001L));
        ResourceDiscoveryRunResult found = emptyDiscovery(11001L); found.setDiscovered(1);
        when(resourceDiscoveryService.runTask(11001L)).thenReturn(found);
        ResourceDiscoveryResult original = discovery(11002L, local.getId(), "BAIDU", "百度筛选测试 4K", "https://pan.baidu.com/s/1SourceCase");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(original));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        when(baidu.automaticCleanupEnabled()).thenReturn(cleanupEnabled);
        ResourceLink owned = link("BAIDU", original.getTitle(), "https://pan.baidu.com/s/1OwnCase?pwd=abcd");
        owned.setSource("BAIDU_TEMP");
        when(baidu.select(original.getId(), "web:baidu-filter")).thenReturn(
                new BaiduTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 11003L, java.time.LocalDateTime.of(2026, 11, 9, 21, 10)));
        String initial = service.buildSearchReply(local.getTitleCn(), "web:baidu-filter");
        String filtered = service.buildSearchReply("百度", "web:baidu-filter");
        assertTrue(initial.contains(original.getTitle())); assertTrue(filtered.contains(original.getTitle()));
        assertFalse(filtered.contains(original.getOriginalUrl()));
        verify(baidu, never()).select(any(), anyString());
        String selected = service.buildSearchReply("1", "web:baidu-filter");
        assertTrue(selected.contains(owned.getUrl())); assertNeutral(selected);
        assertFalse(selected.contains("自动清理"));
        verify(baidu).select(original.getId(), "web:baidu-filter");
        verify(resourceHubPublishService, never()).publishDiscovery(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test void waitingBaiduSelectionKeepsTheSameCandidateAndDoesNotReturnTheThirdPartySource() {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("baidu-wait", "百度等待测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local)); when(movieService.getById(local.getId())).thenReturn(local);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(11011L));
        ResourceDiscoveryRunResult found = emptyDiscovery(11011L); found.setDiscovered(1); when(resourceDiscoveryService.runTask(11011L)).thenReturn(found);
        ResourceDiscoveryResult original = discovery(11012L, local.getId(), "BAIDU", "百度等待测试 1080P", "https://pan.baidu.com/s/1waitingSource");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(original));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        when(baidu.select(original.getId(), "qq:baidu-wait")).thenReturn(
                new BaiduTemporaryTransferService.SelectionResult(null, "WAITING_SHARE", 11013L, null));
        service.buildSearchReply(local.getTitleCn(), "qq:baidu-wait");
        String reply = service.buildSearchReply("1", "qq:baidu-wait");
        assertTrue(reply.contains(original.getOriginalUrl()), reply); assertNeutral(reply);
        assertTrue(lastDiagnostic().contains("WAITING_SHARE"));
        verify(baidu).select(original.getId(), "qq:baidu-wait");
        verify(resourceHubPublishService, never()).publishDiscovery(any());
    }

    @ParameterizedTest
    @CsvSource({
            "SOURCE_FORMAT_INVALID,格式不正确",
            "CHALLENGE_REQUIRED,百度官方页面",
            "BAIDU_TRANSFER_UNCONFIRMED,百度转存已提交但尚未确认完成",
            "TEMPORARY_TASK_FAILED,任务创建失败",
            "HTTP_REJECTED,网盘提示",
            "NETWORK_UNAVAILABLE,网络连接异常",
            "LOGIN_REQUIRED,登录已失效",
            "BAIDU_" + "HTTP_400_ACCOUNT_INFO_ERRNO_2,验证转存账号",
            "BAIDU_API_2_SOURCE_DIRECTORY,读取原分享目录",
            "BAIDU_" + "HTTP_429_SOURCE_DIRECTORY_ERRNO_2,请求频率"
    })
    void baiduSelectionFailuresExplainTheCauseAndKeepTheCandidateWithoutPublishing(String status, String expected) {
        resourceHubProperties.setEnabled(true);
        MovieMetadata local = movie("baidu-failure", "百度失败提示测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local)); when(movieService.getById(local.getId())).thenReturn(local);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(11021L));
        ResourceDiscoveryRunResult found = emptyDiscovery(11021L); found.setDiscovered(1); when(resourceDiscoveryService.runTask(11021L)).thenReturn(found);
        ResourceDiscoveryResult original = discovery(11022L, local.getId(), "BAIDU", "百度失败提示测试 1080P", "https://pan.baidu.com/s/1failedSource");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(original));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        when(baidu.select(original.getId(), "qq:baidu-failure")).thenReturn(new BaiduTemporaryTransferService.SelectionResult(null, status, null, null));
        service.buildSearchReply(local.getTitleCn(), "qq:baidu-failure");
        String reply = service.buildSearchReply("1", "qq:baidu-failure");
        assertTrue(reply.contains(original.getOriginalUrl()), reply); assertNeutral(reply);
        assertTrue(lastDiagnostic().contains(status), lastDiagnostic());
        verify(baidu).select(original.getId(), "qq:baidu-failure");
        verify(resourceHubPublishService, never()).publishDiscovery(any());
    }

    @Test void normalLibraryBaiduRequiresCurrentValidationAndNeverTrustsPublishedSourceOnFailure() {
        MovieMetadata local = movie("baidu-library", "百度本库测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local)); when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink stored = link("BAIDU", "百度本库测试 全季", "https://pan.baidu.com/s/1LibraryCase");
        stored.setId(11101L); stored.setMovieId(local.getId()); stored.setSource("GYING_PUBLISHED");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(stored));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        when(baidu.validateOwnedResource(stored)).thenReturn(true);
        assertTrue(service.buildSearchReply(local.getTitleCn(), "web:baidu-library").contains(stored.getUrl()));
        when(baidu.validateOwnedResource(stored)).thenThrow(new IllegalStateException("NETWORK_UNAVAILABLE"));
        assertFalse(service.buildSearchReply(local.getTitleCn(), "web:baidu-library").contains(stored.getUrl()));
        verify(panSouClient, never()).checkLink(stored.getUrl());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test void baiduShareShortCodeCaseIsPreservedWhenDeduplicating() {
        String first = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "resourceIdentity", "BAIDU", "https://pan.baidu.com/s/1AbC");
        String second = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "resourceIdentity", "BAIDU", "https://pan.baidu.com/s/1abc");
        assertFalse(first.equals(second));
    }

    @Test void temporaryBaiduLinksCannotEnterTheFormalLibraryOrOwnedCandidateList() {
        MovieMetadata local = movie("baidu-hidden", "百度临时隔离测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(local)); when(movieService.getById(local.getId())).thenReturn(local);
        ResourceLink temporary = link("BAIDU", local.getTitleCn(), "https://pan.baidu.com/s/1TempHidden");
        temporary.setId(11201L); temporary.setMovieId(local.getId()); temporary.setSource("BAIDU_TEMP");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(temporary));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        assertFalse(service.buildSearchReply(local.getTitleCn(), "web:baidu-hidden").contains(temporary.getUrl()));
        verify(baidu, never()).validateOwnedResource(any());
    }


    @Test
    void qqSkipsWrongYearCachedSequelsBeforeResourceSelection() {
        var first = reportedFirstSeason();
        var valid = discovery(11711L, first.getId(), "QUARK", "唐朝诡事录 (2022) 全36集", "https://pan.quark.cn/s/valid-first");
        var sequel = discovery(11709L, first.getId(), "QUARK", "唐朝诡事录之长安 (2025) 完结", "https://pan.quark.cn/s/wrong-year");
        var twoSeasons = discovery(11710L, first.getId(), "QUARK", "唐朝诡事录之长安 (2025) 全40集 两季", "https://pan.quark.cn/s/ambiguous-two");
        sequel.setStatus("FAILED");
        twoSeasons.setStatus("FAILED");
        arrangeReportedSeasonSearch(first, List.of(sequel, twoSeasons, valid));
        var collectionClient = mock(com.gying.movie.client.QuarkAutoSaveClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quarkCollectionClient", collectionClient);

        String reply = service.buildSearchReply("唐朝诡事录", "qq:season-year-candidates");

        assertTrue(reply.contains(valid.getTitle()), reply);
        assertFalse(reply.contains(sequel.getTitle()), reply);
        assertFalse(reply.contains(twoSeasons.getTitle()), reply);
        assertTrue(reply.contains("与目标年份或季数不一致"), reply); assertNeutral(reply);
        assertFalse(reply.contains("AI辅助"), reply);
        org.mockito.Mockito.verifyNoInteractions(collectionClient, quarkTransferRunnerService, xunleiTransferRunnerService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void qqSkipsARecentlyRediscoveredShareWhoseExactUrlWasConfirmedExpired() {
        var first = reportedFirstSeason();
        String url = "https://pan.quark.cn/s/repeated-expired-source";
        var rediscovered = discovery(11741L, first.getId(), "QUARK", "唐朝诡事录 (2022) 4K", url);
        var expired = discovery(11742L, first.getId(), "QUARK", rediscovered.getTitle(), url);
        expired.setStatus("FAILED");
        expired.setFailureReason("read Quark share directory failed: 分享地址已失效");
        arrangeReportedSeasonSearch(first, List.of(rediscovered, expired));

        String reply = service.buildSearchReply(first.getTitleCn(), "qq:expired-source-history");

        assertFalse(reply.contains(rediscovered.getTitle() + " [夸克]"), reply);
        assertFalse(reply.contains(url), reply);
        assertNeutral(reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FULL", "NARROWED", "REJECTED"})
    void qqOffersNewPartCollectionsOnlyAfterTheWholeOriginalShareIsVerified(String proof) {
        var first = reportedFirstSeason();
        var collection = discovery(11707L, first.getId(), "QUARK", "唐朝诡事录之长安 全三部 (2025)", "https://pan.quark.cn/s/three-part-proof");
        collection.setStatus("FAILED");
        collection.setFailureReason("Quark first-season source year does not match the target");
        var ordinary = discovery(11711L, first.getId(), "QUARK", "唐朝诡事录 (2022) 普通版本", "https://pan.quark.cn/s/ordinary-first");
        arrangeReportedSeasonSearch(first, List.of(collection, ordinary));
        var client = mock(com.gying.movie.client.QuarkAutoSaveClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quarkCollectionClient", client);
        when(client.forQqTransfer(any())).thenReturn(client);
        var pending = when(client.resolveSeasonShareUrl(collection.getOriginalUrl(), 1, collection.getTitle(),
                first.getSeriesName(), first.getTitleCn(), first.getTitleEn(), first.getAliases(), first.getYear()));
        if ("REJECTED".equals(proof)) pending.thenThrow(new IllegalStateException(
                "Quark source has no verified direct video scope for requested season in series collection"));
        else pending.thenReturn(collection.getOriginalUrl() + ("NARROWED".equals(proof) ? "#/list/share/one-part" : ""));

        String reply = service.buildSearchReply("唐朝诡事录", "qq:part-scope-" + proof);

        assertTrue(reply.contains(ordinary.getTitle()), reply);
        assertEquals("FULL".equals(proof), reply.contains(collection.getTitle()), reply);
        if (!"FULL".equals(proof)) {
            assertTrue(reply.contains("未通过目标季视频核验"), reply);
            assertTrue(reply.contains("种子文件不计作视频"), reply);
        }
        verify(client).forQqTransfer(any());
        verify(client).resolveSeasonShareUrl(collection.getOriginalUrl(), 1, collection.getTitle(),
                first.getSeriesName(), first.getTitleCn(), first.getTitleEn(), first.getAliases(), first.getYear());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void qqKeepsCorrect2025SequelCandidatesWhenTheFullSequelIsRequested() {
        var sequelMovie = movie("x1KR", "唐朝诡事录之长安", 2025);
        sequelMovie.setCategory("tv");
        sequelMovie.setSeason(1);
        sequelMovie.setSeriesName(sequelMovie.getTitleCn());
        var source = discovery(11709L, sequelMovie.getId(), "QUARK", "唐朝诡事录之长安 (2025) 完结", "https://pan.quark.cn/s/correct-sequel");
        arrangeReportedSeasonSearch(sequelMovie, List.of(source));

        String reply = service.buildSearchReply(sequelMovie.getTitleCn(), "qq:full-sequel-search");

        assertTrue(reply.contains(source.getTitle()), reply);
        assertTrue(reply.contains("片名：唐朝诡事录之长安 (2025)"), reply);
        assertFalse(reply.contains("已跳过"), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqSelectedResourceYearFailureHasAChineseReasonEvenWhenAiIsUnavailable() {
        var first = reportedFirstSeason();
        var source = discovery(11712L, first.getId(), "QUARK", "唐朝诡事录 4K", "https://pan.quark.cn/s/year-in-directory");
        var other = discovery(11713L, first.getId(), "QUARK", "唐朝诡事录 (2022) 其他资源", "https://pan.quark.cn/s/year-correct-other");
        arrangeReportedSeasonSearch(first, List.of(source, other));
        when(discoveryResultService.getById(source.getId())).thenReturn(source);
        var transfer = new QuarkTransferTask();
        transfer.setId(2642L);
        transfer.setMovieId(first.getId());
        transfer.setDiscoveryResultId(source.getId());
        transfer.setStatus("PENDING");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(quarkTransferTaskService.getById(transfer.getId())).thenReturn(transfer);
        when(quarkTransferRunnerService.submitOne(transfer.getId())).thenAnswer(call -> {
            String error = "Quark first-season source year does not match the target";
            transfer.setStatus("FAILED");
            transfer.setLastError(error);
            var failed = new QuarkTransferRunResult();
            failed.setFailed(1);
            failed.setErrors(List.of("task 2642: " + error));
            return failed;
        });
        var ai = mock(TransferFailureDiagnosisClient.class);
        when(ai.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(
                TransferFailureDiagnosisClient.Status.UNAVAILABLE));
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(ai));
        assertTrue(service.buildSearchReply(first.getTitleCn(), "qq:known-year-failure").contains(source.getTitle()));

        String reply = service.buildSearchReply("1", "qq:known-year-failure");

        assertTrue(reply.contains("不匹配"), reply); assertNeutral(reply);
        assertTrue(reply.contains("请继续回复其他资源序号"), reply);
        assertFalse(reply.contains("does not match"), reply);
        assertFalse(reply.contains("AI辅助"), reply);
        assertFalse(reply.contains("遇到异常"), reply);
        org.mockito.Mockito.verifyNoInteractions(ai, resourceHubPublishService, quarkShareService);
    }

    private MovieMetadata reportedFirstSeason() {
        var first = movie("EbRy", "唐朝诡事录", 2022);
        first.setTitleEn("唐朝诡事录");
        first.setSeriesName("唐朝诡事录");
        first.setCategory("tv");
        first.setSeason(1);
        first.setAliases("唐朝诡事录 / 唐朝诡事录之长安 / 唐朝诡事录之西行 / 唐诡3");
        return first;
    }

    private void arrangeReportedSeasonSearch(MovieMetadata movie, List<ResourceDiscoveryResult> cached) {
        resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(29991L));
        var found = emptyDiscovery(29991L);
        found.setDiscovered(cached.size());
        when(resourceDiscoveryService.runTask(29991L)).thenReturn(found);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(cached);
    }


    @Test
    void qqDoesNotRequireFirstSeasonCandidatesForARealityProgram() {
        var program = movie("tmdb_tv_338938", "后会友期", 2026);
        program.setCategory("tv"); program.setSeason(1); program.setGenres(List.of("真人秀"));
        var correct = discovery(11753L, program.getId(), "QUARK", "[综艺] 后会友期 (2026) 更新20261211期", "https://pan.quark.cn/s/program-fixture");
        var wrongYear = discovery(11759L, program.getId(), "QUARK", "后会友期 (2025) 更新20251211期", "https://pan.quark.cn/s/wrong-program-year");
        arrangeReportedSeasonSearch(program, List.of(correct, wrongYear));
        String reply = service.buildSearchReply(program.getTitleCn(), "qq:program-default-season");
        assertTrue(reply.contains(correct.getTitle()), reply);
        assertFalse(reply.contains(wrongYear.getTitle()), reply);
        assertFalse(reply.contains("片名：后会友期 第一季"), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void qqExplainsAnUnverifiedProgramAndLegacySeasonScopeInChineseWithoutAi() {
        var ai = mock(TransferFailureDiagnosisClient.class);
        service.configureTransferFailureDiagnosis(new TransferFailureDiagnosisService(ai));
        String program = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", "Quark source program video scope could not be verified");
        assertTrue(program.contains("与目标节目匹配的视频"));
        assertFalse(program.contains("第一季"));
        assertFalse(program.contains("Quark"));
        String legacy = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "userFacingTransferError", "QUARK", "Quark source has no explicit season 1 directory or verified episode scope");
        assertTrue(legacy.contains("视频属于目标第1季"));
        assertFalse(legacy.contains("explicit"));
        assertFalse(legacy.contains("AI辅助"));
        org.mockito.Mockito.verifyNoInteractions(ai);
    }


    @ParameterizedTest
    @ValueSource(strings = {"NONE", "MOVIE_ONLY", "TV_ONLY"})
    void genericSameNamedMovieAndExplicitTvSeasonsRequireIdentityConfirmation(String libraryState) {
        var film = vampireMovie();
        var first = vampireSeason(1, 2009);
        var second = vampireSeason(2, 2010);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film, second, first));
        ResourceLink owned = link("QUARK", "身份确认后才展示", "https://pan.quark.cn/s/typed-library");
        owned.setMovieId("MOVIE_ONLY".equals(libraryState) ? film.getId() : second.getId());
        when(resourceLinkService.list(any(QueryWrapper.class)))
                .thenReturn("NONE".equals(libraryState) ? List.of() : List.of(owned));
        String user = "qq:typed-identity-" + libraryState;

        String prompt = service.buildSearchReply("吸血鬼日记", user);

        assertTrue(prompt.contains("请选择要搜索的影片"), prompt);
        assertTrue(prompt.contains("电影 吸血鬼日记 (2007)"), prompt);
        assertTrue(prompt.contains("剧集 吸血鬼日记 第一季 (2009)"), prompt);
        assertTrue(prompt.contains("剧集 吸血鬼日记 第二季 (2010)"), prompt);
        assertFalse(prompt.contains(owned.getUrl()), prompt);
        verify(resourceDiscoveryService, never()).enqueue(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);

        ResourceLink selected = link("QUARK", "第二季已确认资源", "https://pan.quark.cn/s/selected-second-season");
        selected.setMovieId(second.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(selected));
        String reply = service.buildSearchReply(candidateNumber(prompt, "剧集 吸血鬼日记 第二季 (2010)"), user);
        assertTrue(reply.contains("片名：吸血鬼日记 第二季 (2010)"), reply);
        assertTrue(reply.contains(selected.getUrl()), reply);
        verify(movieService, org.mockito.Mockito.atLeastOnce()).getById(second.getId());
        verify(tmdbMetadataSyncService, never()).syncSelectedCandidate(any());
        verify(gyingSourceWorkflowService, never()).ensureMovieMetadata(anyString(), anyString());
    }

    @Test
    void anExplicitSecondSeasonKeepsThatSeasonWithoutGenericMovieConfirmation() {
        var film = vampireMovie(); var first = vampireSeason(1, 2009); var second = vampireSeason(2, 2010);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film, first, second));
        ResourceLink selected = link("QUARK", "吸血鬼日记 第二季 (2010) 1080P", "https://pan.quark.cn/s/explicit-second");
        selected.setMovieId(second.getId());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(selected));

        String reply = service.buildSearchReply(second.getTitleCn(), "qq:explicit-second-not-generic");

        assertTrue(reply.contains("片名：吸血鬼日记 第二季 (2010)"), reply);
        assertTrue(reply.contains(selected.getUrl()), reply);
        assertFalse(reply.contains("请选择要搜索的影片"), reply);
        org.mockito.Mockito.verifyNoInteractions(resourceDiscoveryService, quarkTransferRunnerService);
    }

    @Test
    void newIdentityConfirmationClearsThePreviousMovieResourceContinuation() {
        var film = vampireMovie();
        ResourceLink owned = link("QUARK", "吸血鬼日记 (2007) 电影", "https://pan.quark.cn/s/old-film-context");
        owned.setMovieId(film.getId());
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(owned));
        String user = "qq:new-identity-clears-context";
        assertTrue(service.buildSearchReply(film.getTitleCn(), user).contains(owned.getUrl()));
        var tv = vampireSeason(1, 2009);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film, tv));
        assertTrue(service.buildSearchReply(film.getTitleCn(), user).contains("请选择要搜索的影片"));
        org.mockito.Mockito.clearInvocations(resourceDiscoveryService, quarkTransferRunnerService, xunleiTransferRunnerService);

        String reply = service.buildSearchReply("资源", user);

        assertFalse(reply.contains(owned.getUrl()), reply);
        assertFalse(reply.contains("请选择资源（"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void cachedMovieCandidatesRejectTvSignalsWrongYearsAndConfirmedFailuresWithoutDirectoryReads() {
        var film = vampireMovie();
        var tv = discovery(11767L, film.getId(), "QUARK", "吸血鬼日记 (2009) S01-S08 全8季", "https://pan.quark.cn/s/tv-eight");
        var sameYearTv = discovery(11768L, film.getId(), "QUARK", "吸血鬼日记 (2007) S01", "https://pan.quark.cn/s/same-year-tv");
        var wrongYear = discovery(11769L, film.getId(), "QUARK", "吸血鬼日记 (2015) 电影", "https://pan.quark.cn/s/wrong-film-year");
        var confirmed = discovery(11770L, film.getId(), "QUARK", "吸血鬼日记 4K 已确证错误", "https://pan.quark.cn/s/confirmed-tv");
        confirmed.setStatus("FAILED"); confirmed.setFailureReason(mediaTypeConflict());
        var valid = discovery(11771L, film.getId(), "QUARK", "吸血鬼日记 (2007) 正确电影", "https://pan.quark.cn/s/correct-film");
        arrangeMovieVariantSearch(film, List.of(List.of(tv, sameYearTv, wrongYear, confirmed, valid)), List.of(confirmed), List.of());
        var nativeClient = installMovieDirectoryClient();

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:cached-movie-identity");

        assertTrue(reply.contains(valid.getTitle()), reply);
        for (var rejected : List.of(tv, sameYearTv, wrongYear, confirmed)) assertFalse(reply.contains(rejected.getTitle()), reply);
        assertNeutral(reply);
        org.mockito.Mockito.verifyNoInteractions(nativeClient, quarkTransferRunnerService, xunleiTransferRunnerService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"电影合集 全三部 (2025)", "电影合集 1-3部 (2025)", "电影合集 全三部合集 (2025)"})
    void typedMovieCollectionsNeverEnterTheTvSeasonOrFirstSeasonProof(String sourceTitle) {
        var film = movie("typed-film-collection", "电影合集", 2007);
        film.setCategory("mv"); film.setTmdbType("movie"); film.setSeason(1);
        var collection = discovery(11790L, film.getId(), "QUARK", sourceTitle, "https://pan.quark.cn/s/movie-collection");
        arrangeMovieVariantSearch(film, List.of(List.of(collection)), List.of(), List.of());
        var nativeClient = installMovieDirectoryClient();

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:movie-collection-" + sourceTitle);

        assertTrue(reply.contains(collection.getTitle()), reply);
        assertFalse(reply.contains("第一季"), reply);
        org.mockito.Mockito.verifyNoInteractions(nativeClient, quarkTransferRunnerService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void brideWarsHistoricalWrongVersionIsCheckedOnceAndSearchContinuesToEnglishYear() {
        var film = brideWarsMovie();
        var old = failedMovieSource(11773L, film, "新娘大作战 4K 历史版本", "bride-old");
        var correct = discovery(11774L, film.getId(), "QUARK", "Bride Wars (2009) 正确版本", "https://pan.quark.cn/s/bride-correct");
        arrangeMovieVariantSearch(film, List.of(List.of(old), List.of(old), List.of(old, correct)), List.of(), List.of(old));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId()))
                .thenThrow(new IllegalStateException(movieYearConflict()));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:bride-english-recovery");

        assertTrue(reply.contains(correct.getTitle()), reply);
        assertFalse(reply.contains(old.getTitle()), reply);
        assertTrue(reply.contains("2009"), reply); assertNeutral(reply);
        verify(client, times(1)).resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId());
        assertEquals(List.of("新娘大作战 2009", "新娘大作战", "Bride Wars 2009"), discoveryKeywords());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameTitleQuarkSharesRegainPriorityOnlyAfterSuccessfulMovieRecheck(boolean recovered) {
        useTemporaryLibraryService();
        var film = movie("same-title-movie", "特技狂人", 2024);
        film.setTitleEn("The Fall Guy");
        film.setCategory("mv");
        film.setTmdbType("movie");
        String title = "特技狂人 (2024) 4K HDR 中字";
        var previous = failedMovieSource(51101L, film, title, "movie-recheck");
        previous.setFailureReason("Quark source target movie directory could not be identified; scope=IDENTITY");
        var retry = discovery(51102L, film.getId(), "QUARK", title, previous.getOriginalUrl());
        retry.setSource("PANSOU");
        retry.setVersionNote("版本甲");
        var cleaned = discovery(51103L, film.getId(), "QUARK", title, "https://pan.quark.cn/s/movie-cleaned");
        cleaned.setSource("PANSOU");
        cleaned.setStatus("IGNORED");
        cleaned.setFailureReason("QQ 群临时转存已按计划清理");
        cleaned.setVersionNote("版本乙");
        arrangeMovieVariantSearch(film, List.of(List.of(retry, cleaned)), List.of(), List.of(previous));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(retry.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), null,
                2024, title, film.getTmdbId())).thenAnswer(call -> {
            if (!recovered) throw new IllegalStateException(previous.getFailureReason());
            return new com.gying.movie.client.QuarkAutoSaveClient.MovieShareSelection(retry.getOriginalUrl(), false);
        });

        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:movie-recheck-" + recovered);

        assertEquals(recovered ? "1" : "2", resourceNumber(prompt, "版本甲"));
        assertEquals(recovered ? "2" : "1", resourceNumber(prompt, "版本乙"));
        verify(client).resolveMovieShareUrl(retry.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), null,
                2024, title, film.getTmdbId());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Quark source target movie directory could not be identified", "Quark first-season source year does not match the target"})
    void aPreviouslyFailedCorrectMovieSourceCanRecoverAfterOneReadOnlyDirectoryCheck(String previousError) {
        var film = brideWarsMovie();
        var old = failedMovieSource(11773L, film, "新娘大作战 4K 可恢复版本", "bride-recovered");
        old.setFailureReason(previousError);
        arrangeMovieVariantSearch(film, List.of(List.of(old)), List.of(old), List.of(old));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId()))
                .thenReturn(new com.gying.movie.client.QuarkAutoSaveClient.MovieShareSelection(old.getOriginalUrl() + "#/list/share/verified-2009", false));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:recovered-old-movie-" + previousError);

        assertTrue(reply.contains(old.getTitle()), reply);
        verify(client, times(1)).resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId());
        assertEquals(1, discoveryKeywords().size());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CURRENT_AND_HISTORY", "OUTSIDE_CURRENT_THIRTY", "OUTSIDE_CURRENT_WITH_UNKNOWN_YEAR"})
    void aSameYearVideoOnlyTypeFailureCanRecoverAfterOneCurrentDirectoryCheck(String historyLocation) {
        var film = pardonMovie();
        var fresh = discovery(11880L, film.getId(), "QUARK", "什么意思夫妇 (2026) 新收录来源", "https://pan.quark.cn/s/audio-history-recovered");
        var old = failedMovieSource(11788L, film, "什么意思夫妇 (2026) 原画质版本", "audio-history-recovered");
        old.setOriginalUrlHash(null);
        String previousError = sameYearVideoTypeFailure(film);
        if (historyLocation.endsWith("UNKNOWN_YEAR")) previousError = previousError.replace("observed=2026", "observed=unknown");
        old.setFailureReason(previousError);
        var initial = "CURRENT_AND_HISTORY".equals(historyLocation) ? List.of(fresh, old) : List.of(fresh);
        arrangeMovieVariantSearch(film, List.of(initial), List.of(old), List.of());
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2026, old.getTitle(), film.getTmdbId()))
                .thenReturn(new com.gying.movie.client.QuarkAutoSaveClient.MovieShareSelection(old.getOriginalUrl() + "#/list/share/verified-quality-versions", true));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:audio-recovered-" + historyLocation);

        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertEquals("FAILED", old.getStatus());
        assertEquals(previousError, old.getFailureReason());
        verify(client, times(1)).resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2026, old.getTitle(), film.getTmdbId());
        assertEquals(1, discoveryKeywords().size());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void aRecheckedSameYearTvSourceStillStaysRejectedAndTheSearchFindsAnotherMovie() {
        var film = pardonMovie();
        var old = failedMovieSource(11788L, film, "什么意思夫妇 (2026) 重新核验的剧集来源", "same-year-tv-after-check");
        old.setFailureReason(sameYearVideoTypeFailure(film));
        var replacement = discovery(11881L, film.getId(), "QUARK", "Mr. & Mrs. Pardon (2026) 正确电影替代", "https://pan.quark.cn/s/verified-movie-replacement");
        arrangeMovieVariantSearch(film, List.of(List.of(old), List.of(old), List.of(old, replacement)), List.of(old), List.of());
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2026, old.getTitle(), film.getTmdbId()))
                .thenThrow(new IllegalStateException(sameYearVideoTypeFailure(film)));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:audio-history-still-tv");

        assertTrue(reply.contains(replacement.getTitle()), reply);
        assertFalse(reply.contains(old.getTitle()), reply);
        verify(client, times(1)).resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2026, old.getTitle(), film.getTmdbId());
        assertEquals(3, discoveryKeywords().size());
        assertEquals("FAILED", old.getStatus());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed=2026; target=2026; evidence=source_title",
            "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed=2026; target=2026; evidence=video,directory",
            "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed=2025; target=2026; evidence=video"
    })
    void sourceDirectoryAndDifferentYearTypeConflictsRemainConfirmedWithoutNewReads(String diagnostic) {
        var film = pardonMovie();
        var old = failedMovieSource(11785L, film, "什么意思夫妇 (2026) 已确认冲突来源", "confirmed-with-independent-evidence");
        old.setFailureReason(diagnostic);
        var valid = discovery(11882L, film.getId(), "QUARK", "什么意思夫妇 (2026) 普通电影来源", "https://pan.quark.cn/s/unrelated-valid-source");
        arrangeMovieVariantSearch(film, List.of(List.of(old, valid)), List.of(old), List.of());
        var client = installMovieDirectoryClient();

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:keep-independent-conflict-" + diagnostic);

        assertTrue(reply.contains(valid.getTitle()), reply);
        assertFalse(reply.contains(old.getTitle()), reply);
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferRunnerService);
    }

    @Test
    void videoOnlyTypeAndUnresolvedMovieHistoriesShareTheSameTwoSourceBudget() {
        var film = pardonMovie();
        var first = failedMovieSource(11883L, film, "什么意思夫妇 (2026) 第一旧来源", "audio-budget-first");
        first.setFailureReason(sameYearVideoTypeFailure(film));
        var second = failedMovieSource(11884L, film, "什么意思夫妇 (2026) 第二旧来源", "generic-budget-second");
        var third = failedMovieSource(11885L, film, "什么意思夫妇 (2026) 第三旧来源", "audio-budget-third");
        third.setFailureReason(sameYearVideoTypeFailure(film));
        arrangeMovieVariantSearch(film, List.of(List.of(first, second, third)), List.of(first, third), List.of(second));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(anyString(), eq(film.getTitleCn()), eq(film.getTitleEn()), any(), eq(2026), anyString(), any()))
                .thenAnswer(call -> new com.gying.movie.client.QuarkAutoSaveClient.MovieShareSelection((String) call.getArgument(0), true));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:shared-audio-history-budget");

        assertTrue(reply.contains(first.getTitle()), reply);
        assertTrue(reply.contains(second.getTitle()), reply);
        assertFalse(reply.contains(third.getTitle()), reply);
        verify(client, times(2)).resolveMovieShareUrl(anyString(), eq(film.getTitleCn()), eq(film.getTitleEn()), any(), eq(2026), anyString(), any());
        verify(client, never()).resolveMovieShareUrl(eq(third.getOriginalUrl()), any(), any(), any(), any(), any(), any());
        assertEquals("FAILED", third.getStatus());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService);
    }

    private MovieMetadata reportedFourthSeason() {
        var tv = movie("tmdb_tv_231620_s4", "现在就出发 第4季", 2026);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(4);
        tv.setTitleEn("现在就出发 Season 4"); tv.setSeriesName("现在就出发");
        return tv;
    }

    @Test
    void fourthSeasonRediscoveriesUseOneDirectoryCheckAndAcceptTheVerifiedSubfolder() {
        var tv = reportedFourthSeason();
        var old = failedMovieSource(11866L, tv, "现在就出发 第四季 (2026) 更至1208", "nested-edition");
        old.setFailureReason("Quark source has no explicit season 4 directory or verified episode scope");
        var fresh = discovery(11899L, tv.getId(), "QUARK", "现在就出发 第四季 (2026) 更至1213", old.getOriginalUrl());
        arrangeMovieVariantSearch(tv, List.of(List.of(fresh, old)), List.of(), List.of(old));
        var client = installMovieDirectoryClient();
        when(client.resolveSeasonShareUrl(old.getOriginalUrl(), 4, fresh.getTitle(), tv.getSeriesName(),
                tv.getTitleCn(), tv.getTitleEn(), null, 2026)).thenReturn(old.getOriginalUrl() + "#/list/share/main");

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:recovered-s4");

        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(old.getTitle()), reply);
        verify(client).resolveSeasonShareUrl(anyString(), eq(4), any(), any(), any(), any(), any(), any());
        assertEquals(1, discoveryKeywords().size());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void laterSeasonRechecksStayBoundedAndKeepUnresolvedSourceUrlsSelectable() {
        var tv = reportedFourthSeason();
        var old = failedMovieSource(11866L, tv, "现在就出发 第四季 历史高清", "old-s4");
        var next = failedMovieSource(11860L, tv, "现在就出发 第4季 历史原盘", "next-s4");
        var third = failedMovieSource(11861L, tv, "现在就出发 第4季 历史高码率", "third-s4");
        for (var source : List.of(old, next, third)) {
            source.setFailureReason("Quark source has no explicit season 4 directory or verified episode scope");
        }
        var fresh = discovery(11899L, tv.getId(), "QUARK", "现在就出发 第四季 更至1213", old.getOriginalUrl());
        var other = discovery(11901L, tv.getId(), "QUARK", "现在就出发 第四季 其他版本", "https://pan.quark.cn/s/new-s4");
        arrangeMovieVariantSearch(tv, List.of(List.of(fresh, old, next, third), List.of(fresh, other)),
                List.of(), List.of(old, next, third));
        var client = installMovieDirectoryClient();
        when(client.resolveSeasonShareUrl(anyString(), eq(4), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException(old.getFailureReason()));

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unverified-s4");

        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertTrue(reply.contains(next.getTitle()) && reply.contains(third.getTitle()), reply);
        assertFalse(reply.contains(old.getTitle()), reply);
        assertNeutral(reply);
        assertEquals(1, discoveryKeywords().size());
        verify(client, times(2)).resolveSeasonShareUrl(anyString(), eq(4), any(), any(), any(), any(), any(), any());
        verify(client).resolveSeasonShareUrl(eq(old.getOriginalUrl()), eq(4), any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void baiduDirectoryRejectionUsesCanonicalUrlAndCodeAndPrioritizesTheLastConfirmedSource() {
        var tv = reportedFourthSeason();
        var failed = discovery(11904L, tv.getId(), "BAIDU", "现在就出发 第4季 目录拒绝", "https://pan.baidu.com/s/1SourceCase");
        failed.setCode("abCD");
        var duplicate = discovery(11883L, tv.getId(), "BAIDU", "现在就出发 第4季 重复来源", failed.getOriginalUrl() + "?pwd=abCD");
        var otherCode = discovery(11906L, tv.getId(), "BAIDU", "现在就出发 第4季 其他版本", failed.getOriginalUrl());
        otherCode.setCode("efGH");
        var known = discovery(11900L, tv.getId(), "BAIDU", "现在就出发 第4季 近期成功", "https://pan.baidu.com/s/1Shared");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed, duplicate, otherCode, known)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        when(baidu.recentSourceHistory(eq(tv.getId()), anySet())).thenReturn(java.util.Map.of(
                duplicate.getOriginalUrl(), BaiduTemporaryTransferService.SourceHistory.DIRECTORY_REJECTED,
                known.getOriginalUrl(), BaiduTemporaryTransferService.SourceHistory.RECENTLY_SHARED));

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:baidu-s4-history");

        assertFalse(reply.contains(failed.getTitle()) || reply.contains(duplicate.getTitle()), reply);
        assertTrue(reply.contains("已暂时跳过1条百度分享") && reply.contains("-21"), reply);
        assertFalse(reply.contains("abCD") || reply.contains("efGH") || reply.contains("pan.baidu"), reply);
        assertEquals("1", resourceNumber(reply, known.getTitle()));
        assertEquals("2", resourceNumber(reply, otherCode.getTitle()));
        verify(baidu).recentSourceHistory(tv.getId(), Set.of(duplicate.getOriginalUrl(),
                otherCode.getOriginalUrl() + "?pwd=efGH", known.getOriginalUrl()));
        verify(baidu, never()).select(any(), any());
    }

    @Test
    void aRejectedBaiduDirectoryCannotEndSearchBeforeAnotherKeywordYieldsAUsableSource() {
        var tv = reportedFourthSeason();
        var failed = discovery(11904L, tv.getId(), "BAIDU", "现在就出发 第4季 百度高清", "https://pan.baidu.com/s/1Failed");
        var other = discovery(11905L, tv.getId(), "QUARK", "现在就出发 第四季 其他版本", "https://pan.quark.cn/s/other-s4");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed), List.of(failed, other)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        when(baidu.recentSourceHistory(eq(tv.getId()), anySet())).thenReturn(java.util.Map.of(
                failed.getOriginalUrl(), BaiduTemporaryTransferService.SourceHistory.DIRECTORY_REJECTED));

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:retry-s4-search");

        assertTrue(reply.contains(other.getTitle()), reply);
        assertFalse(reply.contains(failed.getTitle()), reply);
        assertEquals(2, discoveryKeywords().size());
        verify(baidu).recentSourceHistory(tv.getId(), Set.of(failed.getOriginalUrl()));
        verify(baidu, never()).select(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directoryRefusalKeepsOtherNumbersOrFindsOnlyNewSourcesWithoutTransferringThem(boolean sole) {
        var tv = reportedFourthSeason();
        var failed = discovery(11904L, tv.getId(), "BAIDU", "现在就出发 第四季 版本甲", "https://pan.baidu.com/s/1Mixed");
        failed.setCode("a1Bc");
        var duplicate = discovery(11912L, tv.getId(), "BAIDU", "现在就出发 第四季 甲重新收录", failed.getOriginalUrl() + "?pwd=a1Bc");
        var other = discovery(11906L, tv.getId(), "BAIDU", "现在就出发 第四季 版本乙", failed.getOriginalUrl());
        other.setCode("X2yz");
        arrangeMovieVariantSearch(tv, sole ? List.of(List.of(failed), List.of(duplicate), List.of(other, duplicate))
                : List.of(List.of(failed, other)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        String user = "qq:s4-rejected-" + sole;
        when(baidu.select(failed.getId(), user)).thenReturn(new BaiduTemporaryTransferService.SelectionResult(
                null, "BAIDU_API_NEG_21_SOURCE_DIRECTORY", 46L, null));
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String number = resourceNumber(prompt, failed.getTitle());

        String reply = service.buildSearchReply(number, user);

        assertTrue(reply.contains(failed.getOriginalUrl()), reply); assertTrue(reply.contains("a1Bc"), reply); assertNeutral(reply);
        assertFalse(reply.contains(duplicate.getTitle()), reply);
        if (!sole) assertEquals(resourceNumber(prompt, other.getTitle()), resourceNumber(reply, other.getTitle()));
        assertEquals(1, discoveryKeywords().size());
        verify(baidu).select(any(), any());
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService, quarkTransferRunnerService);
    }

    @Test
    void failedSelectionsStayExcludedAcrossMultipleReplacementRounds() {
        var tv = reportedFourthSeason();
        var first = discovery(11904L, tv.getId(), "BAIDU", "现在就出发 第四季 甲版", "https://pan.baidu.com/s/1First");
        var second = discovery(11906L, tv.getId(), "BAIDU", "现在就出发 第四季 乙版", "https://pan.baidu.com/s/1Second");
        var third = discovery(11909L, tv.getId(), "BAIDU", "现在就出发 第四季 丙版", "https://pan.baidu.com/s/1Third");
        arrangeMovieVariantSearch(tv, List.of(List.of(first), List.of(first, second), List.of(first, second, third)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        String user = "qq:s4-replacements";
        when(baidu.select(any(), eq(user))).thenReturn(new BaiduTemporaryTransferService.SelectionResult(
                null, "BAIDU_API_NEG_21_SOURCE_DIRECTORY", 46L, null), new BaiduTemporaryTransferService.SelectionResult(
                null, "BAIDU_DIRECTORY_ATTEMPT_LIMIT", 47L, null));
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String firstReply = service.buildSearchReply(resourceNumber(prompt, first.getTitle()), user);
        assertTrue(firstReply.contains(first.getOriginalUrl()), firstReply); assertNeutral(firstReply);
        String next = service.buildSearchReply("资源", user);
        assertFalse(next.contains(". " + first.getTitle()), next);
        String secondReply = service.buildSearchReply(resourceNumber(next, second.getTitle()), user);
        assertTrue(secondReply.contains(second.getOriginalUrl()), secondReply); assertNeutral(secondReply);
        String reply = service.buildSearchReply("资源", user);
        assertTrue(reply.contains(third.getTitle()), reply);
        assertFalse(reply.contains(". " + first.getTitle()) || reply.contains(". " + second.getTitle()), reply);
        verify(baidu, times(2)).select(any(), eq(user));
    }

    @Test
    void fullPageOfRepeatedBaiduRejectionsDoesNotHideALowerRankedUsableSource() {
        var tv = reportedFourthSeason();
        var rows = java.util.stream.LongStream.range(1, 31).mapToObj(id -> discovery(id, tv.getId(), "BAIDU",
                "现在就出发 第四季 重复版本" + id, "https://pan.baidu.com/s/1Failed")).toList();
        var other = discovery(11905L, tv.getId(), "QUARK", "现在就出发 第四季 新来源", "https://pan.quark.cn/s/later-s4");
        arrangeMovieVariantSearch(tv, List.of(rows), List.of(), List.of());
        when(discoveryResultService.list(any(QueryWrapper.class))).thenAnswer(call -> {
            String sql = ((QueryWrapper<?>) call.getArgument(0)).getSqlSegment();
            if (sql.contains("failure_reason")) return List.of();
            return sql.contains("OFFSET 30") ? List.of(other) : rows;
        });
        var baidu = mock(BaiduTemporaryTransferService.class);
        service.configureBaiduSearch(baidu);
        when(baidu.recentSourceHistory(eq(tv.getId()), anySet())).thenReturn(java.util.Map.of(
                rows.get(0).getOriginalUrl(), BaiduTemporaryTransferService.SourceHistory.DIRECTORY_REJECTED));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:s4-repeated-page");
        assertTrue(reply.contains(other.getTitle()), reply); assertNeutral(reply);
        assertFalse(reply.contains("重复版本"), reply);
        assertEquals(1, discoveryKeywords().size());
    }

    @Test
    void unverifiedQuarkSeasonSkipsThisSelectionAndDoesNotClaimTheSourceIsAnotherFilm() {
        var tv = reportedFourthSeason();
        var failed = discovery(11899L, tv.getId(), "QUARK", "现在就出发 第四季 版本甲", "https://pan.quark.cn/s/first");
        var other = discovery(11900L, tv.getId(), "BAIDU", "现在就出发 第四季 版本乙", "https://pan.baidu.com/s/1Other");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed, other)), List.of(), List.of());
        when(discoveryResultService.getById(failed.getId())).thenReturn(failed);
        var task = new QuarkTransferTask(); task.setId(2686L); task.setStatus("PENDING");
        task.setDiscoveryResultId(failed.getId()); task.setMovieId(tv.getId());
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(quarkTransferTaskService.getById(task.getId())).thenReturn(task);
        when(quarkTransferRunnerService.submitOne(task.getId())).thenAnswer(call -> {
            task.setStatus("FAILED"); task.setLastError("Quark source has no explicit season 4 directory or verified episode scope");
            var result = new QuarkTransferRunResult(); result.setFailed(1); result.setErrors(List.of(task.getLastError())); return result;
        });
        String user = "qq:s4-quark-unverified";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String selected = resourceNumber(prompt, failed.getTitle());

        String reply = service.buildSearchReply(selected, user);

        assertTrue(reply.contains(failed.getOriginalUrl()), reply); assertNeutral(reply);
        assertFalse(reply.contains("不匹配") || reply.contains("no explicit"), reply);
        assertEquals(resourceNumber(prompt, other.getTitle()), resourceNumber(reply, other.getTitle()));
        assertTrue(service.buildSearchReply(selected, user).contains("序号无效或已选择"));
        verify(quarkTransferRunnerService).submitOne(task.getId());
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService);
    }


    @ParameterizedTest
    @ValueSource(strings = {"Quark source target movie directory could not be identified; scope=IDENTITY",
            "Quark source has no explicit season 4 directory or verified episode scope; scope=EMPTY",
            "Quark season directory scan was incomplete", "QUARK_FILE_PLAN_FILTERED"})
    void anExhaustedQuarkPreflightRefusalDoesNotReturnTheSameSourceOnTheNextResourceCommand(String diagnostic) {
        var tv = reportedFourthSeason();
        var failed = discovery(12001L, tv.getId(), "QUARK", "现在就出发 第四季 单一来源", "https://pan.quark.cn/s/exhausted-source");
        // Re-discovery can assign a different id or completed share URL to the same original source.
        var duplicate = discovery(12002L, tv.getId(), "QUARK", failed.getTitle(), failed.getOriginalUrl());
        duplicate.setShareUrl("https://pan.quark.cn/s/old-own-share");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed), List.of(duplicate)), List.of(), List.of());
        when(discoveryResultService.getById(failed.getId())).thenReturn(failed);
        var task = new QuarkTransferTask(); task.setId(28001L); task.setStatus("PENDING");
        task.setDiscoveryResultId(failed.getId()); task.setMovieId(tv.getId());
        task.setRequestPayload(QqTransferMarker.quarkPayload("/GYing QQ Temp/quark-28001"));
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(quarkTransferTaskService.getById(task.getId())).thenReturn(task);
        when(quarkTransferRunnerService.submitOne(task.getId())).thenAnswer(call -> {
            task.setStatus("FAILED"); task.setLastError(diagnostic);
            var result = new QuarkTransferRunResult(); result.setFailed(1); result.setErrors(List.of(diagnostic)); return result;
        });
        String user = "qq:exhausted-preflight-" + diagnostic;
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String failure = service.buildSearchReply(resourceNumber(prompt, failed.getTitle()), user);
        if ("QUARK_FILE_PLAN_FILTERED".equals(diagnostic)) assertFalse(failure.contains(failed.getOriginalUrl()), failure);
        else assertTrue(failure.contains(failed.getOriginalUrl()), failure);
        assertNeutral(failure);
        String refreshed = service.buildSearchReply("资源", user);
        assertFalse(refreshed.contains(failed.getTitle()), refreshed);
        verify(quarkTransferRunnerService, times(1)).submitOne(task.getId());
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRANSFER_STARTED", "TRANSFER_COMPLETE", "LEGACY_SAVED", "LEGACY_RESPONSE"})
    void aDirectoryRefusalAfterPossibleRemoteWritesKeepsTheChoiceAndDoesNotSubmitAnotherSource(String previousState) {
        var tv = reportedFourthSeason();
        var failed = discovery(12003L, tv.getId(), "QUARK", "现在就出发 第四季 待核对结果", "https://pan.quark.cn/s/uncertain-source");
        var other = discovery(12004L, tv.getId(), "BAIDU", "现在就出发 第四季 其他来源", "https://pan.baidu.com/s/1OtherSource");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed, other)), List.of(), List.of());
        when(discoveryResultService.getById(failed.getId())).thenReturn(failed);
        var task = new QuarkTransferTask(); task.setId(28002L); task.setStatus("PENDING");
        task.setDiscoveryResultId(failed.getId()); task.setMovieId(tv.getId());
        if (previousState.startsWith("TRANSFER_"))
            task.setRequestPayload("{\"origin\":\"QQ_BOT\",\"quark_account_id\":\"" + "a".repeat(64)
                    + "\",\"quark_execution_state\":\"" + previousState + "\"}");
        if ("LEGACY_SAVED".equals(previousState)) task.setSavedPath("/GYing QQ Temp/quark-28002");
        if ("LEGACY_RESPONSE".equals(previousState)) task.setResponsePayload("{\"write_result\":\"unconfirmed\"}");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(quarkTransferTaskService.getById(task.getId())).thenReturn(task);
        when(quarkTransferRunnerService.submitOne(task.getId())).thenAnswer(call -> {
            task.setStatus("FAILED"); task.setLastError("Quark source has no explicit season 4 directory or verified episode scope; scope=IDENTITY");
            var result = new QuarkTransferRunResult(); result.setFailed(1); result.setErrors(List.of(task.getLastError())); return result;
        });
        String user = "qq:possible-write-" + previousState;
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String selected = resourceNumber(prompt, failed.getTitle());
        String failure = service.buildSearchReply(selected, user);
        assertFalse(failure.contains("已移除") || failure.contains("已跳过该来源") || failure.contains("已继续搜索"), failure);
        String refreshed = service.buildSearchReply("资源", user);
        assertFalse(refreshed.contains(failed.getTitle()), refreshed);
        assertTrue(refreshed.contains(other.getTitle()), refreshed);
        assertTrue(failure.contains(failed.getOriginalUrl()), failure); assertNeutral(failure);
        assertEquals(1, discoveryKeywords().size());
        verify(quarkTransferRunnerService, times(1)).submitOne(task.getId());
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService);
    }

    @Test
    void aBaiduSourceWithoutAllowedFilesIsSkippedAndTheOtherNumberIsPreserved() {
        var tv = reportedFourthSeason();
        var failed = discovery(12005L, tv.getId(), "BAIDU", "现在就出发 第四季 无视频版本", "https://pan.baidu.com/s/1NoMedia");
        var other = discovery(12006L, tv.getId(), "BAIDU", "现在就出发 第四季 视频版本", "https://pan.baidu.com/s/1Video");
        arrangeMovieVariantSearch(tv, List.of(List.of(failed, other)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        String user = "qq:baidu-no-allowed-files";
        when(baidu.select(failed.getId(), user)).thenReturn(new BaiduTemporaryTransferService.SelectionResult(
                null, "SOURCE_NO_ALLOWED_FILES", 48L, null));
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String selected = resourceNumber(prompt, failed.getTitle());
        String failure = service.buildSearchReply(selected, user);
        assertFalse(failure.contains(failed.getOriginalUrl()), failure); assertNeutral(failure);
        assertEquals(resourceNumber(prompt, other.getTitle()), resourceNumber(failure, other.getTitle()));
        assertTrue(service.buildSearchReply(selected, user).contains("序号无效或已选择"));
        verify(baidu).select(failed.getId(), user);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }


    @ParameterizedTest
    @CsvSource({"tv,NULL", "tv,ZERO", "ac,NULL", "ac,ZERO"})
    void anUnseasonedSeriesCollectionUsesTheSeriesPreflightAndRemainsSelectable(String category, String season) {
        var tv = movie("unseasoned-" + category + season, "云初令", 2026);
        tv.setCategory(category); tv.setTmdbType("tv"); tv.setSeason("ZERO".equals(season) ? 0 : null);
        var source = discovery(12011L, tv.getId(), "QUARK", "云初令 全2季 (2026)", "https://pan.quark.cn/s/unseasoned-collection");
        arrangeMovieVariantSearch(tv, List.of(List.of(source)), List.of(), List.of());
        var client = installMovieDirectoryClient();
        when(client.resolveSeriesShareUrl(source.getOriginalUrl(), source.getTitle(), tv.getTitleCn(),
                tv.getTitleCn(), tv.getTitleEn(), tv.getAliases(), tv.getYear())).thenReturn(
                        new com.gying.movie.client.QuarkAutoSaveClient.MovieShareSelection(source.getOriginalUrl() + "#/list/share/verified", true));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unseasoned-collection-" + category + season);
        assertTrue(reply.contains(source.getTitle()), reply);
        verify(client).resolveSeriesShareUrl(source.getOriginalUrl(), source.getTitle(), tv.getTitleCn(),
                tv.getTitleCn(), tv.getTitleEn(), tv.getAliases(), tv.getYear());
        verify(client, never()).resolveSeasonShareUrl(any(), anyInt(), any(), any(), any(), any(), any(), any());
        verify(client, never()).resolveMovieShareUrl(any(), any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }


    @Test
    void anUnverifiedUnseasonedCountedCollectionKeepsItsOriginalUrlCandidateAfterPreflight() {
        var tv = movie("unseasoned-collection-rejected", "云初令", 2026);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(null);
        var source = discovery(12015L, tv.getId(), "QUARK", "云初令 全2季 (2026)", "https://pan.quark.cn/s/unseasoned-unverified");
        arrangeMovieVariantSearch(tv, List.of(List.of(source)), List.of(), List.of());
        var client = installMovieDirectoryClient();
        when(client.resolveSeriesShareUrl(source.getOriginalUrl(), source.getTitle(), tv.getTitleCn(),
                tv.getTitleCn(), tv.getTitleEn(), tv.getAliases(), tv.getYear())).thenThrow(new IllegalStateException(
                        "Quark source target series directory could not be identified; scope=IDENTITY"));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unseasoned-collection-rejected");
        assertTrue(reply.contains(source.getTitle()), reply);
        assertNeutral(reply);
        verify(client, times(1)).resolveSeriesShareUrl(source.getOriginalUrl(), source.getTitle(), tv.getTitleCn(),
                tv.getTitleCn(), tv.getTitleEn(), tv.getAliases(), tv.getYear());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void aKnownSeasonKeepsTheExistingCountedCollectionCandidateBypass() {
        var tv = movie("known-season-counted-collection", "云初令", 2026);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(1);
        var source = discovery(12016L, tv.getId(), "QUARK", "云初令 全2季 (2026)", "https://pan.quark.cn/s/known-season-collection");
        arrangeMovieVariantSearch(tv, List.of(List.of(source)), List.of(), List.of());
        var client = installMovieDirectoryClient();
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:known-season-counted-collection");
        assertTrue(reply.contains(source.getTitle()), reply);
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void aHistoricalUnseasonedSeriesFailureIsDeferredBehindFreshSourcesWithoutForcingASeasonProbe() {
        var tv = movie("unseasoned-history", "云初令", 2026);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(null);
        var old = failedMovieSource(12012L, tv, "云初令 历史来源", "unseasoned-failed");
        old.setFailureReason("Quark source target series directory could not be identified; scope=IDENTITY");
        var freshSame = discovery(12013L, tv.getId(), "QUARK", "云初令 重新收录来源", old.getOriginalUrl());
        var freshOther = discovery(12014L, tv.getId(), "QUARK", "云初令 新来源", "https://pan.quark.cn/s/unseasoned-new");
        arrangeMovieVariantSearch(tv, List.of(List.of(freshSame, freshOther)), List.of(), List.of(old));
        var client = installMovieDirectoryClient();
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unseasoned-history");
        assertEquals("1", resourceNumber(reply, freshOther.getTitle()));
        assertEquals("2", resourceNumber(reply, freshSame.getTitle()));
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void repeatedFirstSeasonFailuresGetOneProbeAndOnlyTheConfirmedMovieUrlIsHidden() {
        var tv = movie("tmdb_tv_92782", "惊奇少女", 2022);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(1);
        var valid = failedMovieSource(11848L, tv, "惊奇少女 4K 全6集", "real-episodes");
        var first = failedMovieSource(11847L, tv, "惊奇少女 旧版", "wrong-films");
        var second = failedMovieSource(11851L, tv, "惊奇少女 特效字幕版", "wrong-films");
        var fresh = discovery(11859L, tv.getId(), "QUARK", "惊奇少女 新收录错片", first.getOriginalUrl());
        String oldFailure = "Quark source has no explicit season 1 directory or verified episode scope";
        for (var source : List.of(valid, first, second)) source.setFailureReason(oldFailure);
        arrangeMovieVariantSearch(tv, List.of(List.of(valid, fresh, second)), List.of(), List.of(valid, first, second));
        var client = installMovieDirectoryClient();
        when(client.isUnrelatedMovieCollection(first.getOriginalUrl(), tv.getYear())).thenReturn(true);

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:recheck-repeated-episodes");

        assertTrue(reply.contains(valid.getTitle()), reply);
        assertFalse(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(second.getTitle()), reply);
        assertTrue(reply.contains("已跳过1条实际为电影合集"), reply);
        assertEquals(oldFailure, second.getFailureReason());
        verify(client).isUnrelatedMovieCollection(first.getOriginalUrl(), tv.getYear());
        org.mockito.Mockito.verifyNoMoreInteractions(client);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_CONFLICT", "READ_FAILED", "KNOWN_CONFLICT"})
    void historicalSeasonScopeErrorOnlyHidesTheSourceWhenThereIsAProvenConflict(String state) {
        var tv = movie("916Q", "三十九", 2022);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(1);
        var old = failedMovieSource(11857L, tv, "三十九 全12集", "episode-scope");
        boolean confirmed = "KNOWN_CONFLICT".equals(state);
        old.setFailureReason(confirmed ? "Quark source title does not match the target; evidence=movie_collection"
                : "Quark source has no explicit season 1 directory or verified episode scope");
        var fresh = discovery(11860L, tv.getId(), "QUARK", "三十九 更新高清版", old.getOriginalUrl());
        var other = discovery(11861L, tv.getId(), "QUARK", "三十九 其他版本", "https://pan.quark.cn/s/another-show-source");
        arrangeMovieVariantSearch(tv, List.of(List.of(fresh, other)), confirmed ? List.of(old) : List.of(),
                confirmed ? List.of() : List.of(old));
        var client = installMovieDirectoryClient();
        if ("READ_FAILED".equals(state))
            when(client.isUnrelatedMovieCollection(old.getOriginalUrl(), tv.getYear())).thenThrow(new IllegalStateException("timeout"));

        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unresolved-episode-" + state);

        assertEquals(!confirmed, reply.contains(fresh.getTitle()), reply);
        assertTrue(reply.contains(other.getTitle()), reply);
        if (!confirmed) {
            assertEquals("1", resourceNumber(reply, other.getTitle()));
            assertEquals("2", resourceNumber(reply, fresh.getTitle()));
            verify(client).isUnrelatedMovieCollection(old.getOriginalUrl(), tv.getYear());
        }
        org.mockito.Mockito.verifyNoMoreInteractions(client);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void annualAnimeMetadataKeepsAnUnresolvedNumberedCollectionAvailableForSelection() {
        var anime = movie("76pD", "牧神记 年番3", 2026);
        anime.setCategory("ac"); anime.setTmdbType(null); anime.setSeason(3);
        anime.setTitleEn("牧神记 第105-156集 / Tales of Qin Mu 3");
        var old = failedMovieSource(11792L, anime, "牧神记 年番3 【更新112集】【牧神记 (2024)】", "annual-numbered-source");
        old.setFailureReason("Quark source has no explicit season 3 directory or verified episode scope");
        arrangeMovieVariantSearch(anime, List.of(List.of(old)), List.of(), List.of(old));
        var client = installMovieDirectoryClient();

        String reply = service.buildSearchReply(anime.getTitleCn(), "qq:annual-numbered-choice");

        assertTrue(reply.contains(old.getTitle()), reply);
        assertFalse(reply.contains("第一季") || reply.contains("第1季"), reply);
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferRunnerService);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void historicalMovieDirectoryChecksAreBoundedToTwoUniqueSourcesPerSearch() {
        var film = brideWarsMovie();
        var first = failedMovieSource(11801L, film, "新娘大作战 旧目录一", "budget-one");
        var second = failedMovieSource(11802L, film, "新娘大作战 旧目录二", "budget-two");
        var third = failedMovieSource(11803L, film, "新娘大作战 未核第三目录", "budget-three");
        arrangeMovieVariantSearch(film, List.of(List.of(first, second, third)), List.of(), List.of(first, second, third));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(anyString(), eq(film.getTitleCn()), eq(film.getTitleEn()), any(), eq(2009), anyString(), any()))
                .thenThrow(new IllegalStateException("Quark source target movie directory could not be identified"));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:two-readonly-movie-checks");

        for (var source : List.of(first, second, third)) assertTrue(reply.contains(source.getTitle()), reply);
        assertEquals("3", resourceNumber(reply, third.getTitle()));
        assertNeutral(reply);
        verify(client, times(2)).resolveMovieShareUrl(anyString(), eq(film.getTitleCn()), eq(film.getTitleEn()), any(), eq(2009), anyString(), any());
        verify(client, never()).resolveMovieShareUrl(eq(third.getOriginalUrl()), any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CURRENT_AND_HISTORY", "OUTSIDE_CURRENT_THIRTY"})
    void aFreshDiscoveryInheritsTheSameUrlConfirmedFailureEvenWhenHashesOrCurrentRowsDiffer(String historyLocation) {
        var film = brideWarsMovie();
        var fresh = discovery(11810L, film.getId(), "QUARK", "新娘大作战 4K 新发现错误版本", "https://pan.quark.cn/s/reinserted-same-source");
        var history = discovery(11773L, film.getId(), "QUARK", fresh.getTitle(), fresh.getOriginalUrl());
        history.setOriginalUrlHash(null); history.setStatus("FAILED"); history.setFailureReason(movieYearConflict());
        var correct = discovery(11811L, film.getId(), "QUARK", "Bride Wars (2009) 同名正确版本", "https://pan.quark.cn/s/unique-correct-version");
        List<ResourceDiscoveryResult> initial = "CURRENT_AND_HISTORY".equals(historyLocation) ? List.of(fresh, history) : List.of(fresh);
        arrangeMovieVariantSearch(film, List.of(initial, initial, List.of(fresh, correct)), List.of(history), List.of());
        var client = installMovieDirectoryClient();

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:propagate-history-" + historyLocation);

        assertFalse(reply.contains(fresh.getTitle()), reply);
        assertTrue(reply.contains(correct.getTitle()), reply);
        assertEquals(List.of("新娘大作战 2009", "新娘大作战", "Bride Wars 2009"), discoveryKeywords());
        verify(discoveryResultService, org.mockito.Mockito.atLeastOnce()).listObjs(any(QueryWrapper.class));
        verify(discoveryResultService, org.mockito.Mockito.atLeastOnce()).listByIds(any(java.util.Collection.class));
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferRunnerService);
    }

    @Test
    void aFreshRowCannotBypassAnOlderUnresolvedFailureForTheSameSource() {
        var film = brideWarsMovie();
        var fresh = discovery(11820L, film.getId(), "QUARK", "新娘大作战 4K 同来源新记录", "https://pan.quark.cn/s/reinserted-generic");
        var old = failedMovieSource(11773L, film, fresh.getTitle(), "unused");
        old.setOriginalUrl(fresh.getOriginalUrl()); old.setOriginalUrlHash(null);
        var correct = discovery(11821L, film.getId(), "QUARK", "Bride Wars (2009) 后续正确来源", "https://pan.quark.cn/s/generic-replacement");
        arrangeMovieVariantSearch(film, List.of(List.of(fresh), List.of(fresh), List.of(fresh, correct)), List.of(), List.of(old));
        var client = installMovieDirectoryClient();
        when(client.resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId()))
                .thenThrow(new IllegalStateException(movieYearConflict()));

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:generic-history-before-fresh");

        assertFalse(reply.contains(fresh.getTitle()), reply);
        assertTrue(reply.contains(correct.getTitle()), reply);
        verify(client, times(1)).resolveMovieShareUrl(old.getOriginalUrl(), film.getTitleCn(), film.getTitleEn(), film.getAliases(), 2009, old.getTitle(), film.getTmdbId());
        assertEquals(3, discoveryKeywords().size());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService);
    }

    @Test
    void positiveDiscoveryCountersWithNoRowsStillContinueUntilTheEnglishYearVariant() {
        var film = brideWarsMovie();
        var correct = discovery(11830L, film.getId(), "QUARK", "Bride Wars (2009) 英文搜索命中", "https://pan.quark.cn/s/empty-then-english");
        arrangeMovieVariantSearch(film, List.of(List.of(), List.of(), List.of(correct)), List.of(), List.of());

        String reply = service.buildSearchReply(film.getTitleCn(), "qq:positive-counts-empty-rows");

        assertTrue(reply.contains(correct.getTitle()), reply);
        assertEquals(List.of("新娘大作战 2009", "新娘大作战", "Bride Wars 2009"), discoveryKeywords());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOLE", "HAS_REMAINING"})
    void aFreshConfirmedMovieFailureIsRemovedAndOnlyReplacementCandidatesAreSearched(String state) {
        var film = brideWarsMovie();
        var wrong = discovery(11840L, film.getId(), "QUARK", "新娘大作战 4K 待核验来源", "https://pan.quark.cn/s/fresh-selected-wrong");
        var remaining = discovery(11841L, film.getId(), "QUARK", "Bride Wars (2009) 剩余正确候选", "https://pan.quark.cn/s/fresh-selected-other");
        boolean sole = "SOLE".equals(state);
        arrangeMovieVariantSearch(film, sole ? List.of(List.of(wrong), List.of(wrong, remaining)) : List.of(List.of(wrong, remaining)), List.of(), List.of());
        when(discoveryResultService.getById(wrong.getId())).thenReturn(wrong);
        var transfer = new QuarkTransferTask(); transfer.setId(26690L); transfer.setMovieId(film.getId());
        transfer.setDiscoveryResultId(wrong.getId()); transfer.setStatus("PENDING");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(quarkTransferTaskService.getById(transfer.getId())).thenReturn(transfer);
        when(quarkTransferRunnerService.submitOne(transfer.getId())).thenAnswer(call -> {
            transfer.setStatus("FAILED"); transfer.setLastError(movieYearConflict());
            wrong.setStatus("FAILED"); wrong.setFailureReason(movieYearConflict());
            var result = new QuarkTransferRunResult(); result.setFailed(1); result.setErrors(List.of(movieYearConflict())); return result;
        });
        String user = "qq:fresh-confirmed-" + state;
        String prompt = service.buildSearchReply(film.getTitleCn(), user);
        String selectedNumber = resourceNumber(prompt, wrong.getTitle());

        String reply = service.buildSearchReply(selectedNumber, user);

        assertTrue(reply.contains("2009"), reply); assertNeutral(reply);
        assertTrue(reply.contains(remaining.getTitle()), reply);
        assertFalse(reply.contains(". " + wrong.getTitle()), reply);
        assertFalse(reply.contains("does not match"), reply);
        verify(quarkTransferRunnerService, times(1)).submitOne(transfer.getId());
        verify(resourceDiscoveryService, never()).ensureTransferTask(remaining.getId());
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService, quarkShareService);
        if (sole) {
            assertTrue(reply.contains("已继续搜索"), reply);
            assertEquals(2, discoveryKeywords().size());
        } else {
            assertTrue(reply.contains("剩余候选编号保持不变"), reply);
            assertEquals(resourceNumber(prompt, remaining.getTitle()), resourceNumber(reply, remaining.getTitle()));
            assertEquals(1, discoveryKeywords().size());
        }
        if (!sole) {
            org.mockito.Mockito.clearInvocations(quarkTransferRunnerService);
            String rejectedNumber = service.buildSearchReply(selectedNumber, user);
            assertTrue(rejectedNumber.contains("序号无效或已选择"), rejectedNumber);
            org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "DELETED_STATUS", "DELETED_AT"})
    void resourceSelectionStopsWhenTheSelectedMovieMetadataIsMissingOrDeleted(String state) {
        var film = brideWarsMovie();
        var choice = discovery(11850L, film.getId(), "QUARK", "Bride Wars (2009) 待选资源", "https://pan.quark.cn/s/removed-metadata");
        arrangeMovieVariantSearch(film, List.of(List.of(choice)), List.of(), List.of());
        String user = "qq:movie-metadata-retired-" + state;
        assertTrue(service.buildSearchReply(film.getTitleCn(), user).contains(choice.getTitle()));
        if ("MISSING".equals(state)) when(movieService.getById(film.getId())).thenReturn(null);
        else if ("DELETED_STATUS".equals(state)) film.setStatus("DELETED");
        else film.setDeletedAt(java.time.LocalDateTime.of(2026, 12, 12, 10, 0));
        org.mockito.Mockito.clearInvocations(resourceDiscoveryService, quarkTransferRunnerService);

        String reply = service.buildSearchReply("1", user);

        assertTrue(reply.contains("目标影片信息已失效"), reply);
        assertFalse(reply.contains("已提交"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    private MovieMetadata vampireMovie() {
        var film = movie("E4YG", "吸血鬼日记", 2007);
        film.setTitleEn("Vampire Diary"); film.setCategory("mv"); film.setTmdbType("movie"); film.setSeason(1);
        return film;
    }

    private MovieMetadata vampireSeason(int season, int year) {
        var tv = movie("gying_tv_vampire_s" + season, "吸血鬼日记 第" + (season == 1 ? "一" : "二") + "季", year);
        tv.setTitleEn("The Vampire Diaries Season " + season); tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(season);
        tv.setSeriesName(null); tv.setAliases(null);
        return tv;
    }

    private MovieMetadata pardonMovie() {
        var film = movie("tmdb_movie_1563608", "什么意思夫妇", 2026);
        film.setTitleEn("Mr. & Mrs. Pardon"); film.setCategory("mv"); film.setTmdbType("movie"); film.setSeason(1);
        film.setAliases(null);
        return film;
    }

    private String sameYearVideoTypeFailure(MovieMetadata movie) {
        return "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed="
                + movie.getYear() + "; target=" + movie.getYear() + "; evidence=video";
    }

    private MovieMetadata brideWarsMovie() {
        var film = movie("tmdb_movie_10521", "新娘大作战", 2009);
        film.setTitleEn("Bride Wars"); film.setCategory("mv"); film.setTmdbType("movie"); film.setSeason(1);
        return film;
    }

    private ResourceDiscoveryResult failedMovieSource(long id, MovieMetadata film, String title, String shareId) {
        var source = discovery(id, film.getId(), "QUARK", title, "https://pan.quark.cn/s/" + shareId);
        source.setStatus("FAILED"); source.setFailureReason("Quark source target movie directory could not be identified");
        return source;
    }

    private com.gying.movie.client.QuarkAutoSaveClient installMovieDirectoryClient() {
        var client = mock(com.gying.movie.client.QuarkAutoSaveClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quarkCollectionClient", client);
        org.mockito.Mockito.lenient().when(client.forQqTransfer(any())).thenReturn(client);
        return client;
    }

    private void arrangeMovieVariantSearch(MovieMetadata movie, List<List<ResourceDiscoveryResult>> batches,
            List<ResourceDiscoveryResult> confirmedHistory, List<ResourceDiscoveryResult> genericHistory) {
        resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        var step = new java.util.concurrent.atomic.AtomicInteger(-1);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(41990L));
        when(resourceDiscoveryService.runTask(41990L)).thenAnswer(call -> {
            step.incrementAndGet();
            var result = emptyDiscovery(41990L); result.setDuplicate(1); return result;
        });
        when(discoveryResultService.list(any(QueryWrapper.class))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            if (query.getSqlSegment().contains("failure_reason")) return genericHistory;
            return batches.get(Math.min(Math.max(step.get(), 0), batches.size() - 1));
        });
        when(discoveryResultService.listObjs(any(QueryWrapper.class))).thenReturn(
                confirmedHistory.stream().map(row -> (Object) row.getId()).toList());
        when(discoveryResultService.listByIds(any(java.util.Collection.class))).thenReturn(confirmedHistory);
    }

    private List<String> discoveryKeywords() {
        var requests = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService, org.mockito.Mockito.atLeastOnce()).enqueue(requests.capture());
        return requests.getAllValues().stream().map(ResourceDiscoveryRequest::getKeyword).toList();
    }

    private String candidateNumber(String prompt, String text) {
        return resourceNumber(prompt, text);
    }

    private String resourceNumber(String prompt, String text) {
        for (String line : prompt.split("\\R")) {
            var matcher = java.util.regex.Pattern.compile("^([1-9][0-9]*)\\. .*" + java.util.regex.Pattern.quote(text) + ".*$").matcher(line);
            if (matcher.matches()) return matcher.group(1);
        }
        throw new AssertionError("Missing numbered choice: " + text + " in " + prompt);
    }

    private String movieYearConflict() {
        return "Quark source movie year does not match the target; observed=2015; target=2009; evidence=directory,video";
    }

    private String mediaTypeConflict() {
        return "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed=2009; target=2007; evidence=source_title";
    }

    @ParameterizedTest
    @ValueSource(strings = {"中国大陆", "香港", "台湾", "澳门", "UNVERIFIED"})
    void qqTemporaryCandidatesIncludeDomesticAndUnverifiedQuarkWithoutWritingDuringSearch(String region) {
        var film = movie("domestic-provider-" + region, "产地路由测试", 2026);
        film.setRegions("UNVERIFIED".equals(region) ? null : List.of(region));
        var quark = discovery(33001L, film.getId(), "QUARK", "产地路由测试 夸克版本", "https://pan.quark.cn/s/domestic-source");
        var baidu = discovery(33002L, film.getId(), "BAIDU", "产地路由测试 百度版本", "https://pan.baidu.com/s/domestic-allowed");
        var xunlei = discovery(33003L, film.getId(), "XUNLEI", "产地路由测试 迅雷版本", "https://pan.xunlei.com/s/domestic-allowed");
        arrangeMovieVariantSearch(film, List.of(List.of(quark, baidu, xunlei)), List.of(), List.of());
        var client = installMovieDirectoryClient();
        String reply = service.buildSearchReply(film.getTitleCn(), "qq:domestic-provider-" + region);
        assertTrue(reply.contains(quark.getTitle()) && reply.contains(baidu.getTitle()) && reply.contains(xunlei.getTitle()), reply);
        assertNeutral(reply);
        var requests = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService, org.mockito.Mockito.atLeastOnce()).enqueue(requests.capture());
        for (var request : requests.getAllValues()) assertEquals(List.of("BAIDU", "XUNLEI", "QUARK", "GUANGYA"), request.getProviders());
        org.mockito.Mockito.verifyNoInteractions(client, quarkTransferTaskService, quarkTransferRunnerService, quarkShareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void existingDomesticOwnedQuarkLinksRemainSelectableWithoutChangingTheirHistory() {
        var film = movie("domestic-owned", "国产库存测试", 2026); film.setRegions(List.of("中国大陆"));
        var quark = link("QUARK", "国产库存测试 夸克库存", "https://pan.quark.cn/s/domestic-owned");
        quark.setMovieId(film.getId()); quark.setId(33011L); quark.setSource("RESOURCE_HUB");
        var xunlei = link("XUNLEI", "国产库存测试 迅雷库存", "https://pan.xunlei.com/s/domestic-owned");
        xunlei.setMovieId(film.getId()); xunlei.setId(33012L); xunlei.setSource("RESOURCE_HUB");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(quark, xunlei));
        when(panSouClient.checkLink(anyString())).thenAnswer(call -> new LinkCheckResult(call.getArgument(0), true, true, "ok"));
        String reply = service.buildSearchReply(film.getTitleCn(), "qq:domestic-owned");
        assertTrue(reply.contains(quark.getName()) && reply.contains(xunlei.getName()), reply);
        assertFalse(reply.contains("文件将于1分钟后清理"), reply);
        assertEquals("ACTIVE", quark.getStatus()); assertEquals("NORMAL", quark.getLinkStatus());
        verify(resourceDiscoveryService, never()).enqueue(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService);
    }

    @Test
    void aCachedQqSourceStaysSelectableAfterOriginMetadataBecomesDomestic() {
        var film = movie("cached-origin-change", "缓存产地测试", 2026);
        var first = discovery(33021L, film.getId(), "QUARK", "缓存产地测试 夸克版本一", "https://pan.quark.cn/s/cached-one");
        var second = discovery(33022L, film.getId(), "QUARK", "缓存产地测试 夸克版本二", "https://pan.quark.cn/s/cached-two");
        var baidu = discovery(33023L, film.getId(), "BAIDU", "缓存产地测试 百度版本", "https://pan.baidu.com/s/cached-allowed");
        arrangeMovieVariantSearch(film, List.of(List.of(first, second, baidu)), List.of(), List.of());
        when(discoveryResultService.getById(first.getId())).thenReturn(first);
        String user = "qq:cached-origin-change";
        String prompt = service.buildSearchReply(film.getTitleCn(), user);
        String baiduNumber = resourceNumber(prompt, baidu.getTitle());
        film.setRegions(List.of("中国大陆"));
        String reply = service.buildSearchReply(resourceNumber(prompt, first.getTitle()), user);
        assertTrue(reply.contains(first.getOriginalUrl()), reply);
        assertTrue(reply.contains(second.getTitle()), reply);
        assertEquals(baiduNumber, resourceNumber(reply, baidu.getTitle()));
        assertFalse(reply.contains("文件将于1分钟后清理"), reply);
        assertNeutral(reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void anExplicitQuarkFollowupForADomesticMovieKeepsTheRequestedProvider() {
        var film = movie("domestic-provider-request", "国产指定网盘测试", 2026); film.setRegions(List.of("中国大陆"));
        var quark = discovery(33031L, film.getId(), "QUARK", "国产指定网盘测试 夸克版", "https://pan.quark.cn/s/preference-source");
        var baidu = discovery(33032L, film.getId(), "BAIDU", "国产指定网盘测试 百度版", "https://pan.baidu.com/s/preference-allowed");
        arrangeMovieVariantSearch(film, List.of(List.of(quark, baidu)), List.of(), List.of());
        String user = "qq:domestic-provider-request";
        service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply("夸克", user);
        assertNeutral(reply);
        assertTrue(reply.contains(quark.getTitle()), reply);
        assertFalse(reply.contains(baidu.getTitle()), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, quarkTransferRunnerService, quarkShareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void cachedPagesPreserveCandidatesWhenOnlyOriginMetadataChanges() {
        var film = movie("domestic-cached-page", "国产翻页测试", 2026);
        var rows = new java.util.ArrayList<ResourceDiscoveryResult>();
        for (int i = 0; i < 12; i++) rows.add(discovery(33040L + i, film.getId(), i < 8 ? "QUARK" : "BAIDU",
                "国产翻页测试 版本" + i, i < 8 ? "https://pan.quark.cn/s/page-" + i : "https://pan.baidu.com/s/page-" + i));
        arrangeMovieVariantSearch(film, List.of(rows), List.of(), List.of());
        String user = "qq:domestic-cached-page";
        service.buildSearchReply(film.getTitleCn(), user);
        film.setRegions(List.of("中国大陆"));
        String reply = service.buildSearchReply("下一页", user);
        assertTrue(reply.contains(rows.get(7).getTitle()), reply);
        assertTrue(reply.contains("[百度]"), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, quarkTransferRunnerService, quarkShareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void originalLinkModeReturnsDomesticQuarkSourceAndPreservesItsPasswordWithoutAnyCloudWork() {
        var cleanup = mock(QqTransferCleanupService.class);
        service = qqServiceWithCleanup(cleanup);
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        var film = movie("original-domestic", "原链模式国产测试", 2025);
        film.setRegions(List.of("中国大陆"));
        var source = discovery(34001L, film.getId(), "QUARK", "原链模式国产测试 4K", "https://pan.quark.cn/s/OrIgIn?pwd=aB12");
        source.setSource("QQ_BOT_ORIGINAL_LINK"); source.setSourceRef("ORIGINAL:GYING:original-domestic");
        source.setCode("aB12"); source.setStatus("DUPLICATE");
        source.setShareUrl("https://pan.quark.cn/s/deleted-own-share");
        source.setResourceLinkId(94001L); source.setTaskId(94002L);
        var owned = link("QUARK", "过期自有库链接", source.getShareUrl());
        owned.setMovieId(film.getId()); owned.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(owned));
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(source), List.of(source));
        when(discoveryResultService.getById(source.getId())).thenReturn(source);
        var client = installMovieDirectoryClient();
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);

        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:raw-domestic");
        assertTrue(prompt.contains(source.getTitle()), prompt);
        assertFalse(prompt.contains("转存") || prompt.contains("账号") || prompt.contains("当前直接使用原始"), prompt);
        assertFalse(prompt.contains("禁止国产"), prompt);
        assertFalse(prompt.contains(owned.getName()) || prompt.contains(owned.getUrl()), prompt);
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), "qq:raw-domestic");
        assertTrue(reply.contains(source.getOriginalUrl()), reply);
        assertTrue(reply.contains("aB12"), reply);
        assertFalse(reply.contains(source.getShareUrl()), reply);
        var requests = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(requests.capture());
        assertEquals("QQ_BOT_ORIGINAL_LINK", requests.getValue().getSource());
        assertTrue(requests.getValue().getDeferTransfer());
        assertEquals(Set.of("QUARK", "BAIDU", "XUNLEI", "GUANGYA"), Set.copyOf(requests.getValue().getProviders()));
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService, quarkShareService,
                client, baidu, cleanup);
    }

    @Test
    void originalLinkModeReReadsASelectedDiscoveryAndNeverUsesCachedOwnedShareFields() {
        var film = movie("original-cached", "原链缓存切换测试", 2025);
        var source = discovery(34011L, film.getId(), "QUARK", "原链缓存切换测试 4K", "https://pan.quark.cn/s/old-source");
        source.setShareUrl("https://pan.quark.cn/s/cached-own-share");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:raw-cached");
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        var latest = discovery(source.getId(), film.getId(), "QUARK", source.getTitle(), "https://pan.quark.cn/s/latest-source?pwd=Ab12");
        latest.setShareUrl("https://pan.quark.cn/s/deleted-own-share");
        when(discoveryResultService.getById(source.getId())).thenReturn(latest);
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), "qq:raw-cached");
        assertTrue(reply.contains(latest.getOriginalUrl()), reply);
        assertFalse(reply.contains(source.getOriginalUrl()) || reply.contains(source.getShareUrl()) || reply.contains(latest.getShareUrl()), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, quarkTransferRunnerService, xunleiTransferTaskService,
                xunleiTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void enablingOriginalLinkModeRefreshesAnOwnedCachedChoiceInsteadOfRestoringOrReturningIt() {
        var film = movie("original-owned-cache", "原链自有候选测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        var owned = link("QUARK", "原链自有候选测试 旧库版本", "https://pan.quark.cn/s/retired-owned");
        owned.setMovieId(film.getId()); owned.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(owned));
        when(panSouClient.checkLink(owned.getUrl())).thenReturn(new LinkCheckResult(owned.getUrl(), true, true, "ok"));
        service.buildSearchReply(film.getTitleCn(), "qq:raw-owned-cache");
        String prompt = service.buildSearchReply("资源", "qq:raw-owned-cache");
        assertTrue(prompt.contains(owned.getName()), prompt);
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        var original = discovery(34021L, film.getId(), "QUARK", "原链自有候选测试 原始版本", "https://pan.quark.cn/s/refreshed-original");
        original.setSource("QQ_BOT_ORIGINAL_LINK");
        arrangeMovieVariantSearch(film, List.of(List.of(original)), List.of(), List.of());
        org.mockito.Mockito.clearInvocations(resourceLinkService, panSouClient, quarkShareService, quarkTransferTaskService);
        String reply = service.buildSearchReply(resourceNumber(prompt, owned.getName()), "qq:raw-owned-cache");
        assertFalse(reply.contains("转存") || reply.contains("账号") || reply.contains("资源模式已更新"), reply);
        assertTrue(reply.contains(original.getTitle()), reply);
        assertFalse(reply.contains(owned.getUrl()), reply);
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, panSouClient, quarkShareService,
                quarkTransferTaskService, quarkTransferRunnerService, xunleiTransferTaskService,
                xunleiTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void gyingSourcesArePrioritizedAndOtherSourcesRemainSelectable(boolean originalLinks) {
        var film = movie("gying-priority-" + originalLinks, "来源权重测试", 2025);
        var fallback = discovery(34031L, film.getId(), "QUARK", "来源权重测试 外部来源", "https://pan.quark.cn/s/fallback-source");
        fallback.setSource("PANSOU");
        var gying = discovery(34032L, film.getId(), "BAIDU", "来源权重测试 GYING来源", "https://pan.baidu.com/s/1GyingSource");
        gying.setSource(originalLinks ? "QQ_BOT_ORIGINAL_LINK" : "GYING");
        gying.setSourceRef(originalLinks ? "ORIGINAL:GYING:quality-source" : "quality-source");
        arrangeMovieVariantSearch(film, List.of(List.of(fallback, gying)), List.of(), List.of());
        if (originalLinks) {
            var config = mock(com.gying.movie.service.ISysConfigService.class); service.configureSearchLimits(config);
            when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        }
        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:gying-priority-" + originalLinks);
        assertTrue(prompt.contains(gying.getTitle()) && prompt.contains(fallback.getTitle()), prompt);
        assertEquals("1", resourceNumber(prompt, gying.getTitle()));
        assertEquals("2", resourceNumber(prompt, fallback.getTitle()));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService);
    }


    private void useDomesticOriginalLinksOnly() {
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        when(config.getConfigValue(anyString(), anyString())).thenAnswer(call ->
                "qq.bot.domestic_original_links_only".equals(call.getArgument(0)) ? "true" : call.getArgument(1));
        service.configureSearchLimits(config);
    }

    @ParameterizedTest
    @ValueSource(strings = {"中国大陆", "UNKNOWN"})
    void domesticOriginalLinksModeShowsOriginalQuarkWhileBypassingAllOwnedAndTransferWork(String region) {
        useDomesticOriginalLinksOnly();
        var film = movie("domestic-only-" + region, "国产原链测试", 2025);
        film.setRegions("UNKNOWN".equals(region) ? null : List.of(region));
        var original = discovery(35001L, film.getId(), "QUARK", "国产原链测试 原始来源", "https://pan.quark.cn/s/domestic-original?pwd=AB12");
        original.setSource("QQ_BOT_ORIGINAL_LINK"); original.setShareUrl("https://pan.quark.cn/s/deleted-owned");
        arrangeMovieVariantSearch(film, List.of(List.of(original)), List.of(), List.of());
        when(discoveryResultService.getById(original.getId())).thenReturn(original);
        String user = "qq:domestic-only-" + region;
        String prompt = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, original.getTitle()), user);
        assertTrue(reply.contains(original.getOriginalUrl()), reply);
        assertFalse(reply.contains(original.getShareUrl()), reply);
        var request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class); verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals("QQ_BOT_ORIGINAL_LINK", request.getValue().getSource());
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void domesticOriginalLinksModeKeepsForeignOwnedSharesAndNormalWorkflow() {
        useDomesticOriginalLinksOnly();
        var film = movie("foreign-owned-mode", "国外原链策略测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        var owned = link("QUARK", "国外原链策略测试 库存", "https://pan.quark.cn/s/foreign-owned");
        owned.setMovieId(film.getId()); owned.setSource("RESOURCE_HUB");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(owned));
        String reply = service.buildSearchReply(film.getTitleCn(), "qq:foreign-owned-mode");
        assertTrue(reply.contains(owned.getUrl()), reply); assertFalse(reply.contains("当前直接使用原始"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
    }

    @Test
    void explicitOriginalQuarkRequestForForeignMoviePersistsRawSelectionAndBypassesItsOwnedShare() {
        useDomesticOriginalLinksOnly();
        var film = movie("foreign-explicit-original", "国外指定原链测试", 2025);
        var original = discovery(35011L, film.getId(), "QUARK", "国外指定原链测试 原始版", "https://pan.quark.cn/s/foreign-original?pwd=AbCD");
        original.setSource("QQ_BOT_ORIGINAL_LINK"); original.setShareUrl("https://pan.quark.cn/s/foreign-owned");
        arrangeMovieVariantSearch(film, List.of(List.of(original)), List.of(), List.of());
        when(discoveryResultService.getById(original.getId())).thenReturn(original);
        String user = "qq:foreign-explicit-original";
        String prompt = service.buildSearchReply(film.getTitleCn() + " 原始夸克链接", user);
        assertTrue(prompt.contains(original.getTitle()), prompt);
        String reply = service.buildSearchReply(resourceNumber(prompt, original.getTitle()), user);
        assertTrue(reply.contains(original.getOriginalUrl()), reply);
        assertFalse(reply.contains(original.getShareUrl()), reply);
        var request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class); verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals("QQ_BOT_ORIGINAL_LINK", request.getValue().getSource());
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESOURCE_HUB", "ADMIN_MANUAL"})
    void disabledQuarkBackupHidesExistingSharesBoundToSecondAccountWithoutRebindingOrRestoring(String provenance) {
        if ("ADMIN_MANUAL".equals(provenance)) useTemporaryLibraryService();
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        when(config.getConfigValue(anyString(), anyString())).thenAnswer(call ->
                "qq.bot.quark_backup_enabled".equals(call.getArgument(0)) ? "false" : call.getArgument(1));
        service.configureSearchLimits(config);
        var film = movie("foreign-second-share", "国外第二账号库存测试", 2025);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(film));
        var owned = link("QUARK", "国外第二账号库存测试 第二账号", "https://pan.quark.cn/s/second-owned");
        owned.setMovieId(film.getId()); owned.setSource(provenance); owned.setId(35021L);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(owned));
        var discovery = discovery(35022L, film.getId(), "QUARK", film.getTitleCn(), "https://pan.quark.cn/s/original");
        when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(discovery);
        var task = new QuarkTransferTask(); task.setRequestPayload("{\"quark_account_id\":\"" + "b".repeat(64) + "\"}");
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        var client = installMovieDirectoryClient(); when(client.getConfiguredAccountIds()).thenReturn(List.of("a".repeat(64), "b".repeat(64)));
        String reply = service.buildSearchReply(film.getTitleCn(), "qq:foreign-second-share");
        assertFalse(reply.contains(owned.getUrl()) || reply.contains(owned.getName()), reply);
        assertEquals("{\"quark_account_id\":\"" + "b".repeat(64) + "\"}", task.getRequestPayload());
        verify(quarkTransferTaskService, never()).updateById(any(QuarkTransferTask.class));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, panSouClient);
    }


    @ParameterizedTest
    @ValueSource(strings = {"QUARK", "BAIDU"})
    void foreignAccountFailureReturnsOriginalUrlWithoutExposingAccountOrTransferDetails(String provider) {
        var film = movie("account-fallback-" + provider, "国外链接兜底测试", 2025);
        var original = discovery(36001L, film.getId(), provider, "国外链接兜底测试 4K",
                "QUARK".equals(provider) ? "https://pan.quark.cn/s/original-fallback?pwd=Ab12" : "https://pan.baidu.com/s/1OriginalFallback?pwd=Ab12");
        original.setShareUrl("QUARK".equals(provider) ? "https://pan.quark.cn/s/deleted-own" : "https://pan.baidu.com/s/1DeletedOwn");
        arrangeMovieVariantSearch(film, List.of(List.of(original)), List.of(), List.of());
        when(discoveryResultService.getById(original.getId())).thenReturn(original);
        if ("QUARK".equals(provider)) {
            var task = new QuarkTransferTask(); task.setId(36002L); task.setStatus("PENDING");
            when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
            when(quarkTransferRunnerService.submitOne(task.getId())).thenThrow(new IllegalStateException("QUARK_ACCOUNT_LOGIN_EXPIRED"));
        } else {
            var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
            when(baidu.select(original.getId(), "qq:account-fallback-" + provider)).thenReturn(
                    new BaiduTemporaryTransferService.SelectionResult(null, "LOGIN_REQUIRED", null, null));
        }
        String user = "qq:account-fallback-" + provider;
        String prompt = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, original.getTitle()), user);
        assertTrue(reply.contains(original.getOriginalUrl()), reply);
        assertFalse(reply.contains(original.getShareUrl()), reply);
        assertFalse(reply.contains("文件将于1分钟后清理"), reply);
        for (String hidden : List.of("账号", "账户", "转存", "自有", "AI辅助", "LOGIN", "ACCOUNT", "原始")) {
            assertFalse(prompt.contains(hidden), prompt); assertFalse(reply.contains(hidden), reply);
        }
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService, quarkShareService);
    }

    @Test
    void unavailableOriginalUrlProducesNeutralMessageWithoutRetryingOrLeakingAccountFailure() {
        var film = movie("account-fallback-missing", "无链接兜底测试", 2025);
        var original = discovery(36011L, film.getId(), "BAIDU", "无链接兜底测试 4K", "https://pan.baidu.com/s/1MissingSource");
        arrangeMovieVariantSearch(film, List.of(List.of(original)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        when(baidu.select(original.getId(), "qq:account-fallback-missing")).thenThrow(new IllegalStateException("ACCOUNT_CHANGED"));
        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:account-fallback-missing");
        when(discoveryResultService.getById(original.getId())).thenReturn(null);
        String reply = service.buildSearchReply(resourceNumber(prompt, original.getTitle()), "qq:account-fallback-missing");
        assertTrue(reply.startsWith("暂未找到可用链接，请选择其他资源"), reply); assertNeutral(reply);
        org.mockito.Mockito.verifyNoInteractions(resourceHubPublishService, quarkShareService, quarkTransferRunnerService, xunleiTransferRunnerService);
    }

    @Test
    void allDistinctGyingCandidatesAcrossDatabasePagesRemainAvailableBeforeBackupSources() {
        var film = movie("full-gying-selected-id", "完整分页召回测试", 2025);
        var rows = new java.util.ArrayList<ResourceDiscoveryResult>();
        for (int n = 1; n <= 65; n++) {
            var row = discovery(37000L + n, film.getId(), "BAIDU", "完整分页召回测试 版本" + n,
                    "https://pan.baidu.com/s/1FullPage" + n);
            row.setSource(n <= 41 ? "GYING" : "PANSOU");
            if (n == 31) row.setStatus("DUPLICATE");
            if (n == 32) { row.setStatus("IGNORED"); row.setFailureReason("QQ 群临时转存已按计划清理"); }
            rows.add(row);
        }
        arrangeMovieVariantSearch(film, List.of(rows), List.of(), List.of());
        when(discoveryResultService.list(any(QueryWrapper.class))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            if (sql.contains("failure_reason")) return List.of();
            var offset = java.util.regex.Pattern.compile("OFFSET ([0-9]+)").matcher(sql);
            int from = offset.find() ? Integer.parseInt(offset.group(1)) : 0;
            return rows.subList(Math.min(from, rows.size()), Math.min(from + 30, rows.size()));
        });
        String user = "qq:full-gying-selected-id";
        var shown = new java.util.LinkedHashSet<String>();
        String reply = service.buildSearchReply(film.getTitleCn(), user);
        for (int page = 1; page <= 7; page++) {
            assertTrue(reply.contains("当前第 " + page + "/7 页"), reply);
            for (String line : reply.split("\\R")) if (line.matches("[1-9][0-9]*\\. .*")) shown.add(line.replaceFirst("^[0-9]+\\. ", ""));
            if (page < 7) reply = service.buildSearchReply("下一页", user);
        }
        assertEquals(65, shown.size());
        assertTrue(reply.contains(rows.get(64).getTitle()), reply);
        var requests = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(requests.capture());
        assertEquals(film.getId(), requests.getValue().getMovieId());
        assertEquals(300, requests.getValue().getMaxResults());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, xunleiTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void aCleanedQuarkTaskGetsANewTemporaryTaskWithoutReusingTheOldShareOrChangingHistory() {
        var cleanup = mock(QqTransferCleanupService.class);
        var withCleanup = qqServiceWithCleanup(cleanup);
        var source = discovery(37101L, "selected-same-movie", "QUARK", "已清理来源", "https://pan.quark.cn/s/reusable-source");
        var old = new QuarkTransferTask(); old.setId(37102L); old.setStatus("SUBMITTED");
        old.setDiscoveryResultId(source.getId()); old.setMovieId(source.getMovieId());
        old.setSavedPath("/GYing QQ Temp/quark-37102"); old.setShareUrl("https://pan.quark.cn/s/cleaned-old-share");
        old.setRequestPayload(QqTransferMarker.quarkPayload(old.getSavedPath()));
        String marker = old.getRequestPayload();
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(old);
        when(cleanup.isQuarkTaskExpiredOrCleaned(old.getId())).thenReturn(true);
        when(quarkTransferTaskService.save(any(QuarkTransferTask.class))).thenAnswer(call -> {
            ((QuarkTransferTask) call.getArgument(0)).setId(37103L); return true;
        });
        QuarkTransferTask fresh = org.springframework.test.util.ReflectionTestUtils.invokeMethod(withCleanup, "findOrCreateQqQuarkTask", source);
        org.junit.jupiter.api.Assertions.assertNotSame(old, fresh);
        assertEquals(37103L, fresh.getId()); assertEquals("PENDING", fresh.getStatus());
        assertEquals(null, fresh.getShareUrl()); assertEquals(source.getOriginalUrl(), fresh.getOriginalUrl());
        assertEquals("SUBMITTED", old.getStatus()); assertEquals(marker, old.getRequestPayload());
        assertEquals("https://pan.quark.cn/s/cleaned-old-share", old.getShareUrl());
        verify(cleanup).prepareTemporaryTask(fresh);
        verify(quarkTransferTaskService, never()).updateById(old);
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
    }

    @Test
    void aOneMinuteNoticeRequiresAnActualScheduledQuarkCleanupAndNeverAppliesToOtherProviders() {
        var cleanup = mock(QqTransferCleanupService.class); service = qqServiceWithCleanup(cleanup);
        var quark = link("QUARK", "已安排清理", "https://pan.quark.cn/s/one-minute-own"); quark.setId(37201L);
        String absent = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "quarkCleanupNotice", 37202L, quark);
        assertEquals("", absent);
        when(cleanup.scheduledExpiresAtForDiscovery(37202L, quark.getId())).thenReturn(java.time.LocalDateTime.now().plusMinutes(1));
        String scheduled = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "quarkCleanupNotice", 37202L, quark);
        assertEquals("\n文件将于1分钟后清理，请及时保存", scheduled);
        var source = link("BAIDU", "原分享", "https://pan.baidu.com/s/1Source"); source.setId(37203L);
        String other = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "quarkCleanupNotice", 37202L, source);
        assertEquals("", other);
    }

    @Test
    void baiduConfirmedTemporaryShareHasTheOneMinuteNoticeAndItsOwnLink() {
        var film = movie("baidu-one-minute-reply", "临时链接提示测试", 2025);
        var source = discovery(37301L, film.getId(), "BAIDU", "临时链接提示测试 百度", "https://pan.baidu.com/s/1Source");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        var owned = link("BAIDU", source.getTitle(), "https://pan.baidu.com/s/1NewOwnShare");
        when(baidu.select(source.getId(), "qq:baidu-one-minute")).thenReturn(new BaiduTemporaryTransferService.SelectionResult(
                owned, "SUCCEEDED", 37302L, java.time.LocalDateTime.now().plusMinutes(1)));
        String prompt = service.buildSearchReply(film.getTitleCn(), "qq:baidu-one-minute");
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), "qq:baidu-one-minute");
        assertTrue(reply.contains(owned.getUrl()), reply);
        assertTrue(reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertFalse(reply.contains(source.getOriginalUrl()), reply);
        assertNeutral(reply);
    }


    @Test
    void qqGuangyaPreferenceSelectsOnlyTheOriginalSourceWithoutCloudWrites() {
        var cleanup = mock(QqTransferCleanupService.class); service = qqServiceWithCleanup(cleanup);
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        var film = movie("guangya-original-film", "光鸭原链接口测试", 2025);
        film.setTmdbType("movie");
        var source = discovery(38101L, film.getId(), "GUANGYA", "光鸭原链接口测试 4K 中文字幕",
                "https://www.guangyapan.com/s/original-guangya-source");
        source.setSource("PANSOU"); source.setCode("Gy12");
        source.setShareUrl("https://www.guangyapan.com/s/retired-owned-guangya-source");
        source.setTaskId(38102L); source.setResourceLinkId(38103L);
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        var directories = installMovieDirectoryClient();
        String user = "qq:guangya-original-film";

        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String filtered = service.buildSearchReply("光鸭网盘", user);
        assertTrue(initial.contains(source.getTitle()) && initial.contains("[光鸭]"), initial);
        assertTrue(filtered.contains(source.getTitle()) && filtered.contains("[光鸭]"), filtered);
        assertFalse(filtered.contains("暂不支持") || filtered.contains("没有光鸭"), filtered);
        assertNeutral(filtered);

        String selected = service.buildSearchReply(resourceNumber(filtered, source.getTitle()), user);
        assertTrue(selected.contains(source.getOriginalUrl()) && selected.contains("Gy12"), selected);
        assertFalse(selected.contains(source.getShareUrl()), selected);
        assertFalse(selected.contains("文件将于1分钟后清理"), selected);
        assertNeutral(selected);
        verify(discoveryResultService, times(2)).getById(source.getId());
        var request = ArgumentCaptor.forClass(ResourceDiscoveryRequest.class);
        verify(resourceDiscoveryService).enqueue(request.capture());
        assertEquals("QQ_BOT", request.getValue().getSource());
        assertTrue(request.getValue().getDeferTransfer());
        assertEquals(Set.of("QUARK", "BAIDU", "XUNLEI", "GUANGYA"), Set.copyOf(request.getValue().getProviders()));
        assertNoGuangyaCloudWork(baidu, cleanup, directories);
    }

    @Test
    void qqGuangyaRawCandidatesSurviveProviderCacheSwitchesWithoutRediscovery() {
        var cleanup = mock(QqTransferCleanupService.class); service = qqServiceWithCleanup(cleanup);
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        var film = movie("guangya-cached-film", "光鸭缓存偏好测试", 2025);
        var first = discovery(38201L, film.getId(), "GUANGYA", "光鸭缓存偏好测试 光鸭第一版",
                "https://www.guangyapan.com/s/cached-guangya-one");
        var second = discovery(38202L, film.getId(), "GUANGYA", "光鸭缓存偏好测试 光鸭第二版",
                "https://www.guangyapan.com/s/cached-guangya-two");
        first.setSource("PANSOU"); second.setSource("PANSOU");
        var quark = discovery(38203L, film.getId(), "QUARK", "光鸭缓存偏好测试 夸克版",
                "https://pan.quark.cn/s/cached-quark-source");
        arrangeMovieVariantSearch(film, List.of(List.of(first, second, quark)), List.of(), List.of());
        var directories = installMovieDirectoryClient();
        String user = "qq:guangya-cached-film";

        String initial = service.buildSearchReply(film.getTitleCn(), user);
        assertTrue(initial.contains(first.getTitle()) && initial.contains(second.getTitle()) && initial.contains(quark.getTitle()), initial);
        String onlyQuark = service.buildSearchReply("夸克", user);
        assertTrue(onlyQuark.contains(quark.getTitle()), onlyQuark);
        assertFalse(onlyQuark.contains(first.getTitle()) || onlyQuark.contains(second.getTitle()), onlyQuark);
        String onlyGuangya = service.buildSearchReply("光鸭云盘", user);
        assertTrue(onlyGuangya.contains(first.getTitle()) && onlyGuangya.contains(second.getTitle()) && onlyGuangya.contains("[光鸭]"), onlyGuangya);
        assertFalse(onlyGuangya.contains(quark.getTitle()), onlyGuangya);
        String all = service.buildSearchReply("资源", user);
        assertTrue(all.contains(first.getTitle()) && all.contains(second.getTitle()) && all.contains(quark.getTitle()), all);
        String again = service.buildSearchReply("guangya", user);
        assertTrue(again.contains(first.getTitle()) && again.contains(second.getTitle()), again);
        assertFalse(again.contains(quark.getTitle()) || again.contains("文件将于1分钟后清理"), again);
        verify(resourceDiscoveryService).enqueue(any(ResourceDiscoveryRequest.class));
        assertNoGuangyaCloudWork(baidu, cleanup, directories);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void qqGuangyaListsRejectBadHostsAndConfirmedExpiredSources(boolean originalOnly) {
        var cleanup = mock(QqTransferCleanupService.class); service = qqServiceWithCleanup(cleanup);
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        if (originalOnly) {
            var config = mock(com.gying.movie.service.ISysConfigService.class); service.configureSearchLimits(config);
            when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        }
        var film = movie("guangya-safe-film-" + originalOnly, "光鸭安全筛选测试", 2025);
        var good = discovery(38301L, film.getId(), "GUANGYA", "光鸭安全筛选测试 可用版",
                "https://www.guangyapan.com/s/good-guangya-source");
        var expired = discovery(38302L, film.getId(), "GUANGYA", "光鸭安全筛选测试 已失效版",
                "https://www.guangyapan.com/s/expired-guangya-source");
        expired.setStatus("FAILED"); expired.setFailureReason("分享地址已失效");
        var unsafe = discovery(38303L, film.getId(), "GUANGYA", "光鸭安全筛选测试 伪造域名版",
                "https://www.guangyapan.com.evil.test/s/unsafe-source");
        var wrongMovie = discovery(38304L, film.getId(), "GUANGYA", "另一部影片",
                "https://www.guangyapan.com/s/wrong-movie-source");
        wrongMovie.setStatus("FAILED"); wrongMovie.setFailureReason("Resource title does not match movie title");
        arrangeMovieVariantSearch(film, List.of(List.of(good, expired, unsafe, wrongMovie)), List.of(), List.of());
        var directories = installMovieDirectoryClient();
        String user = "qq:guangya-safe-film-" + originalOnly;

        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String filtered = service.buildSearchReply("光鸭", user);
        for (String reply : List.of(initial, filtered)) {
            assertTrue(reply.contains(good.getTitle()) && reply.contains("[光鸭]"), reply);
            assertFalse(reply.contains(expired.getTitle()) || reply.contains(unsafe.getTitle()) || reply.contains(wrongMovie.getTitle()), reply);
            assertFalse(reply.contains("evil.test") || reply.contains("文件将于1分钟后清理"), reply);
        }
        assertNoGuangyaCloudWork(baidu, cleanup, directories);
    }

    @Test
    void qqGuangyaSelectionRechecksTheCurrentSourceAndKeepsAnotherValidChoice() {
        var cleanup = mock(QqTransferCleanupService.class); service = qqServiceWithCleanup(cleanup);
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        var film = movie("guangya-current-source", "光鸭选择复核测试", 2025);
        var first = discovery(38401L, film.getId(), "GUANGYA", "光鸭选择复核测试 第一版",
                "https://www.guangyapan.com/s/first-guangya-source");
        var second = discovery(38402L, film.getId(), "GUANGYA", "光鸭选择复核测试 第二版",
                "https://www.guangyapan.com/s/second-guangya-source");
        first.setSource("PANSOU"); second.setSource("PANSOU"); second.setCode("Gs12");
        arrangeMovieVariantSearch(film, List.of(List.of(first, second)), List.of(), List.of());
        var directories = installMovieDirectoryClient();
        String user = "qq:guangya-current-source";
        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String firstNumber = resourceNumber(initial, first.getTitle());
        first.setOriginalUrl("https://evil.test/s/replaced-guangya-source");
        first.setStatus("FAILED"); first.setFailureReason("分享地址已失效");

        String refreshed = service.buildSearchReply(firstNumber, user);
        assertTrue(refreshed.contains(second.getTitle()), refreshed);
        assertFalse(refreshed.contains(first.getTitle()) || refreshed.contains(first.getOriginalUrl()), refreshed);
        String selected = service.buildSearchReply(resourceNumber(refreshed, second.getTitle()), user);
        assertTrue(selected.contains(second.getOriginalUrl()) && selected.contains("Gs12"), selected);
        assertFalse(selected.contains("文件将于1分钟后清理"), selected);
        assertNeutral(selected);
        verify(discoveryResultService).getById(first.getId());
        verify(discoveryResultService, times(2)).getById(second.getId());
        assertNoGuangyaCloudWork(baidu, cleanup, directories);
    }

    @Test
    void qqBroadFranchiseFiltersAliasOnlyTitlesBeforeTheyConsumeCandidateSlots() {
        List<MovieSearchCandidate> gying = ringGyingRecallCandidates();
        List<MovieMetadata> local = ringLocalRecallCandidatesWithAliasOnlyHobbits();
        when(movieService.list(any(QueryWrapper.class))).thenReturn(local);
        var remote = new java.util.ArrayList<MovieSearchCandidate>();
        remote.add(new MovieSearchCandidate(901L, "movie", "霍比特人：意外之旅", "The Hobbit: An Unexpected Journey", 2012, 999));
        remote.add(new MovieSearchCandidate(902L, "movie", "霍比特人：史矛革之战", "The Hobbit: The Desolation of Smaug", 2013, 998));
        remote.add(new MovieSearchCandidate(903L, "movie", "指环王动画版", null, 1978, 180));
        remote.add(new MovieSearchCandidate(904L, "movie", "指环王：猎捕咕噜", null, 2027, 179));
        remote.add(new MovieSearchCandidate(905L, "movie", "指环王：故事之外", null, 2028, 178));
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("指环王", 10)).thenReturn(remote);
        var gyingWithAliasOnly = new java.util.ArrayList<>(gying);
        gyingWithAliasOnly.add(new MovieSearchCandidate(null, "movie", "霍比特人：五军之战", "The Hobbit: The Battle of the Five Armies",
                2014, 1000, "GYING", "movie", "alias-only-hobbit", null));
        when(gyingSourceWorkflowService.suggestCandidates("指环王", 10)).thenReturn(gyingWithAliasOnly);

        String reply = service.buildSearchReply("指环王", "qq:lotr-alias-quota");

        assertEquals(10L, java.util.regex.Pattern.compile("(?m)^[0-9]+[.] (?:电影|剧集) ").matcher(reply).results().count(), reply);
        assertFalse(reply.contains("霍比特人"), reply);
        for (MovieSearchCandidate candidate : gying) {
            assertTrue(reply.contains(candidate.getTitle() + " (" + candidate.getYear() + ") [GYING]"), reply);
        }
        assertTrue(reply.contains("指环王动画版 (1978)") && reply.contains("指环王：猎捕咕噜 (2027)")
                && reply.contains("指环王：故事之外 (2028)"), reply);
        assertTrue(reply.contains("剧集 指环王：力量之戒 第一季 (2022)") && reply.contains("剧集 指环王：力量之戒 第二季 (2024)")
                && reply.contains("剧集 指环王：力量之戒 第三季 (2026)"), reply);
        verify(resourceDiscoveryService, never()).enqueue(any());
        verify(tmdbMetadataSyncService, never()).syncSelectedCandidate(any());
        verify(gyingSourceWorkflowService, never()).ensureMovieMetadata(anyString(), anyString());
    }

    @Test
    void qqBroadFranchiseKeepsLocalSeasonsWhenBothRemoteMetadataSourcesFail() {
        when(movieService.list(any(QueryWrapper.class))).thenReturn(ringLocalRecallCandidatesWithAliasOnlyHobbits());
        when(tmdbMetadataSyncService.searchCandidatesByKeyword("指环王", 10))
                .thenThrow(new IllegalStateException("TMDB temporarily unavailable"));
        when(gyingSourceWorkflowService.suggestCandidates("指环王", 10))
                .thenThrow(new IllegalStateException("GYING temporarily unavailable"));

        String reply = service.buildSearchReply("指环王", "qq:lotr-remote-unavailable");

        assertEquals(7L, java.util.regex.Pattern.compile("(?m)^[0-9]+[.] (?:电影|剧集) ").matcher(reply).results().count(), reply);
        assertTrue(reply.contains("剧集 指环王：力量之戒 第一季 (2022)") && reply.contains("剧集 指环王：力量之戒 第二季 (2024)")
                && reply.contains("剧集 指环王：力量之戒 第三季 (2026)"), reply);
        assertFalse(reply.contains("霍比特人") || reply.contains("没有找到可信影片元数据"), reply);
        verify(tmdbMetadataSyncService).searchCandidatesByKeyword("指环王", 10);
        verify(gyingSourceWorkflowService).suggestCandidates("指环王", 10);
        verify(resourceDiscoveryService, never()).enqueue(any());
        verify(tmdbMetadataSyncService, never()).syncSelectedCandidate(any());
    }

    private List<MovieSearchCandidate> ringGyingRecallCandidates() {
        return List.of(
                new MovieSearchCandidate(null, "movie", "指环王", null, 1978, 200, "GYING", "movie", "lotr-animation", null),
                new MovieSearchCandidate(null, "movie", "指环王1：护戒使者", null, 2001, 199, "GYING", "movie", "lotr-film-one", null),
                new MovieSearchCandidate(null, "movie", "指环王2：双塔奇兵", null, 2002, 198, "GYING", "movie", "lotr-film-two", null),
                new MovieSearchCandidate(null, "movie", "指环王3：王者无敌", null, 2003, 197, "GYING", "movie", "lotr-film-three", null),
                new MovieSearchCandidate(84773L, "tv", "指环王：力量之戒 第一季", null, 2022, 100, "GYING", "tv", "lotr-season-one", null),
                new MovieSearchCandidate(84773L, "tv", "指环王：力量之戒 第二季", null, 2024, 99, "GYING", "tv", "lotr-season-two", null),
                new MovieSearchCandidate(84773L, "tv", "指环王：力量之戒 第三季", null, 2026, 98, "GYING", "tv", "lotr-season-three", null));
    }

    private List<MovieMetadata> ringLocalRecallCandidatesWithAliasOnlyHobbits() {
        var local = new java.util.ArrayList<MovieMetadata>();
        for (MovieSearchCandidate candidate : ringGyingRecallCandidates()) {
            var row = movie("local-" + candidate.getSourceId(), candidate.getTitle(), candidate.getYear());
            row.setTmdbType(candidate.getMediaType()); row.setCategory(candidate.getMediaType());
            row.setTmdbId(candidate.getTmdbId() == null ? 1000L + local.size() : candidate.getTmdbId());
            if ("tv".equals(candidate.getMediaType())) {
                row.setSeriesName("指环王：力量之戒"); row.setSeason(local.size() - 3);
            }
            local.add(row);
        }
        String[] titles = {"霍比特人：意外之旅", "霍比特人：史矛革之战", "霍比特人：五军之战"};
        for (int i = 0; i < titles.length; i++) {
            var row = movie("local-hobbit-" + i, titles[i], 2012 + i);
            row.setTmdbType("movie"); row.setCategory("movie"); row.setTmdbId(2000L + i);
            row.setAliases("指环王前传,指环王系列");
            local.add(row);
        }
        return local;
    }

    @Test
    void qqGuangyaConfirmedTemporaryShareReturnsOwnedLinkWithFixedCleanupNotice() {
        var nativeTransfers = mock(GuangyaTemporaryTransferService.class);
        service.configureGuangyaSearch(nativeTransfers);
        var film = movie("guangya-temporary-ready", "光鸭临时分享测试", 2025);
        film.setTmdbType("movie");
        var source = discovery(40101L, film.getId(), "GUANGYA", "光鸭临时分享测试 4K 中文字幕",
                "https://www.guangyapan.com/s/test-original-ready");
        source.setSource("PANSOU");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        var owned = link("GUANGYA", "光鸭临时分享测试 4K 中文字幕", "https://www.guangyapan.com/s/test-owned-ready");
        owned.setMovieId(film.getId()); owned.setCode("Gt12");
        when(nativeTransfers.select(eq(source.getId()), anyString())).thenReturn(
                new GuangyaTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 40102L,
                        java.time.LocalDateTime.now().plusMinutes(1)));
        String user = "qq:guangya-native-ready";
        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(initial, source.getTitle()), user);
        assertTrue(reply.contains(owned.getUrl()) && reply.contains("Gt12"), reply);
        assertTrue(reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertFalse(reply.contains(source.getOriginalUrl()) || reply.contains("账号"), reply);
        verify(nativeTransfers).select(source.getId(), user);
        verify(resourceLinkService, never()).save(any(ResourceLink.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING_SHARE", "GUANGYA_NOT_READY", "GUANGYA_AUTH_UNAVAILABLE"})
    void qqGuangyaUnavailableTemporaryFlowFallsBackToCurrentSourceWithoutInternalReasons(String status) {
        var nativeTransfers = mock(GuangyaTemporaryTransferService.class);
        service.configureGuangyaSearch(nativeTransfers);
        var film = movie("guangya-temporary-fallback", "光鸭临时兜底测试", 2025);
        var source = discovery(40201L, film.getId(), "GUANGYA", "光鸭临时兜底测试 4K 中文字幕",
                "https://www.guangyapan.com/s/test-original-fallback");
        source.setSource("PANSOU"); source.setCode("Gf12");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        when(nativeTransfers.select(eq(source.getId()), anyString())).thenReturn(
                new GuangyaTemporaryTransferService.SelectionResult(null, status, 40202L, null));
        String user = "qq:guangya-native-fallback";
        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(initial, source.getTitle()), user);
        assertTrue(reply.contains(source.getOriginalUrl()) && reply.contains("Gf12"), reply);
        assertFalse(reply.contains(status) || reply.contains("账号") || reply.contains("文件将于1分钟后清理"), reply);
    }

    @Test
    void qqGuangyaExpiredTemporaryShareFallsBackWithoutCleanupPromise() {
        var nativeTransfers = mock(GuangyaTemporaryTransferService.class);
        service.configureGuangyaSearch(nativeTransfers);
        var film = movie("guangya-temporary-expired", "光鸭已清理测试", 2025);
        var source = discovery(40301L, film.getId(), "GUANGYA", "光鸭已清理测试",
                "https://www.guangyapan.com/s/test-original-expired");
        source.setSource("PANSOU");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        var owned = link("GUANGYA", "光鸭已清理测试", "https://www.guangyapan.com/s/test-owned-expired");
        when(nativeTransfers.select(eq(source.getId()), anyString())).thenReturn(
                new GuangyaTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 40302L,
                        java.time.LocalDateTime.now().minusSeconds(1)));
        String user = "qq:guangya-native-expired";
        String initial = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(initial, source.getTitle()), user);
        assertTrue(reply.contains(source.getOriginalUrl()), reply);
        assertFalse(reply.contains(owned.getUrl()) || reply.contains("文件将于1分钟后清理"), reply);
    }

    @Test
    void qqGuangyaOriginalModeSkipsNativeServiceEvenWhenReady() {
        var nativeTransfers = mock(GuangyaTemporaryTransferService.class);
        service.configureGuangyaSearch(nativeTransfers);
        var film = movie("guangya-temporary-original", "光鸭原始要求测试", 2025);
        var source = discovery(40401L, film.getId(), "GUANGYA", "光鸭原始要求测试",
                "https://www.guangyapan.com/s/test-original-explicit");
        source.setSource("PANSOU");
        arrangeMovieVariantSearch(film, List.of(List.of(source)), List.of(), List.of());
        String user = "qq:guangya-native-original";
        String initial = service.buildSearchReply(film.getTitleCn(), user);
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        service.configureSearchLimits(config);
        when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
        String reply = service.buildSearchReply(resourceNumber(initial, source.getTitle()), user);
        assertTrue(reply.contains(source.getOriginalUrl()), reply);
        assertFalse(reply.contains("文件将于1分钟后清理"), reply);
        org.mockito.Mockito.verifyNoInteractions(nativeTransfers);
    }

    private QqTransferCleanupService useTemporaryLibraryService() {
        var cleanup = mock(QqTransferCleanupService.class);
        service = new QqBotServiceImpl(qqBotProperties, resourceHubProperties, napCatClient, panSouClient,
                mock(QqOfficialBotClient.class), movieService, resourceLinkService, resourceDiscoveryService,
                discoveryResultService, quarkShareService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService, tmdbMetadataSyncService,
                searchLogs, gyingSourceWorkflowService, cleanup, rateLimiter);
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        when(config.getConfigValue(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
        service.configureSearchLimits(config);
        return cleanup;
    }

    private MovieMetadata libraryLoki() {
        var tv = movie("tmdb_tv_84958", "洛基 第1季", 2021);
        tv.setCategory("tv"); tv.setTmdbType("tv"); tv.setSeason(1); tv.setSeriesName("洛基");
        return tv;
    }

    private MovieMetadata temporaryOnlyLibraryShow() {
        var tv = libraryLoki();
        tv.setRegions(List.of("中国大陆"));
        return tv;
    }

    private ResourceLink libraryBinding(MovieMetadata movie, String provider, ResourceLink root) {
        var selected = link(provider, movie.getTitleCn() + " 历史绑定版", root.getUrl());
        selected.setId(5932L); selected.setMovieId(movie.getId()); selected.setSource("RESOURCE_BINDING");
        selected.setSourceRef(String.valueOf(root.getId()));
        when(resourceLinkService.getById(selected.getId())).thenReturn(selected);
        when(resourceLinkService.getById(root.getId())).thenReturn(root);
        return selected;
    }

    private void arrangeTemporaryLibraryLookup(MovieMetadata movie, ResourceLink selected, List<ResourceDiscoveryResult> fresh) {
        resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(selected));
        when(resourceLinkService.getById(selected.getId())).thenReturn(selected);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(fresh);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(49000L));
        when(resourceDiscoveryService.runTask(49000L)).thenReturn(emptyDiscovery(49000L));
    }

    private void persistLibraryClone(long cloneId) {
        when(discoveryResultService.save(any(ResourceDiscoveryResult.class))).thenAnswer(call -> {
            ResourceDiscoveryResult row = call.getArgument(0); row.setId(cloneId);
            fixtureDiscoveries.put(cloneId, row); return true;
        });
    }

    private void completeLibraryQuarkTransfer(QqTransferCleanupService cleanup, long cloneId, ResourceLink owned) {
        persistLibraryClone(cloneId);
        var current = new java.util.concurrent.atomic.AtomicReference<QuarkTransferTask>();
        when(quarkTransferTaskService.save(any(QuarkTransferTask.class))).thenAnswer(call -> {
            QuarkTransferTask task = call.getArgument(0); task.setId(50002L); current.set(task); return true;
        });
        org.mockito.Mockito.doAnswer(call -> {
            QuarkTransferTask task = call.getArgument(0);
            task.setRequestPayload("{\"origin\":\"QQ_BOT\",\"targetPath\":\"/GYing QQ Temp/quark-50002\","
                    + "\"cleanupRetentionMinutes\":1,\"quark_execution_state\":\"VERIFICATION\"}");
            return null;
        }).when(cleanup).prepareTemporaryTask(any(QuarkTransferTask.class));
        when(quarkTransferTaskService.getById(50002L)).thenAnswer(call -> current.get());
        when(quarkTransferRunnerService.submitOne(50002L)).thenAnswer(call -> {
            QuarkTransferTask task = current.get(); task.setStatus("SUBMITTED");
            task.setSavedPath(QqTransferMarker.targetPath(task.getRequestPayload()));
            task.setShareUrl(owned.getUrl()); task.setFinishedAt(java.time.LocalDateTime.now());
            return successfulTransfer();
        });
        when(resourceHubPublishService.publishDiscovery(cloneId)).thenAnswer(call -> {
            ResourceDiscoveryResult clone = fixtureDiscoveries.get(cloneId);
            clone.setResourceLinkId(owned.getId()); clone.setStatus("SAVED");
            return new ResourceHubPublishResult();
        });
        when(resourceLinkService.getById(owned.getId())).thenReturn(owned);
        when(panSouClient.checkLink(owned.getUrl())).thenReturn(new LinkCheckResult(owned.getUrl(), true, true, "ok"));
        when(cleanup.scheduledExpiresAtForDiscovery(cloneId, owned.getId()))
                .thenReturn(java.time.LocalDateTime.now().plusSeconds(60));
    }

    @ParameterizedTest
    @CsvSource({"GYING,RAW", "GYING_PUBLISHED,SOURCE_URL", "GYING_PUBLISHED,DISCOVERY", "GYING_PUBLISHED,TASK"})
    void qqLokiBindingUsesProvenRootSourceAndSeparateTemporaryShare(String provenance, String proof) {
        var cleanup = useTemporaryLibraryService(); var tv = temporaryOnlyLibraryShow();
        String original = "https://pan.quark.cn/s/verified-marvel-original";
        var root = link("QUARK", "漫威影片合集", "RAW".equals(proof) ? original : "https://pan.quark.cn/s/old-published-marvel");
        root.setId(2475L); root.setMovieId("vPW8"); root.setSource(provenance);
        root.setCode("RAW".equals(proof) ? "Src1" : "Own1");
        root.setUrlHash(com.gying.movie.utils.ResourceHubHashUtils.sha256(root.getUrl()));
        if ("SOURCE_URL".equals(proof)) root.setSourceUrl(original);
        var selected = libraryBinding(tv, "QUARK", root);
        ResourceDiscoveryResult permanent = discovery(49101L, root.getMovieId(), "QUARK", "漫威影片合集", original);
        permanent.setResourceLinkId(root.getId()); permanent.setShareUrl(root.getUrl()); permanent.setStatus("SAVED");
        permanent.setCode("Src1");
        if ("DISCOVERY".equals(proof)) {
            when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
                QueryWrapper<?> query = call.getArgument(0);
                return query.getSqlSegment().contains("resource_link_id")
                        && query.getParamNameValuePairs().containsValue(root.getId()) ? permanent : null;
            });
        }
        var historical = new QuarkTransferTask(); historical.setId(2476L); historical.setMovieId(root.getMovieId());
        historical.setShareUrl(root.getUrl()); historical.setOriginalUrl(original); historical.setStatus("SUBMITTED");
        historical.setDiscoveryResultId(permanent.getId());
        if ("TASK".equals(proof)) when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            return query.getSqlSegment().contains("share_url_hash") ? historical : null;
        });
        arrangeTemporaryLibraryLookup(tv, selected, List.of());
        var owned = link("QUARK", tv.getTitleCn() + " 新分享", "https://pan.quark.cn/s/new-loki-temporary");
        owned.setId(50003L); owned.setMovieId(tv.getId()); owned.setSource("RESOURCE_HUB");
        completeLibraryQuarkTransfer(cleanup, 50001L, owned);
        String user = "qq:library-loki-" + proof;
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        assertTrue(prompt.contains("请选择资源") && prompt.contains(selected.getName()), prompt);
        assertFalse(prompt.contains("http://") || prompt.contains("https://") || prompt.contains("可直接使用")
                || prompt.contains("资源库已有资源") || prompt.contains("1分钟"), prompt);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        assertFalse(prompt.contains("http://") || prompt.contains("https://") || prompt.contains("可直接使用") || prompt.contains("1分钟"), prompt);
        String reply = service.buildSearchReply(resourceNumber(prompt, selected.getName()), user);
        assertTrue(reply.contains(owned.getUrl()) && reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertFalse(reply.contains(original) || reply.contains(root.getUrl()), reply); assertNeutral(reply);
        ResourceDiscoveryResult clone = fixtureDiscoveries.get(50001L);
        assertEquals(tv.getId(), clone.getMovieId()); assertEquals(original, clone.getOriginalUrl());
        assertEquals("SOURCE_URL".equals(proof) ? null : "Src1", clone.getCode());
        assertEquals(selected.getName(), clone.getTitle()); assertTrue(clone.getSourceRef().startsWith("QQ_LIBRARY:5932:"));
        assertEquals(owned.getId(), clone.getResourceLinkId());
        assertEquals("SAVED", permanent.getStatus()); assertEquals(root.getId(), permanent.getResourceLinkId());
        assertEquals(root.getUrl(), permanent.getShareUrl()); assertEquals("RESOURCE_BINDING", selected.getSource());
        assertEquals("SUBMITTED", historical.getStatus()); assertEquals(root.getUrl(), historical.getShareUrl());
        verify(cleanup).scheduleForDiscovery(clone.getId(), owned.getId());
        verify(quarkTransferRunnerService).submitOne(50002L);
        verify(resourceHubPublishService, never()).publishDiscovery(permanent.getId());
        verify(resourceLinkService, never()).updateById(root); verify(resourceLinkService, never()).updateById(selected);
        verify(panSouClient, never()).checkLink(root.getUrl());
        verify(quarkShareService, never()).ensureShareUrl(historical);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BAIDU", "GUANGYA"})
    void qqLibraryBindingUsesProviderScopedTemporarySelection(String provider) {
        var cleanup = useTemporaryLibraryService(); var tv = libraryLoki();
        if ("GUANGYA".equals(provider)) enableGuangya(service);
        String host = "BAIDU".equals(provider) ? "https://pan.baidu.com/s/1" : "https://www.guangyapan.com/s/";
        var root = link(provider, "永久合集", host + "old-library-root");
        root.setId(2475L); root.setMovieId("other-marvel-movie"); root.setSource("GYING_PUBLISHED");
        root.setSourceUrl(host + "original-library-source");
        var selected = libraryBinding(tv, provider, root);
        arrangeTemporaryLibraryLookup(tv, selected, List.of()); persistLibraryClone(50011L);
        var owned = link(provider, tv.getTitleCn(), host + "new-temporary-library-share");
        owned.setId(50013L); owned.setMovieId(tv.getId());
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        var guangya = mock(GuangyaTemporaryTransferService.class); service.configureGuangyaSearch(guangya);
        String user = "qq:library-provider-" + provider;
        if ("BAIDU".equals(provider)) when(baidu.select(50011L, user)).thenReturn(
                new BaiduTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 50012L, java.time.LocalDateTime.now().plusSeconds(60)));
        else when(guangya.select(50011L, user)).thenReturn(
                new GuangyaTemporaryTransferService.SelectionResult(owned, "SUCCEEDED", 50012L, java.time.LocalDateTime.now().plusSeconds(60)));
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, selected.getName()), user);
        assertTrue(reply.contains(owned.getUrl()) && reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertFalse(reply.contains(root.getUrl()) || reply.contains(root.getSourceUrl()), reply); assertNeutral(reply);
        assertEquals(root.getSourceUrl(), fixtureDiscoveries.get(50011L).getOriginalUrl());
        assertEquals(tv.getId(), fixtureDiscoveries.get(50011L).getMovieId());
        if ("BAIDU".equals(provider)) verify(baidu).select(50011L, user); else verify(guangya).select(50011L, user);
        verify(resourceLinkService, never()).updateById(root); verify(resourceLinkService, never()).updateById(selected);
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService, cleanup);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GYING_PUBLISHED", "RESOURCE_HUB", "ADMIN_MANUAL"})
    void qqUnprovenPublishedBindingFindsNewSourcesWithoutRestoringPermanentInventory(String provenance) {
        useTemporaryLibraryService(); var tv = temporaryOnlyLibraryShow();
        var root = link("QUARK", "永久库存", "https://pan.quark.cn/s/unproven-library-root");
        root.setId(2475L); root.setMovieId("other-marvel-movie"); root.setSource(provenance);
        root.setSourceUrl("ADMIN_MANUAL".equals(provenance)
                ? "https://pan.quark.cn/s/legacy-manual-origin" : "https://www.gying.example/movie/marvel");
        var selected = libraryBinding(tv, "QUARK", root);
        var fresh = discovery(50021L, tv.getId(), "QUARK", tv.getTitleCn() + " 新GYING版", "https://pan.quark.cn/s/fresh-loki-gying");
        fresh.setSource("GYING"); arrangeTemporaryLibraryLookup(tv, selected, List.of(fresh));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:unproven-binding-" + provenance);
        assertTrue(reply.contains(fresh.getTitle()) && reply.contains("请选择资源"), reply);
        assertFalse(reply.contains(selected.getName()) || reply.contains(root.getUrl()) || reply.contains("1分钟"), reply);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        verify(panSouClient, never()).checkLink(root.getUrl());
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
    }

    @Test
    void qqRestrictedAdminShareCannotReappearAsATemporarySourceOrRediscoveredCopy() {
        useTemporaryLibraryService();
        var tv = temporaryOnlyLibraryShow();
        var manual = link("QUARK", tv.getTitleCn() + " 手工库存", "https://pan.quark.cn/s/ManualCopy?pwd=Code");
        manual.setId(50025L);
        manual.setMovieId(tv.getId());
        manual.setSource("ADMIN_MANUAL");
        manual.setSourceUrl("https://pan.quark.cn/s/legacy-source");
        var legacy = discovery(50026L, tv.getId(), "QUARK", tv.getTitleCn() + " 旧手工记录", manual.getSourceUrl());
        legacy.setSource("ADMIN_MANUAL");
        var copy = discovery(50027L, tv.getId(), "QUARK", tv.getTitleCn() + " 旧临时副本",
                "https://pan.quark.cn/s/ManualCopy#/list/share/folder");
        copy.setSource("QQ_BOT");
        copy.setSourceRef("QQ_LIBRARY:50025:older");
        var fresh = discovery(50028L, tv.getId(), "QUARK", tv.getTitleCn() + " 独立新来源",
                "https://pan.quark.cn/s/manualcopy");
        fresh.setSource("GYING");
        arrangeTemporaryLibraryLookup(tv, manual, List.of(legacy, copy, fresh));

        String prompt = service.buildSearchReply(tv.getTitleCn(), "qq:manual-inventory-restricted");

        assertTrue(prompt.contains(fresh.getTitle()), prompt);
        assertFalse(prompt.contains(manual.getName()) || prompt.contains(manual.getUrl()), prompt);
        assertFalse(prompt.contains(legacy.getTitle()) || prompt.contains(copy.getTitle()), prompt);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @ParameterizedTest
    @CsvSource({"FIRST,REPORT", "FIRST,CHECK", "REPEAT,REPORT", "REPEAT,CHECK", "SELECT,REPORT", "SELECT,CHECK"})
    void qqManualShareUnderReviewIsNeitherReturnedNorTransferred(String action, String problem) {
        useTemporaryLibraryService();
        var tv = libraryLoki();
        var manual = link("QUARK", tv.getTitleCn() + " 手工库存", "https://pan.quark.cn/s/manual-review");
        manual.setId(50029L);
        manual.setMovieId(tv.getId());
        manual.setSource("ADMIN_MANUAL");
        var fresh = discovery(50030L, tv.getId(), "QUARK", tv.getTitleCn() + " 新搜索版", "https://pan.quark.cn/s/alternate");
        fresh.setSource("GYING");
        arrangeTemporaryLibraryLookup(tv, manual, List.of(fresh));
        String user = "qq:manual-review";
        String command = tv.getTitleCn();
        if (!"FIRST".equals(action)) {
            assertTrue(service.buildSearchReply(command, user).contains(manual.getUrl()));
            String choices = service.buildSearchReply("资源", user);
            assertTrue(choices.contains(manual.getUrl()), choices);
            command = "REPEAT".equals(action) ? "资源" : resourceNumber(choices, manual.getName());
        }

        var current = link(manual.getProvider(), manual.getName(), manual.getUrl());
        current.setId(manual.getId());
        current.setMovieId(tv.getId());
        current.setSource("ADMIN_MANUAL");
        if ("REPORT".equals(problem)) current.setReportCount(1);
        else current.setLastCheckError("prior");
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(current));
        when(resourceLinkService.getById(current.getId())).thenReturn(current);

        String reply = service.buildSearchReply(command, user);
        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(manual.getUrl()) || reply.contains(manual.getName()), reply);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESOURCE_HUB", "ADMIN_MANUAL"})
    void qqCachedInventoryChoiceCannotReturnUnprovenOwnedAddress(String provenance) throws Exception {
        useTemporaryLibraryService(); var tv = temporaryOnlyLibraryShow();
        var stored = link("QUARK", tv.getTitleCn() + " 永久库存", "https://pan.quark.cn/s/cached-unproven-owned");
        stored.setId(50031L); stored.setMovieId(tv.getId()); stored.setSource(provenance);
        var fresh = discovery(50032L, tv.getId(), "QUARK", tv.getTitleCn() + " 新搜索版", "https://pan.quark.cn/s/fresh-cached-replacement");
        fresh.setSource("GYING"); arrangeTemporaryLibraryLookup(tv, stored, List.of(fresh));
        Class<?> choiceType = java.util.Arrays.stream(QqBotServiceImpl.class.getDeclaredClasses())
                .filter(type -> type.getSimpleName().equals("ResourceChoice")).findFirst().orElseThrow();
        var factory = choiceType.getDeclaredMethod("owned", ResourceLink.class); factory.setAccessible(true);
        Object cached = factory.invoke(null, stored);
        String user = "qq:cached-inventory-cannot-bypass";
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "rememberResourceCandidates", user, tv, List.of(cached));
        String reply = service.buildSearchReply("1", user);
        assertTrue(reply.contains(fresh.getTitle()) && reply.contains("请选择资源"), reply);
        assertFalse(reply.contains(stored.getUrl()) || reply.contains("1分钟"), reply);
        verify(resourceLinkService, never()).count(any(QueryWrapper.class));
        verify(panSouClient, never()).checkLink(stored.getUrl());
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void qqConfirmedTemporaryInventoryShareReusesItsFixedDeadlineWithoutRenewal() {
        var cleanup = useTemporaryLibraryService(); var tv = libraryLoki();
        var stored = link("QUARK", tv.getTitleCn() + " 已确认临时版", "https://pan.quark.cn/s/live-temporary-inventory");
        stored.setId(50041L); stored.setMovieId(tv.getId()); stored.setSource("RESOURCE_HUB");
        var source = discovery(50042L, tv.getId(), "QUARK", stored.getName(), "https://pan.quark.cn/s/live-temporary-original");
        source.setResourceLinkId(stored.getId()); source.setShareUrl(stored.getUrl()); source.setStatus("SAVED");
        arrangeTemporaryLibraryLookup(tv, stored, List.of());
        when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            return query.getSqlSegment().contains("resource_link_id") ? source : null;
        });
        java.time.LocalDateTime deadline = java.time.LocalDateTime.now().plusSeconds(60);
        when(cleanup.scheduledExpiresAtForDiscovery(source.getId(), stored.getId())).thenReturn(deadline);
        when(panSouClient.checkLink(stored.getUrl())).thenReturn(new LinkCheckResult(stored.getUrl(), true, true, "ok"));
        String user = "qq:reuse-temporary-inventory";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        assertFalse(prompt.contains(stored.getUrl()) || prompt.contains("可直接使用") || prompt.contains("1分钟"), prompt);
        String reply = service.buildSearchReply(resourceNumber(prompt, stored.getName()), user);
        assertTrue(reply.contains(stored.getUrl()) && reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertFalse(reply.contains(source.getOriginalUrl()), reply);
        verify(cleanup, org.mockito.Mockito.atLeastOnce()).scheduledExpiresAtForDiscovery(source.getId(), stored.getId());
        org.mockito.Mockito.verifyNoMoreInteractions(cleanup);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void qqLibraryTransferWithoutConfirmedCleanupFallsBackToProvenSourceWithoutPromise() {
        var cleanup = useTemporaryLibraryService(); var tv = temporaryOnlyLibraryShow();
        var root = link("QUARK", "永久合集", "https://pan.quark.cn/s/library-fallback-owned");
        root.setId(2475L); root.setMovieId("other-movie"); root.setSource("GYING_PUBLISHED");
        root.setSourceUrl("https://pan.quark.cn/s/library-fallback-original");
        var selected = libraryBinding(tv, "QUARK", root); arrangeTemporaryLibraryLookup(tv, selected, List.of());
        var owned = link("QUARK", tv.getTitleCn(), "https://pan.quark.cn/s/library-unconfirmed-cleanup-share");
        owned.setId(50053L); owned.setMovieId(tv.getId()); owned.setSource("RESOURCE_HUB");
        completeLibraryQuarkTransfer(cleanup, 50051L, owned);
        when(cleanup.scheduledExpiresAtForDiscovery(50051L, owned.getId())).thenReturn(null);
        String user = "qq:library-no-cleanup-proof";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, selected.getName()), user);
        assertTrue(reply.contains(root.getSourceUrl()), reply);
        assertFalse(reply.contains(owned.getUrl()) || reply.contains(root.getUrl()) || reply.contains("1分钟"), reply);
        assertNeutral(reply); assertEquals("TEMPORARY_SHARE_UNCONFIRMED", lastDiagnostic());
        verify(resourceLinkService, never()).updateById(root); verify(resourceLinkService, never()).updateById(selected);
    }

    @Test
    void qqBindingCycleDoesNotPretendAnInventoryAddressIsASource() {
        useTemporaryLibraryService(); var tv = temporaryOnlyLibraryShow();
        var first = link("QUARK", tv.getTitleCn() + " 循环绑定", "https://pan.quark.cn/s/cyclic-library");
        first.setId(50061L); first.setMovieId(tv.getId()); first.setSource("RESOURCE_BINDING"); first.setSourceRef("50062");
        var second = link("QUARK", "合集", first.getUrl()); second.setId(50062L); second.setMovieId("other-movie");
        second.setSource("COLLECTION_BINDING"); second.setSourceRef("50061");
        when(resourceLinkService.getById(second.getId())).thenReturn(second);
        var fresh = discovery(50063L, tv.getId(), "QUARK", tv.getTitleCn() + " 新来源", "https://pan.quark.cn/s/cycle-new-source");
        fresh.setSource("GYING"); arrangeTemporaryLibraryLookup(tv, first, List.of(fresh));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:library-binding-cycle");
        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(first.getName()) || reply.contains(first.getUrl()) || reply.contains("1分钟"), reply);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void webLibraryFastPathRemainsAvailableWithTheProductionCleanupService() {
        var cleanup = useTemporaryLibraryService(); var tv = libraryLoki();
        var stored = link("QUARK", tv.getTitleCn(), "https://pan.quark.cn/s/web-library-compatible");
        stored.setId(50071L); stored.setMovieId(tv.getId()); stored.setSource("USER");
        arrangeTemporaryLibraryLookup(tv, stored, List.of());
        String reply = service.buildSearchReply(tv.getTitleCn(), "web:library-compatible");
        assertTrue(reply.contains(stored.getUrl()) && reply.contains("资源库已有资源"), reply);
        assertFalse(reply.contains("1分钟"), reply);
        org.mockito.Mockito.verifyNoInteractions(cleanup, quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    @Test
    void qqExplicitOriginalModeStillSkipsAllInventoryAndTemporaryWork() {
        var cleanup = useTemporaryLibraryService(); var tv = libraryLoki();
        var config = mock(com.gying.movie.service.ISysConfigService.class);
        when(config.getConfigValue(anyString(), anyString())).thenAnswer(call ->
                "qq.bot.original_links_only".equals(call.getArgument(0)) ? "true" : call.getArgument(1));
        service.configureSearchLimits(config);
        var source = discovery(50081L, tv.getId(), "QUARK", tv.getTitleCn() + " 原始版", "https://pan.quark.cn/s/library-explicit-original");
        source.setSource("QQ_BOT_ORIGINAL_LINK"); resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(source));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(50082L));
        when(resourceDiscoveryService.runTask(50082L)).thenReturn(emptyDiscovery(50082L));
        String user = "qq:library-explicit-original";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), user);
        assertTrue(reply.contains(source.getOriginalUrl()), reply); assertFalse(reply.contains("1分钟"), reply);
        org.mockito.Mockito.verifyNoInteractions(resourceLinkService, cleanup, quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOURCE_URL", "DISCOVERY"})
    void qqBindingCanUseIndependentProvenanceWhenTheHistoricalRootIsMissing(String proof) {
        useTemporaryLibraryService(); var tv = libraryLoki();
        var stored = link("BAIDU", tv.getTitleCn() + " 独立来源版", "https://pan.baidu.com/s/1MissingRootOwned");
        stored.setId(50091L); stored.setMovieId(tv.getId()); stored.setSource("RESOURCE_BINDING"); stored.setSourceRef("99999");
        String original = "https://pan.baidu.com/s/1IndependentOriginal";
        if ("SOURCE_URL".equals(proof)) stored.setSourceUrl(original);
        else {
            var source = discovery(50092L, tv.getId(), "BAIDU", stored.getName(), original);
            source.setResourceLinkId(stored.getId()); source.setShareUrl(stored.getUrl()); source.setStatus("SAVED");
            when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
                QueryWrapper<?> query = call.getArgument(0);
                return query.getSqlSegment().contains("resource_link_id") ? source : null;
            });
        }
        arrangeTemporaryLibraryLookup(tv, stored, List.of()); persistLibraryClone(50093L);
        var owned = link("BAIDU", tv.getTitleCn(), "https://pan.baidu.com/s/1IndependentNewOwned");
        owned.setId(50095L); owned.setMovieId(tv.getId());
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        String user = "qq:independent-binding-" + proof;
        when(baidu.select(50093L, user)).thenReturn(new BaiduTemporaryTransferService.SelectionResult(
                owned, "SUCCEEDED", 50094L, java.time.LocalDateTime.now().plusSeconds(60)));
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        assertFalse(prompt.contains("https://") || prompt.contains("可直接使用"), prompt);
        String reply = service.buildSearchReply(resourceNumber(prompt, stored.getName()), user);
        assertTrue(reply.contains(owned.getUrl()) && reply.contains("文件将于1分钟后清理，请及时保存"), reply);
        assertEquals(original, fixtureDiscoveries.get(50093L).getOriginalUrl());
        verify(baidu).select(50093L, user); verify(resourceLinkService, never()).updateById(stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOURCE_NO_ALLOWED_FILES", "QUARK_FILE_PLAN_FILTERED",
            "Quark source title does not match the target; evidence=movie_collection"})
    void qqGyingInventoryCannotEraseConfirmedSourceFailureWithItsSourceLabel(String diagnostic) {
        useTemporaryLibraryService(); var tv = libraryLoki();
        var stored = link("QUARK", tv.getTitleCn() + " 已确认不可用", "https://pan.quark.cn/s/confirmed-unavailable-stock");
        stored.setId(50101L); stored.setMovieId(tv.getId()); stored.setSource("GYING");
        var failed = discovery(50102L, tv.getId(), "QUARK", stored.getName(), stored.getUrl());
        failed.setResourceLinkId(stored.getId()); failed.setShareUrl(stored.getUrl()); failed.setStatus("FAILED"); failed.setFailureReason(diagnostic);
        when(discoveryResultService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            return query.getSqlSegment().contains("resource_link_id") ? failed : null;
        });
        var fresh = discovery(50103L, tv.getId(), "QUARK", tv.getTitleCn() + " 新可用版", "https://pan.quark.cn/s/confirmed-failure-replacement");
        fresh.setSource("GYING"); arrangeTemporaryLibraryLookup(tv, stored, List.of(fresh));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:confirmed-stock-failure");
        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(stored.getName()) || reply.contains(stored.getUrl()) || reply.contains("1分钟"), reply);
        assertEquals(diagnostic, failed.getFailureReason());
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    @ParameterizedTest
    @CsvSource({"BAIDU,MOVIE", "QUARK,MOVIE", "BAIDU,PROVIDER", "QUARK,PROVIDER", "BAIDU,TITLE", "QUARK,TITLE",
            "BAIDU,SEASON", "QUARK,SEASON", "BAIDU,YEAR", "QUARK,YEAR", "BAIDU,TYPE", "QUARK,TYPE",
            "BAIDU,STATUS", "QUARK,STATUS", "BAIDU,NULL_STATUS", "QUARK,NULL_STATUS",
            "BAIDU,MANUAL", "QUARK,MANUAL", "BAIDU,SAVED_MANUAL", "QUARK,SAVED_MANUAL"})
    void qqCachedDiscoveryDriftNeverTransfersOrReturnsTheChangedSource(String provider, String drift) {
        useTemporaryLibraryService(); var tv = libraryLoki();
        String url = "BAIDU".equals(provider) ? "https://pan.baidu.com/s/1CachedIdentity" : "https://pan.quark.cn/s/cached-identity";
        var source = discovery(50201L, tv.getId(), provider, tv.getTitleCn() + " 4K", url); source.setSource("GYING");
        resourceHubProperties.setEnabled(true); when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(source));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(50202L));
        when(resourceDiscoveryService.runTask(50202L)).thenReturn(emptyDiscovery(50202L));
        var baidu = mock(BaiduTemporaryTransferService.class); service.configureBaiduSearch(baidu);
        String user = "qq:cached-identity-" + provider + "-" + drift;
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String number = resourceNumber(prompt, source.getTitle());
        assertFalse(prompt.contains(url), prompt);
        switch (drift) {
            case "MOVIE" -> source.setMovieId("different-film");
            case "PROVIDER" -> source.setProvider("BAIDU".equals(provider) ? "QUARK" : "BAIDU");
            case "TITLE" -> source.setTitle("另一个无关节目 4K");
            case "SEASON" -> source.setTitle("洛基 第2季 4K");
            case "YEAR" -> source.setTitle("洛基 第1季 (1999) 4K");
            case "TYPE" -> source.setTitle("洛基 电影版 4K");
            case "STATUS" -> source.setStatus("DELETED");
            case "NULL_STATUS" -> source.setStatus(null);
            case "MANUAL" -> source.setSource("ADMIN_MANUAL");
            case "SAVED_MANUAL" -> when(resourceLinkService.count(any(QueryWrapper.class))).thenReturn(1L);
            default -> throw new AssertionError(drift);
        }
        String reply = service.buildSearchReply(number, user);
        assertFalse(reply.contains(url) || reply.contains("1分钟"), reply); assertNeutral(reply);
        assertEquals("SOURCE_SELECTION_CHANGED", lastDiagnostic());
        verify(baidu, never()).select(any(), anyString());
        verify(quarkTransferTaskService, never()).save(any(QuarkTransferTask.class));
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void qqQuarkFreshLookupRechecksIdentityAfterTheSharedSelectionGuard() {
        useTemporaryLibraryService(); var tv = libraryLoki();
        var source = discovery(50211L, tv.getId(), "QUARK", tv.getTitleCn() + " 4K", "https://pan.quark.cn/s/first-checked-source");
        source.setSource("GYING");
        resourceHubProperties.setEnabled(true); when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(source));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(50212L));
        when(resourceDiscoveryService.runTask(50212L)).thenReturn(emptyDiscovery(50212L));
        String user = "qq:quark-second-live-guard";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        var rebound = discovery(source.getId(), "different-film", "QUARK", "另一个节目", "https://pan.quark.cn/s/second-wrong-source");
        when(discoveryResultService.getById(source.getId())).thenReturn(source, rebound, rebound);
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), user);
        assertFalse(reply.contains(source.getOriginalUrl()) || reply.contains(rebound.getOriginalUrl()) || reply.contains("1分钟"), reply);
        assertEquals("SOURCE_SELECTION_CHANGED", lastDiagnostic());
        verify(quarkTransferTaskService, never()).save(any(QuarkTransferTask.class));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void qqFailedUnknownDirectoryRemainsEligibleForItsOriginalFallback() {
        var cleanup = useTemporaryLibraryService(); var tv = libraryLoki();
        var source = discovery(50221L, tv.getId(), "QUARK", tv.getTitleCn() + " 4K", "https://pan.quark.cn/s/unknown-directory-source");
        source.setSource("GYING"); source.setStatus("FAILED");
        source.setFailureReason("Quark source program video scope could not be verified");
        resourceHubProperties.setEnabled(true); when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(source));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(50222L));
        when(resourceDiscoveryService.runTask(50222L)).thenReturn(emptyDiscovery(50222L));
        String user = "qq:unknown-directory-not-an-identity-change";
        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, source.getTitle()), user);
        assertTrue(reply.contains(source.getOriginalUrl()), reply); assertFalse(reply.contains("1分钟"), reply);
        assertFalse(lastDiagnostic().contains("SOURCE_SELECTION_CHANGED"));
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        verify(cleanup, never()).scheduleForDiscovery(any(), any());
    }

    @Test
    void qqInventoryWithNoSourceLabelFindsNewCandidatesWithoutThrowingOrLeakingItsUrl() {
        useTemporaryLibraryService(); var tv = libraryLoki();
        var stock = link("QUARK", tv.getTitleCn() + " 无来源库存", "https://pan.quark.cn/s/no-source-label-stock");
        stock.setId(50231L); stock.setMovieId(tv.getId()); stock.setSource(null);
        var fresh = discovery(50232L, tv.getId(), "QUARK", tv.getTitleCn() + " 新GYING来源", "https://pan.quark.cn/s/no-label-fresh-source");
        fresh.setSource("GYING"); arrangeTemporaryLibraryLookup(tv, stock, List.of(fresh));
        String reply = service.buildSearchReply(tv.getTitleCn(), "qq:no-source-label");
        assertTrue(reply.contains(fresh.getTitle()), reply);
        assertFalse(reply.contains(stock.getName()) || reply.contains(stock.getUrl()) || reply.contains("1分钟"), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkShareService, quarkTransferRunnerService, resourceHubPublishService);
    }

    private void assertNoGuangyaCloudWork(Object... additionalMocks) {
        verify(resourceDiscoveryService, never()).ensureTransferTask(any());
        verify(resourceLinkService, never()).save(any(ResourceLink.class));
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        org.mockito.Mockito.verifyNoInteractions(panSouClient, quarkTransferTaskService, quarkTransferRunnerService, quarkShareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService);
        org.mockito.Mockito.verifyNoInteractions(additionalMocks);
    }

    @Test
    void usableOriginalDiscoverySkipsWastedQuarkDirectoryChecksBeforeSelection() {
        resourceHubProperties.setEnabled(true);
        com.gying.movie.client.QuarkAutoSaveClient quarkClient = mock(com.gying.movie.client.QuarkAutoSaveClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quarkCollectionClient", quarkClient);
        MovieMetadata series = movie("tmdb_tv_88001", "黑袍纠察队 第一季", 2019);
        series.setCategory("tv");
        series.setTmdbType("tv");
        series.setSeason(1);
        series.setSeriesName("黑袍纠察队");
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(series));
        ResourceDiscoveryResult collection = discovery(88001L, series.getId(), "QUARK",
                "黑袍纠察队 第1-4季 全集 合集 4K", "https://pan.quark.cn/s/usable-original-shortcircuit");
        collection.setStatus("DISCOVERED");
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(collection));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(88002L));
        when(resourceDiscoveryService.runTask(88002L)).thenReturn(emptyDiscovery(88002L));

        String reply = service.buildSearchReply("黑袍纠察队 第一季", "short-circuit-user");

        assertTrue(reply.contains(collection.getTitle()), reply);
        org.mockito.Mockito.verifyNoInteractions(quarkClient);
    }

    @Test
    void confirmedEmptySavedFolderIsRejectedEvenWhenPanSouValidationIsUnavailable() {
        MovieMetadata movie = movie("tmdb_movie_88009", "星际探险", 2026);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(movie));
        ResourceLink published = link("QUARK", "星际探险 2026", "https://pan.quark.cn/s/empty-folder-offline");
        published.setId(88009L);
        published.setSource("GYING_PUBLISHED");
        published.setUrlHash("hash-empty-folder-offline");
        QuarkTransferTask transferTask = new QuarkTransferTask();
        transferTask.setId(88010L);
        transferTask.setMovieId(movie.getId());
        transferTask.setStatus("SUBMITTED");
        transferTask.setSavedPath("/GYing QQ Temp/quark-88010");
        transferTask.setShareUrl(published.getUrl());
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(published));
        when(panSouClient.checkLink(published.getUrl()))
                .thenReturn(new LinkCheckResult(published.getUrl(), false, false, "service timeout"));
        when(quarkTransferTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transferTask);
        org.mockito.Mockito.doThrow(new IllegalStateException(
                "Saved Quark folder has no transferred media files: " + transferTask.getSavedPath()))
                .when(quarkShareService).ensureShareUrl(transferTask);

        String reply = service.buildSearchReply("星际探险", "offline-empty-folder-user");

        assertFalse(reply.contains(published.getUrl()), reply);
        assertEquals("INVALID", published.getLinkStatus());
        assertEquals("FAILED", transferTask.getStatus());
        verify(quarkShareService).ensureShareUrl(transferTask);
    }

    @Test
    void temporarySelfSharePrioritizesUserLibraryResourceAheadOfFreshGyingDiscoveries() {
        var cleanup = useTemporaryLibraryService();
        var tv = temporaryOnlyLibraryShow();
        var libraryQuark = link("QUARK", "洛基全系列合集 4K", "https://pan.quark.cn/s/user-library-quark");
        libraryQuark.setId(51201L);
        libraryQuark.setMovieId(tv.getId());
        libraryQuark.setSource("USER");
        var freshGying = discovery(51202L, tv.getId(), "QUARK", "洛基 第一季 GYING新发现",
                "https://pan.quark.cn/s/fresh-gying-discovery");
        freshGying.setSource("GYING");
        arrangeTemporaryLibraryLookup(tv, libraryQuark, List.of(freshGying));
        var owned = link("QUARK", tv.getTitleCn(), "https://pan.quark.cn/s/owned-temp-library-share");
        owned.setId(51203L);
        completeLibraryQuarkTransfer(cleanup, 51204L, owned);
        String user = "qq:library-priority-user-source";

        String prompt = service.buildSearchReply(tv.getTitleCn(), user);
        assertEquals("1", resourceNumber(prompt, libraryQuark.getName()), prompt);
        assertEquals("2", resourceNumber(prompt, freshGying.getTitle()), prompt);

        String reply = service.buildSearchReply("1", user);
        assertTrue(reply.contains(owned.getUrl()), reply);
        assertTrue(reply.contains("1分钟后清理"), reply);
        assertFalse(reply.contains(libraryQuark.getUrl()), reply);
    }

    @Test
    void quarkMissingSourceFileSkipsAsUnavailableInsteadOfFallingBackToBrokenOriginalLink() {
        useTemporaryLibraryService();
        var film = movie("tmdb_movie_566525_test", "尚气与十环传奇", 2021);
        var broken = discovery(51301L, film.getId(), "QUARK", "尚气与十环传奇 4K",
                "https://pan.quark.cn/s/broken-missing-file");
        broken.setSource("GYING");
        arrangeMovieVariantSearch(film, List.of(List.of(broken)), List.of(), List.of());
        when(discoveryResultService.getById(broken.getId())).thenReturn(broken);
        var current = new java.util.concurrent.atomic.AtomicReference<QuarkTransferTask>();
        when(quarkTransferTaskService.save(any(QuarkTransferTask.class))).thenAnswer(call -> {
            QuarkTransferTask task = call.getArgument(0);
            task.setId(51302L);
            current.set(task);
            return true;
        });
        when(quarkTransferTaskService.getById(51302L)).thenAnswer(call -> current.get());
        when(quarkTransferRunnerService.submitOne(51302L)).thenAnswer(call -> {
            QuarkTransferTask task = current.get();
            task.setStatus("FAILED");
            task.setLastError("read Quark share directory failed: 文件不存在");
            QuarkTransferRunResult result = new QuarkTransferRunResult();
            result.setFailed(1);
            return result;
        });
        String user = "qq:quark-missing-file";

        String prompt = service.buildSearchReply(film.getTitleCn(), user);
        String reply = service.buildSearchReply(resourceNumber(prompt, broken.getTitle()), user);

        assertFalse(reply.contains(broken.getOriginalUrl()), reply);
        assertTrue(reply.contains("暂未找到可用链接"), reply);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GYING_PUBLISHED", "ADMIN_MANUAL"})
    void qqTemporaryModePrioritizesValidLibraryReplyWithDirectLinksAndFollowUpList(String provenance) {
        useTemporaryLibraryService();
        var tv = libraryLoki();
        var validLib = link("QUARK", tv.getTitleCn() + " 库内有效合集", "https://pan.quark.cn/s/lib-valid-owned");
        validLib.setId(51401L);
        validLib.setMovieId(tv.getId());
        validLib.setSource(provenance);
        validLib.setCode("Ab12");
        validLib.setLinkStatus("NORMAL");
        var deadUser = link("QUARK", tv.getTitleCn() + " 已失效用户链", "https://pan.quark.cn/s/lib-dead-user");
        deadUser.setId(51402L);
        deadUser.setMovieId(tv.getId());
        deadUser.setSource("USER");
        deadUser.setLinkStatus("INVALID");
        var external = discovery(51403L, tv.getId(), "QUARK", tv.getTitleCn() + " 外部新发现",
                "https://pan.quark.cn/s/ext-fresh-discovery");
        external.setSource("GYING");

        resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(movieService.getById(tv.getId())).thenReturn(tv);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(validLib, deadUser));
        when(resourceLinkService.getById(validLib.getId())).thenReturn(validLib);
        when(resourceLinkService.getById(deadUser.getId())).thenReturn(deadUser);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(external));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(51400L));
        when(resourceDiscoveryService.runTask(51400L)).thenReturn(emptyDiscovery(51400L));

        String user = "qq:library-direct-reply-and-followup";
        String firstReply = service.buildSearchReply(tv.getTitleCn(), user);
        assertTrue(firstReply.contains("资源库已有资源："), firstReply);
        assertTrue(firstReply.contains(validLib.getName()), firstReply);
        assertTrue(firstReply.contains(validLib.getUrl()), firstReply);
        assertTrue(firstReply.contains("提取码：Ab12"), firstReply);
        assertTrue(firstReply.contains("可发送“资源”继续"), firstReply);
        assertFalse(firstReply.contains(deadUser.getName()), firstReply);
        assertFalse(firstReply.contains("1分钟"), firstReply);

        String moreReply = service.buildSearchReply("资源", user);
        assertTrue(moreReply.contains("资源库已有资源（可直接使用）："), moreReply);
        assertTrue(moreReply.contains(validLib.getUrl()), moreReply);
        assertTrue(moreReply.contains("1. " + validLib.getName() + " [夸克] [库内已有]"), moreReply);
        assertTrue(moreReply.contains("2. " + external.getTitle() + " [夸克]"), moreReply);
        assertFalse(moreReply.contains(deadUser.getName()), moreReply);

        String selectedDirect = service.buildSearchReply("1", user);
        assertTrue(selectedDirect.contains(validLib.getUrl()), selectedDirect);
        assertFalse(selectedDirect.contains("1分钟"), selectedDirect);
        verify(discoveryResultService, never()).save(any(ResourceDiscoveryResult.class));
        org.mockito.Mockito.verifyNoInteractions(quarkTransferRunnerService, quarkShareService, resourceHubPublishService);
    }

    @Test
    void qqTemporaryModeLabelsDomesticLibraryFirstWithoutDirectPermanentQuarkLink() {
        useTemporaryLibraryService();
        var tv = temporaryOnlyLibraryShow();
        var validLib = link("QUARK", tv.getTitleCn() + " 库内有效合集", "https://pan.quark.cn/s/lib-domestic-owned");
        validLib.setId(51411L);
        validLib.setMovieId(tv.getId());
        validLib.setSource("GYING");
        validLib.setSourceUrl("https://pan.quark.cn/s/lib-domestic-origin");
        validLib.setLinkStatus("NORMAL");
        var deadUser = link("QUARK", tv.getTitleCn() + " 已失效用户链", "https://pan.quark.cn/s/lib-dead-user");
        deadUser.setId(51412L);
        deadUser.setMovieId(tv.getId());
        deadUser.setSource("USER");
        deadUser.setLinkStatus("INVALID");
        var external = discovery(51413L, tv.getId(), "QUARK", tv.getTitleCn() + " 外部新发现",
                "https://pan.quark.cn/s/ext-domestic-discovery");
        external.setSource("GYING");

        resourceHubProperties.setEnabled(true);
        when(movieService.list(any(QueryWrapper.class))).thenReturn(List.of(tv));
        when(movieService.getById(tv.getId())).thenReturn(tv);
        when(resourceLinkService.list(any(QueryWrapper.class))).thenReturn(List.of(validLib, deadUser));
        when(resourceLinkService.getById(validLib.getId())).thenReturn(validLib);
        when(resourceLinkService.getById(deadUser.getId())).thenReturn(deadUser);
        when(discoveryResultService.list(any(QueryWrapper.class))).thenReturn(List.of(external));
        when(resourceDiscoveryService.enqueue(any())).thenReturn(task(51410L));
        when(resourceDiscoveryService.runTask(51410L)).thenReturn(emptyDiscovery(51410L));

        String prompt = service.buildSearchReply(tv.getTitleCn(), "qq:domestic-library-label-and-invalid-skip");
        assertTrue(prompt.contains("库内已有资源已优先排在前面"), prompt);
        assertTrue(prompt.contains("1. " + validLib.getName() + " [夸克] [库内已有]"), prompt);
        assertTrue(prompt.contains("2. " + external.getTitle() + " [夸克]"), prompt);
        assertFalse(prompt.contains(external.getTitle() + " [夸克] [库内已有]"), prompt);
        assertFalse(prompt.contains(deadUser.getName()), prompt);
        assertFalse(prompt.contains(validLib.getUrl()), prompt);
    }

}
