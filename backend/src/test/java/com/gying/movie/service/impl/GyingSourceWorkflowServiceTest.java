package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.BaiduScopeTestAssertions.*;
import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assertions.assertThrows;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.GyingSourceClient;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.client.TmdbClient;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.dto.MovieSearchCandidate;
import com.gying.movie.dto.TmdbListItem;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.MovieSourceIdentity;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IMovieSourceIdentityService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class GyingSourceWorkflowServiceTest {
    @Test
    void scheduledRecentReadsAllHomepageCategoriesWithoutEnrichingOtherTitles() {
        var homepage = new java.util.ArrayList<Map<String, Object>>();
        for (int index = 0; index < 60; index++) homepage.add(Map.of("typeCode", "mv", "mid", "MOVIE" + index));
        homepage.add(Map.of("typeCode", "ac", "mid", "ANIME1"));
        homepage.add(Map.of("typeCode", "ac", "mid", "ANIME2"));
        when(gyingSourceClient.get("/recent?limit=100")).thenReturn(Map.of("items", homepage));
        var selected = service.recentTransferCandidates("ac", 1);
        assertEquals(List.of(Map.of("typeCode", "ac", "mid", "ANIME1")), selected);
        verify(gyingSourceClient).get("/recent?limit=100");
        verifyNoMoreInteractions(gyingSourceClient);
        verifyNoInteractions(movieService, transferTaskService, panSouClient, tmdbClient);
    }

    @Test
    void scheduledRecentRejectsUnknownTypeBeforeNetworkAndCapsTwenty() {
        assertThrows(IllegalArgumentException.class, () -> service.recentTransferCandidates("unknown", 5));
        verifyNoInteractions(gyingSourceClient);
        var homepage = new java.util.ArrayList<Map<String, Object>>();
        for (int index = 0; index < 25; index++) homepage.add(Map.of("typeCode", "tv", "mid", "TV" + index));
        when(gyingSourceClient.get("/recent?limit=100")).thenReturn(Map.of("items", homepage));
        assertEquals(20, service.recentTransferCandidates("tv", 100).size());
    }

    private com.gying.movie.config.ResourceHubProperties properties;
    private GyingSourceClient gyingSourceClient;
    private TmdbClient tmdbClient;
    private PosterStorageService posterStorageService;
    private PanSouClient panSouClient;
    private IMovieMetadataService movieService;
    private IMovieSourceIdentityService sourceIdentityService;
    private IResourceLinkService resourceLinkService;
    private IResourceDiscoveryResultService discoveryService;
    private IQuarkTransferTaskService transferTaskService;
    private IQuarkTransferRunnerService transferRunnerService;
    private IResourceHubPublishService publishService;
    private IXunleiTransferTaskService xunleiTransferTaskService;
    private IXunleiTransferRunnerService xunleiTransferRunnerService;
    private IQuarkShareService shareService;
    private GyingSourceWorkflowService service;

    @BeforeEach
    void setUp() {
        gyingSourceClient = mock(GyingSourceClient.class);
        tmdbClient = mock(TmdbClient.class);
        posterStorageService = mock(PosterStorageService.class);
        panSouClient = mock(PanSouClient.class);
        movieService = mock(IMovieMetadataService.class);
        sourceIdentityService = mock(IMovieSourceIdentityService.class);
        when(sourceIdentityService.save(any(MovieSourceIdentity.class))).thenReturn(true);
        when(sourceIdentityService.updateById(any(MovieSourceIdentity.class))).thenReturn(true);
        resourceLinkService = mock(IResourceLinkService.class);
        discoveryService = mock(IResourceDiscoveryResultService.class);
        transferTaskService = mock(IQuarkTransferTaskService.class);
        transferRunnerService = mock(IQuarkTransferRunnerService.class);
        publishService = mock(IResourceHubPublishService.class);
        shareService = mock(IQuarkShareService.class);
        xunleiTransferTaskService = mock(IXunleiTransferTaskService.class);
        xunleiTransferRunnerService = mock(IXunleiTransferRunnerService.class);
        service = new GyingSourceWorkflowService(
                gyingSourceClient,
                tmdbClient,
                posterStorageService,
                panSouClient,
                movieService,
                sourceIdentityService,
                resourceLinkService,
                discoveryService,
                transferTaskService,
                transferRunnerService,
                publishService,
                shareService,
                xunleiTransferTaskService,
                xunleiTransferRunnerService);
        properties = new com.gying.movie.config.ResourceHubProperties();
        properties.getXunlei().setEnabled(true);
        properties.getXunlei().setShareEnabled(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "resourceHubProperties", properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUARK", "XUNLEI"})
    void skipsPublishingWhenMovieDetailsAlreadyContainTheOwnedResource(String provider) {
        ResourceLink resource = new ResourceLink();
        resource.setId(42L);
        resource.setMovieId("local-movie");
        resource.setType("DISK");
        resource.setProvider(provider);
        resource.setUrl("QUARK".equals(provider)
                ? "https://pan.quark.cn/s/owned" : "https://pan.xunlei.com/s/owned");
        MovieSourceIdentity identity = new MovieSourceIdentity();
        identity.setSourceType("mv");
        identity.setExternalId("SITE1");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(gyingSourceClient.get("/movie/mv/SITE1?strictResources=1")).thenReturn(Map.of(
                "ownResources", List.of(Map.of("source_id", "OWNED1", "url", resource.getUrl()))));

        assertTrue(service.publishResourceToGying(resource));

        verify(gyingSourceClient).get("/movie/mv/SITE1?strictResources=1");
        resource.setSource("GYING_PUBLISHED");
        when(gyingSourceClient.get("/movie/mv/SITE1?strictResources=1"))
                .thenReturn(Map.of(), Map.of("ownResources", List.of()));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> service.publishResourceToGying(resource));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> service.publishResourceToGying(resource));
        verify(gyingSourceClient, org.mockito.Mockito.times(3)).get("/movie/mv/SITE1?strictResources=1");
        verifyNoMoreInteractions(gyingSourceClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESOURCE_HUB", "ADMIN_MANUAL"})
    void oneOffXunleiSyncChecksRemoteReceiptAndLeavesAutomaticPublishingOff(String source) {
        var movie = namingMovie();
        var resource = namingResource(movie);
        resource.setProvider("XUNLEI"); resource.setSource(source);
        resource.setUrl("https://pan.xunlei.com/s/example");
        resource.setUpdatedAt(java.time.LocalDateTime.now());
        var version = resource.getUpdatedAt() + "/mv/mapped-movie";
        properties.getXunlei().setGyingPublishEnabled(false);
        assertFalse(service.syncSelectedResource(resource, version, false));
        assertFalse(service.syncSelectedResource(resource, version + "-stale", true));
        verifyNoInteractions(gyingSourceClient);
        var endpoint = "/movie/mv/mapped-movie";
        when(gyingSourceClient.get(endpoint + "?strictResources=1")).thenReturn(Map.of("ownResources", List.of()));
        when(gyingSourceClient.post(eq("/publish"), anyMap())).thenReturn(Map.of("sourceId", "receipt"));
        when(gyingSourceClient.get(endpoint)).thenReturn(Map.of("ownResources",
                List.of(Map.of("source_id", "receipt", "url", resource.getUrl()))));
        assertTrue(service.syncSelectedResource(resource, version, true));
        verify(gyingSourceClient).get(endpoint + "?strictResources=1");
        verify(gyingSourceClient).post(eq("/publish"), anyMap());
        verify(gyingSourceClient).get(endpoint);
        assertFalse(properties.isDriveGyingPublishEnabled("XUNLEI"));
        assertFalse(service.publishResourceToGying(resource));
        verifyNoMoreInteractions(gyingSourceClient);
    }

    @Test void selectedExistingShareMustReadOwnerBeforeRenameAndNeverPublishAgain() {
        var movie = namingMovie();
        var resource = namingResource(movie);
        resource.setSource("RESOURCE_HUB");
        resource.setUpdatedAt(java.time.LocalDateTime.now());
        var version = resource.getUpdatedAt() + "/mv/mapped-movie";
        properties.getQuark().setGyingPublishEnabled(false);
        String detail = "/movie/mv/mapped-movie";
        when(gyingSourceClient.get(detail + "?strictResources=1")).thenReturn(
                Map.of("ownResources", List.of(namingOwnItem(resource, "old"))));
        when(gyingSourceClient.getOwnedResource("existing-source"))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("fixture timeout"))
                .thenReturn(Map.of("items", List.of(Map.of("source_id", "existing-source", "type_code", "mv",
                        "mid", "mapped-movie", "url", resource.getUrl(), "provider", "QUARK",
                        "title", "old", "code", "fixture-code", "login_visible", 1, "bind_count", 1, "account_page", 4))));
        assertThrows(org.springframework.web.client.ResourceAccessException.class,
                () -> service.syncSelectedResource(resource, version, true));
        verify(gyingSourceClient, never()).post(any(), any());
        String expected = "【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)";
        when(gyingSourceClient.get(detail)).thenReturn(Map.of("ownResources",
                List.of(namingOwnItem(resource, expected))));
        assertTrue(service.syncSelectedResource(resource, version, true));
        verify(gyingSourceClient).post(eq("/update"), org.mockito.ArgumentMatchers.argThat(payload ->
                "existing-source".equals(payload.get("sourceId")) && expected.equals(payload.get("title"))
                && "fixture-code".equals(payload.get("panpw")) && Integer.valueOf(1).equals(payload.get("is"))));
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"漫威合集66部", "电影 ６６ 部", "系列三部曲", "Movie Collection 4K", "经典全套"})
    void protectsRemoteCollectionEvenWhenLocalNameLooksLikeOneMovie(String title) {
        var resource = namingResource(namingMovie());
        resource.setUpdatedAt(java.time.LocalDateTime.now());
        var version = resource.getUpdatedAt() + "/mv/mapped-movie";
        var item = namingOwnItem(resource, title);
        var snapshot = Map.<String, Object>of("ownResources", List.of(item));
        when(gyingSourceClient.get("/movie/mv/mapped-movie?strictResources=1")).thenReturn(snapshot);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(snapshot);
        assertTrue(service.publishResourceToGying(resource));
        assertThrows(GyingSourceWorkflowService.SharedPublicationException.class,
                () -> service.syncSelectedResource(resource, version, false));
        assertEquals("SHARED_RESOURCE", service.synchronizeStoredResourceName(resource).get("gyingStatus"));
        verify(gyingSourceClient, never()).post(any(), any());
        verify(resourceLinkService, never()).update(any(Wrapper.class));
    }

    @ParameterizedTest @ValueSource(ints = {-1, 0, 2, 66})
    void noEditWhenAccountCountMissingOrNotSingleEvenWithPlainMovieTitle(int count) {
        var resource = namingResource(namingMovie());
        resource.setUpdatedAt(java.time.LocalDateTime.now());
        var version = resource.getUpdatedAt() + "/mv/mapped-movie";
        var detail = Map.<String, Object>of("ownResources", List.of(namingOwnItem(resource, "plain title")));
        var row = new java.util.LinkedHashMap<>(namingOwnItem(resource, "plain title"));
        row.putAll(Map.of("type_code", "mv", "mid", "mapped-movie", "provider", "QUARK",
                "login_visible", 1, "account_page", 3));
        if (count >= 0) row.put("bind_count", count);
        var account = Map.<String, Object>of("items", List.of(row));
        when(gyingSourceClient.getOwnedResource("existing-source")).thenReturn(account);
        when(gyingSourceClient.get(eq("/my-resources"), anyMap())).thenReturn(account);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(detail);
        when(gyingSourceClient.get("/movie/mv/mapped-movie?strictResources=1")).thenReturn(detail);
        assertThrows(GyingSourceWorkflowService.SharedPublicationException.class,
                () -> service.syncSelectedResource(resource, version, false));
        assertThrows(GyingSourceWorkflowService.SharedPublicationException.class,
                () -> service.updateSelectedPublication(resource));
        assertEquals("SHARED_RESOURCE", service.synchronizeStoredResourceName(resource).get("gyingStatus"));
        verify(resourceLinkService, never()).update(any(Wrapper.class));
        verify(gyingSourceClient, never()).post(any(), any());
    }

    @Test void normalPublicationNeverEditsAnExistingRemoteTitle() {
        var resource = namingResource(namingMovie());
        when(gyingSourceClient.get("/movie/mv/mapped-movie?strictResources=1")).thenReturn(
                Map.of("ownResources", List.of(namingOwnItem(resource, "original title"))));
        assertTrue(service.publishResourceToGying(resource));
        verify(gyingSourceClient, never()).post(any(), any());
        verify(gyingSourceClient, never()).get(eq("/my-resources"), anyMap());
    }

    @Test void directEditRejectsSharedIdOrAccountOnlyCollectionBeforeWriting() {
        var resource = namingResource(namingMovie());
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        assertThrows(GyingSourceWorkflowService.SharedPublicationException.class,
                () -> service.updateSelectedPublication(resource));
        assertEquals("SHARED_RESOURCE", service.synchronizeStoredResourceName(resource).get("gyingStatus"));
        verifyNoInteractions(gyingSourceClient);
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(0L);
        when(gyingSourceClient.get(eq("/my-resources"), anyMap())).thenReturn(Map.of("items", List.of(Map.of(
                "source_id", "existing-source", "type_code", "mv", "mid", "mapped-movie", "url", resource.getUrl(),
                "provider", "QUARK", "title", "漫威电影合集", "login_visible", 1, "bind_count", 1, "account_page", 5))));
        assertThrows(GyingSourceWorkflowService.SharedPublicationException.class,
                () -> service.updateSelectedPublication(resource));
        verify(gyingSourceClient, never()).post(any(), any());
    }

    @Test void invalidCollectionIsSkippedBeforeAnyReshareOrSingleFilmReplacement() {
        String url = "https://pan.quark.cn/s/fixture-collection";
        var local = namingResource(namingMovie());
        local.setUrl(url);
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(local);
        when(gyingSourceClient.get("/my-resources?limit=10")).thenReturn(Map.of("items", List.of(Map.of(
                "source_id", "existing-source", "type_code", "mv", "mid", "mapped-movie",
                "url", url, "provider", "QUARK", "title", "漫威电影合集"))));
        when(panSouClient.checkLinksByProvider(anyMap())).thenReturn(
                Map.of(url, new PanSouClient.LinkCheckResult(url, true, false, "invalid")));
        var result = service.repairPublishedResources(10);
        assertEquals(0, result.get("repaired"));
        assertEquals(1, result.get("skipped"));
        verify(gyingSourceClient, never()).post(any(), any());
        verify(transferTaskService, never()).updateById(any(QuarkTransferTask.class));
        verifyNoInteractions(shareService);
    }

    private MovieMetadata namingMovie() {
        MovieMetadata movie = movie("movie-thunder", "雷霆特攻队*", "mv", "AVAILABLE");
        movie.setYear(2025); movie.setSeason(1); movie.setTmdbType("movie");
        movie.setGenres(List.of("剧情", "科幻", "动作"));
        return movie;
    }

    private ResourceLink namingResource(MovieMetadata movie) {
        ResourceLink resource = new ResourceLink();
        resource.setId(29400L); resource.setMovieId(movie.getId()); resource.setStatus("ACTIVE");
        resource.setType("DISK"); resource.setProvider("QUARK"); resource.setSource("GYING_PUBLISHED");
        resource.setSourceRef("existing-source"); resource.setUrl("https://pan.quark.cn/s/fixture-owned");
        resource.setName("【剧情科幻动作】雷霆特攻队* 第1季 (2025)"); resource.setQuality("4K");
        when(resourceLinkService.getById(resource.getId())).thenReturn(resource);
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(resourceLinkService.update(any(Wrapper.class))).thenReturn(true);
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setTitle("雷霆特攻队* (2025) 4K 中字"); discovery.setId(12132L);
        when(discoveryService.getOne(any(Wrapper.class), eq(false))).thenReturn(discovery);
        MovieSourceIdentity identity = new MovieSourceIdentity();
        identity.setSourceType("mv"); identity.setExternalId("mapped-movie");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        return resource;
    }

    private Map<String, Object> namingOwnItem(ResourceLink resource, String title) {
        return Map.of("source_id", resource.getSourceRef(), "url", resource.getUrl(), "title", title);
    }

    private void namingEditContext(ResourceLink resource) {
        when(gyingSourceClient.get(eq("/my-resources"), anyMap())).thenReturn(Map.of("items", List.of(Map.of(
                "source_id", resource.getSourceRef(), "type_code", "mv", "mid", "mapped-movie",
                "url", resource.getUrl(), "provider", "QUARK", "title", resource.getName(),
                "code", "fixture-code", "login_visible", 1, "bind_count", 1, "account_page", 2))));
    }

    @Test
    void storedMovieRenameUsesSourceEvidenceAndEditsOnlyTheExistingPublication() {
        var movie = namingMovie(); var resource = namingResource(movie);
        String oldName = resource.getName(); String expected = "【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)";
        namingEditContext(resource);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(
                Map.of("ownResources", List.of(namingOwnItem(resource, oldName))),
                Map.of("ownResources", List.of(namingOwnItem(resource, expected))));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals(expected, result.get("name")); assertEquals(true, result.get("localUpdated"));
        assertEquals(true, result.get("gyingUpdated")); assertEquals("UPDATED", result.get("gyingStatus"));
        var update = ArgumentCaptor.forClass(Wrapper.class); verify(resourceLinkService).update(update.capture());
        assertFalse(((com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<?>) update.getValue()).getSqlSet().contains("url"));
        var payload = ArgumentCaptor.forClass(Map.class); verify(gyingSourceClient).post(eq("/update"), payload.capture());
        assertEquals(expected, payload.getValue().get("title"));
        assertEquals(2, payload.getValue().get("accountPage"));
        assertEquals(oldName, payload.getValue().get("expectedTitle"));
        assertEquals(resource.getUrl(), payload.getValue().get("expectedUrl"));
        assertEquals(resource.getSourceRef(), payload.getValue().get("sourceId"));
        assertEquals(resource.getUrl(), payload.getValue().get("panurl"));
        assertEquals("fixture-code", payload.getValue().get("panpw")); assertEquals(1, payload.getValue().get("is"));
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, shareService);
    }

    @Test
    void uncertainRenameReadsBackTheTitleAndDoesNotResubmitOrCreateAResource() {
        var movie = namingMovie(); var resource = namingResource(movie);
        String oldName = resource.getName(); String expected = "【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)";
        namingEditContext(resource);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(
                Map.of("ownResources", List.of(namingOwnItem(resource, oldName))),
                Map.of("ownResources", List.of(namingOwnItem(resource, expected))));
        when(gyingSourceClient.post(eq("/update"), any())).thenThrow(new org.springframework.web.client.ResourceAccessException("fixture timeout"));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals("UPDATED", result.get("gyingStatus")); assertEquals(true, result.get("gyingUpdated"));
        verify(gyingSourceClient, times(1)).post(eq("/update"), any());
        verify(gyingSourceClient, times(2)).get("/movie/mv/mapped-movie");
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @Test
    void localRenameRemainsConfirmedWhenRemoteTitleDoesNotMatchAfterEditing() {
        var movie = namingMovie(); var resource = namingResource(movie);
        String oldName = resource.getName(); namingEditContext(resource);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(
                Map.of("ownResources", List.of(namingOwnItem(resource, oldName))));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals(true, result.get("localUpdated")); assertEquals(false, result.get("gyingUpdated"));
        assertEquals("UNCONFIRMED", result.get("gyingStatus"));
        assertFalse(result.toString().contains(resource.getUrl()));
        verify(gyingSourceClient, times(1)).post(eq("/update"), any());
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @Test
    void missingExistingPublicationCorrectsOnlyLocalNameAndDoesNotCreateAnExternalRow() {
        var movie = namingMovie(); var resource = namingResource(movie);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(Map.of("ownResources", List.of()));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals(true, result.get("localUpdated")); assertEquals("NOT_PUBLISHED", result.get("gyingStatus"));
        verify(gyingSourceClient, never()).post(any(), any());
    }

    @Test
    void ambiguousOrChangedRemoteIdentityCannotBeEditedByTheRenameWorkflow() {
        var movie = namingMovie(); var resource = namingResource(movie);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(Map.of("ownResources", List.of(
                namingOwnItem(resource, resource.getName()), Map.of("source_id", "unrelated-source", "url", resource.getUrl(), "title", "old"))));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals("UNCONFIRMED", result.get("gyingStatus"));
        verify(gyingSourceClient, never()).post(any(), any());
    }

    @Test
    void aNameAlreadyCurrentInTheWebsiteAndGyingNeedsNoWriteOrAccountScan() {
        var movie = namingMovie(); var resource = namingResource(movie);
        String expected = "【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)"; resource.setName(expected);
        when(gyingSourceClient.get("/movie/mv/mapped-movie")).thenReturn(Map.of("ownResources", List.of(namingOwnItem(resource, expected))));

        var result = service.synchronizeStoredResourceName(resource);

        assertEquals(false, result.get("localUpdated")); assertEquals("ALREADY_CURRENT", result.get("gyingStatus"));
        verify(resourceLinkService, never()).update(any(Wrapper.class));
        verify(gyingSourceClient, never()).get(eq("/my-resources"), anyMap());
        verify(gyingSourceClient, never()).post(any(), any());
    }

    @Test
    void ensureMovieMetadataDoesNotImportOrTransferDefaultResources() {
        MovieMetadata movie = movie("META1", "元数据候选", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/movie/mv/META1")).thenReturn(Map.of(
                "title", movie.getTitleCn(),
                "year", 2026,
                "resources", List.of(Map.of(
                        "source_id", "SOURCE1",
                        "provider", "QUARK",
                        "title", "元数据候选 720P",
                        "url", "https://pan.quark.cn/s/source1")),
                "ownResources", List.of()));
        when(movieService.getById(movie.getId())).thenReturn(movie);

        Map<String, Object> result = service.ensureMovieMetadata("mv", "META1");

        assertEquals("METADATA_READY", result.get("status"));
        assertEquals(movie.getId(), result.get("localMovieId"));
        assertEquals(1, result.get("siteResourceCount"));
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/ingest"), payload.capture());
        assertEquals(false, payload.getValue().get("includeResources"));
        verify(transferRunnerService, never()).submitOne(any());
        verify(resourceLinkService, never()).save(any());
    }

    @Test
    void ensureMoviePublishesExistingLocalResourceWithoutTransfer() {
        MovieMetadata movie = movie("EGER", "后室", "mv", "TRAILER");
        ResourceLink local = new ResourceLink();
        local.setId(42L);
        local.setMovieId(movie.getId());
        local.setName("后室 4K HDR 夸克网盘");
        local.setType("DISK");
        local.setProvider("QUARK");
        local.setUrl("https://pan.quark.cn/s/local");
        local.setCode("");
        local.setStatus("ACTIVE");
        local.setAuditStatus(1);

        when(gyingSourceClient.get("/movie/mv/EGER"))
                .thenReturn(Map.of(
                        "title", "后室",
                        "resources", List.of(),
                        "ownResources", List.of()))
                .thenReturn(Map.of(
                        "title", "后室",
                        "resources", List.of(),
                        "ownResources", List.of(Map.of(
                                "source_id", "NEW01",
                                "url", local.getUrl()))));
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", "EGER"));
        when(movieService.getById("EGER")).thenReturn(movie);
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("XUNLEI") ? null : local;
        });
        when(resourceLinkService.updateById(local)).thenReturn(true);
        when(panSouClient.checkLinksByProvider(Map.of(local.getUrl(), "QUARK"))).thenReturn(Map.of(
                local.getUrl(), new LinkCheckResult(local.getUrl(), true, true, "valid")));
        when(gyingSourceClient.post(eq("/publish"), any())).thenReturn(Map.of(
                "action", "published",
                "sourceId", "NEW01",
                "site", Map.of("code", 200)));

        Map<String, Object> result = service.ensureMovieResource("mv", "EGER");

        assertEquals("PARTIAL", result.get("status"));
        assertEquals(42L, result.get("resourceId"));
        assertEquals(false, result.get("transferMode"));
        verify(transferRunnerService, never()).submitOne(any());
    }

    @Test
    void ensureMoviePublishesBothQuarkAndXunleiProviders() {
        MovieMetadata movie = movie("XL1", "测试剧集", "tv", "TRAILER");
        String quarkUrl = "https://pan.quark.cn/s/public-quark";
        String xunleiUrl = "https://pan.xunlei.com/s/public-xunlei?pwd=abcd";
        when(gyingSourceClient.get("/movie/tv/XL1"))
                .thenReturn(Map.of(
                        "title", movie.getTitleCn(),
                        "resources", List.of(
                                Map.of("source_id", "Q1", "provider", "QUARK", "title", "夸克", "url", quarkUrl),
                                Map.of("source_id", "X1", "provider", "XUNLEI", "title", "迅雷", "url", xunleiUrl)),
                        "ownResources", List.of()))
                .thenReturn(Map.of(
                        "title", movie.getTitleCn(),
                        "resources", List.of(),
                        "ownResources", List.of(Map.of("source_id", "OWN-Q1", "url", quarkUrl, "provider", "QUARK"))))
                .thenReturn(Map.of(
                        "title", movie.getTitleCn(),
                        "resources", List.of(),
                        "ownResources", List.of(
                                Map.of("source_id", "OWN-Q1", "url", quarkUrl, "provider", "QUARK"),
                                Map.of("source_id", "OWN-X1", "url", "https://pan.xunlei.com/s/own", "provider", "XUNLEI"))));
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", movie.getId()));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        ResourceLink localQuark = new ResourceLink();
        localQuark.setId(302L);
        localQuark.setMovieId(movie.getId());
        localQuark.setProvider("QUARK");
        localQuark.setUrl(quarkUrl);
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false)))
                .thenReturn(localQuark)
                .thenReturn((ResourceLink) null);
        when(resourceLinkService.updateById(any(ResourceLink.class))).thenReturn(true);
        when(panSouClient.checkLinksByProvider(any())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            Map<String, LinkCheckResult> checks = new java.util.LinkedHashMap<>();
            links.forEach((url, provider) -> checks.put(url, new LinkCheckResult(url, true, true, "valid")));
            return checks;
        });

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(101L);
        when(discoveryService.getOne(any(Wrapper.class), eq(false))).thenReturn(null);
        when(discoveryService.save(any())).thenAnswer(invocation -> {
            ((ResourceDiscoveryResult) invocation.getArgument(0)).setId(discovery.getId());
            return true;
        });
        XunleiTransferTask task = new XunleiTransferTask();
        task.setId(202L);
        AtomicReference<XunleiTransferTask> taskRef = new AtomicReference<>();
        when(xunleiTransferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(null);
        when(xunleiTransferTaskService.save(any())).thenAnswer(invocation -> {
            XunleiTransferTask saved = invocation.getArgument(0);
            saved.setId(task.getId());
            taskRef.set(saved);
            return true;
        });
        when(xunleiTransferTaskService.getById(task.getId())).thenAnswer(invocation -> taskRef.get());
        when(xunleiTransferRunnerService.submitOne(task.getId())).thenAnswer(invocation -> {
            taskRef.get().setShareUrl("https://pan.xunlei.com/s/own");
            return new QuarkTransferRunResult();
        });
        ResourceHubPublishResult publish = new ResourceHubPublishResult();
        publish.getResourceIds().add(303L);
        when(publishService.publishDiscovery(discovery.getId())).thenReturn(publish);
        ResourceLink localXunlei = new ResourceLink();
        localXunlei.setId(303L);
        localXunlei.setMovieId(movie.getId());
        localXunlei.setProvider("XUNLEI");
        localXunlei.setUrl("https://pan.xunlei.com/s/own");
        when(resourceLinkService.getById(303L)).thenReturn(localXunlei);
        when(gyingSourceClient.post(eq("/publish"), any()))
                .thenReturn(Map.of("sourceId", "OWN-Q1"), Map.of("sourceId", "OWN-X1"));

        Map<String, Object> result = service.ensureMovieResource("tv", "XL1");

        assertEquals("PUBLISHED", result.get("status"));
        assertEquals(2, result.get("providersPublished"));
        verify(xunleiTransferRunnerService).submitOne(task.getId());
        verify(transferRunnerService, never()).submitOne(any());
        verify(gyingSourceClient, times(2)).post(eq("/publish"), any());
    }

    @Test
    void ensureMovieRoutesInvalidPublishedResourceToHealthRepairWithoutRepublishing() {
        MovieMetadata movie = movie("dlvj", "气体人第一号", "tv", "AVAILABLE");
        String url = "https://pan.quark.cn/s/dead";
        when(gyingSourceClient.get("/movie/tv/dlvj")).thenReturn(Map.of(
                "title", "气体人第一号",
                "resources", List.of(),
                "ownResources", List.of(Map.of(
                        "source_id", "SITE-DEAD",
                        "url", url,
                        "provider", "QUARK"))));
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", movie.getId()));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(panSouClient.checkLinksByProvider(Map.of(url, "QUARK"))).thenReturn(Map.of(
                url, new LinkCheckResult(url, true, false, "invalid")));

        Map<String, Object> result = service.ensureWeeklyMovieResource("tv", "dlvj");

        assertEquals("ALREADY_PUBLISHED_NEEDS_REPAIR", result.get("status"));
        assertEquals(true, result.get("repairRequired"));
        assertEquals("SITE-DEAD", result.get("sourceId"));
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @Test
    void searchCandidatesExcludesGyingMoviesWithoutCloudResources() {
        when(gyingSourceClient.get(eq("/search"), any())).thenReturn(Map.of(
                "items", List.of(
                        Map.of("typeCode", "mv", "mid", "with-link", "title", "有资源影片", "year", 2026),
                        Map.of("typeCode", "mv", "mid", "without-link", "title", "空资源影片", "year", 2026))));
        when(gyingSourceClient.get("/movie/mv/with-link")).thenReturn(Map.of(
                "resources", List.of(Map.of(
                        "provider", "QUARK",
                        "url", "https://pan.quark.cn/s/owned"))));
        when(gyingSourceClient.get("/movie/mv/without-link")).thenReturn(Map.of(
                "resources", List.of()));
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of());

        List<MovieSearchCandidate> candidates = service.searchCandidates("影片", 10);

        assertEquals(List.of("with-link"), candidates.stream()
                .map(MovieSearchCandidate::getSourceId)
                .toList());
    }

    @Test
    void suggestionsReadOnlyOneSearchWithoutFetchingEveryMovieResourceDirectory() {
        when(gyingSourceClient.get(eq("/search"), any())).thenReturn(Map.of("items", List.of(
                Map.of("typeCode", "mv", "mid", "avengers", "title", "复仇者联盟2：奥创纪元", "year", 2015),
                Map.of("typeCode", "tv", "mid", "unrelated", "title", "东京复仇者", "year", 2023))));
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of());
        List<MovieSearchCandidate> suggestions = service.suggestCandidates("复仇者联盟2", 10);
        assertEquals(List.of("avengers"), suggestions.stream().map(MovieSearchCandidate::getSourceId).toList());
        verify(gyingSourceClient).get(eq("/search"), any());
        verifyNoMoreInteractions(gyingSourceClient);
        verifyNoInteractions(resourceLinkService, discoveryService, transferTaskService, transferRunnerService, publishService);
    }

    @Test
    void ensureMovieUsesCanonicalLocalMovieButPublishesToSiteMovieId() {
        MovieMetadata canonical = movie("tmdb_movie_1368314", "鬼上车", "mv", "TRAILER");
        canonical.setYear(2026);
        ResourceLink local = new ResourceLink();
        local.setId(77L);
        local.setMovieId(canonical.getId());
        local.setName("鬼上车 4K HDR");
        local.setType("DISK");
        local.setProvider("QUARK");
        local.setUrl("https://pan.quark.cn/s/ghost");
        local.setStatus("ACTIVE");
        local.setAuditStatus(1);

        when(gyingSourceClient.get("/movie/mv/x01w"))
                .thenReturn(Map.of(
                        "title", "鬼上车",
                        "year", 2026,
                        "resources", List.of(),
                        "ownResources", List.of()))
                .thenReturn(Map.of(
                        "title", "鬼上车",
                        "year", 2026,
                        "resources", List.of(),
                        "ownResources", List.of(Map.of(
                                "source_id", "GHOST1",
                                "url", local.getUrl()))));
        when(movieService.getById("x01w")).thenReturn(null);
        when(movieService.getById(canonical.getId())).thenReturn(canonical);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(canonical));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("XUNLEI") ? null : local;
        });
        when(resourceLinkService.updateById(local)).thenReturn(true);
        when(panSouClient.checkLinksByProvider(Map.of(local.getUrl(), "QUARK"))).thenReturn(Map.of(
                local.getUrl(), new LinkCheckResult(local.getUrl(), true, true, "valid")));
        when(gyingSourceClient.post(eq("/publish"), any())).thenReturn(Map.of(
                "sourceId", "GHOST1",
                "site", Map.of("code", 200)));

        Map<String, Object> result = service.ensureMovieResource("mv", "x01w");

        assertEquals("PARTIAL", result.get("status"));
        assertEquals(canonical.getId(), result.get("localMovieId"));
        ArgumentCaptor<Map<String, Object>> ingestPayload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/ingest"), ingestPayload.capture());
        assertEquals(canonical.getId(), ingestPayload.getValue().get("targetMovieId"));
        ArgumentCaptor<Map<String, Object>> publishPayload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/publish"), publishPayload.capture());
        assertEquals("x01w", publishPayload.getValue().get("mid"));
    }

    @Test
    void ensureRemainingSeasonsDiscoversAndSavesGyingIdentity() {
        MovieMetadata movie = movie("tmdb_tv_100", "示例剧", "tv", "TRAILER");
        movie.setYear(2024);
        movie.setSeason(1);
        movie.setTmdbId(100L);
        movie.setTmdbType("tv");

        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(movieService.getById("GY100")).thenReturn(null);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceClient.get("/catalog?typeCode=tv&sort=score&page=1&limit=60"))
                .thenReturn(Map.of("items", List.of(Map.of(
                        "typeCode", "tv",
                        "mid", "GY100",
                        "title", "示例剧",
                        "year", 2024,
                        "season", 1))));
        when(gyingSourceClient.get("/series?typeCode=tv&mid=GY100&maxPages=2"))
                .thenReturn(Map.of("items", List.of()));

        Map<String, Object> result = service.ensureRemainingSeasons(movie.getId(), 2);

        assertEquals(1, result.get("discovered"));
        ArgumentCaptor<MovieSourceIdentity> identityCaptor = ArgumentCaptor.forClass(MovieSourceIdentity.class);
        verify(sourceIdentityService, times(2)).save(identityCaptor.capture());
        MovieSourceIdentity gyingIdentity = identityCaptor.getAllValues().stream()
                .filter(identity -> "GYING".equals(identity.getSource()))
                .findFirst()
                .orElseThrow();
        assertEquals(movie.getId(), gyingIdentity.getMovieId());
        assertEquals("GY100", gyingIdentity.getExternalId());
        assertEquals("AUTO", gyingIdentity.getMatchStatus());
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/ingest"), payload.capture());
        assertEquals(false, payload.getValue().get("includeResources"));
    }

    @Test
    void repairMissingPostersFallsBackToTmdbWithoutGyingIdentity() throws Exception {
        MovieMetadata movie = movie("tmdb_movie_200", "海报测试", "mv", "AVAILABLE");
        movie.setTmdbId(200L);
        movie.setTmdbType("movie");
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(tmdbClient.fetchDetails("movie", 200L))
                .thenReturn(new ObjectMapper().readTree("{\"id\":200,\"poster_path\":\"/poster.jpg\"}"));
        when(posterStorageService.storeTmdbPoster("movie", 200L, "/poster.jpg"))
                .thenReturn("tmdb/movie/200/poster.jpg");

        Map<String, Object> result = service.repairMissingPosters(10);

        assertEquals(1, result.get("repaired"));
        assertEquals("tmdb/movie/200/poster.jpg", movie.getPosterUrl());
        verify(movieService).updateById(movie);
        verify(gyingSourceClient, never()).post(eq("/poster"), any());
    }

    @Test
    void repairMoviePosterDoesNotReportSuccessWhenGyingReturnsNoPoster() {
        MovieMetadata movie = movie("gying_mv_vPW8", "钢铁侠", "mv", "AVAILABLE");
        MovieSourceIdentity identity = new MovieSourceIdentity();
        identity.setMovieId(movie.getId());
        identity.setSource("GYING");
        identity.setSourceType("mv");
        identity.setExternalId("vPW8");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(gyingSourceClient.post(eq("/poster"), any()))
                .thenReturn(Map.of("status", "FAILED", "reason", "image unavailable"));

        Map<String, Object> result = service.repairMoviePoster(movie.getId());

        assertEquals("SKIPPED", result.get("status"));
        assertTrue(String.valueOf(result.get("reason")).contains("保留原图"));
        verify(movieService, never()).updateById(any());
    }

    @Test
    void ensureLocalMovieUsesStrictSearchMatchBeforeCatalogFallback() {
        MovieMetadata movie = movie("tmdb_movie_1275779", "揭秘日", "mv", "TRAILER");
        movie.setTitleEn("Disclosure Day");
        movie.setYear(2026);
        movie.setSeason(1);
        movie.setTmdbId(1275779L);
        movie.setTmdbType("movie");
        movie.setDirectors(List.of("史蒂文·斯皮尔伯格"));
        movie.setActors(List.of("艾米莉·布朗特"));

        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(movieService.getById("0pEK")).thenReturn(null);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceClient.get("/recent?limit=100"))
                .thenReturn(Map.of("items", List.of()));
        when(gyingSourceClient.get("/search", Map.of(
                "q", "揭秘日", "typeCode", "mv", "mode", 3, "limit", 20)))
                .thenReturn(Map.of("items", List.of(
                        Map.of(
                                "typeCode", "mv",
                                "mid", "0pEK",
                                "title", "揭秘日",
                                "titleEn", "Disclosure Day",
                                "year", 2026,
                                "directors", List.of("史蒂文·斯皮尔伯格"),
                                "actors", List.of("艾米莉·布朗特")),
                        Map.of(
                                "typeCode", "mv",
                                "mid", "xR48",
                                "title", "临近的揭秘日",
                                "titleEn", "The Day Before Disclosure",
                                "year", 2010,
                                "directors", List.of("Terje Toftenes"),
                                "actors", List.of("Edgar D. Mitchell")))));
        when(gyingSourceClient.get("/movie/mv/0pEK"))
                .thenReturn(Map.of(
                        "title", "揭秘日",
                        "titleEn", "Disclosure Day",
                        "year", 2026,
                        "directors", List.of("史蒂文·斯皮尔伯格"),
                        "actors", List.of("艾米莉·布朗特"),
                        "resources", List.of(),
                        "ownResources", List.of(Map.of(
                                "source_id", "OWN01",
                                "url", "https://pan.quark.cn/s/own"))));
        when(gyingSourceClient.post(eq("/ingest"), any()))
                .thenReturn(Map.of("movieId", movie.getId()));
        when(panSouClient.checkLinksByProvider(any()))
                .thenReturn(Map.of("https://pan.quark.cn/s/own",
                        new LinkCheckResult("https://pan.quark.cn/s/own", true, true, "ok")));

        Map<String, Object> result = service.ensureLocalMovieResource(movie.getId());

        assertEquals("PARTIAL", result.get("status"));
        assertEquals("0pEK", result.get("mid"));
        ArgumentCaptor<MovieSourceIdentity> identities =
                ArgumentCaptor.forClass(MovieSourceIdentity.class);
        verify(sourceIdentityService, times(4)).save(identities.capture());
        MovieSourceIdentity searchIdentity = identities.getAllValues().stream()
                .filter(identity -> "STRICT_SEARCH_METADATA".equals(identity.getMatchMethod()))
                .findFirst()
                .orElseThrow();
        assertEquals("0pEK", searchIdentity.getExternalId());
        assertEquals(0, searchIdentity.getSeason());
        verify(gyingSourceClient, never())
                .get("/catalog?typeCode=mv&sort=score&page=1&limit=60");
    }

    @Test
    void discoversStrictGyingQuarkResourcesBeforePanSou() {
        MovieMetadata movie = movie("tmdb_tv_1431", "犯罪现场调查", "tv", "TRAILER");
        movie.setSeason(1);
        MovieSourceIdentity identity = new MovieSourceIdentity();
        identity.setMovieId(movie.getId());
        identity.setSource("GYING");
        identity.setSourceType("tv");
        identity.setExternalId("E9xe");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(gyingSourceClient.get("/movie/tv/E9xe")).thenReturn(Map.of(
                "title", "犯罪现场调查 第一季",
                "resources", List.of(Map.of(
                        "title", "犯罪现场调查 全15季 1080P",
                        "provider", "QUARK",
                        "url", "https://pan.quark.cn/s/csi",
                        "source_id", "DRKXX"))));

        List<DiscoveredResource> resources = service.discoverResources(movie, 5);

        assertEquals(1, resources.size());
        assertEquals("GYING", resources.get(0).getSource());
        assertEquals("DRKXX", resources.get(0).getSourceRef());
    }

    @Test
    void automaticCatalogBatchReadsFullPageButOnlyIngestsRemainingItems() {
        MovieMetadata saved = movie("gying_mv_NEW2", "续采电影", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=3&limit=100"))
                .thenReturn(Map.of("items", List.of(
                        Map.of("mid", "DONE1", "title", "已处理电影", "year", 2026),
                        Map.of("mid", "NEW2", "title", "续采电影", "year", 2026))));
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of());
        when(movieService.getById("gying_mv_NEW2")).thenReturn(saved);
        MovieSourceIdentity identity = catalogIdentity(saved.getId(), "mv", "NEW2");
        AtomicReference<MovieSourceIdentity> visibleIdentity = new AtomicReference<>();
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> visibleIdentity.get());
        when(sourceIdentityService.update(any(Wrapper.class))).thenReturn(true);
        when(gyingSourceClient.get("/resources/mv/NEW2")).thenReturn(Map.of("resources", List.of()));
        when(gyingSourceClient.post(eq("/ingest"), any())).thenAnswer(call -> {
            visibleIdentity.set(identity);
            return Map.of("movieId", saved.getId());
        });
        Map<String, Object> result = service.syncCatalogMetadata("HITS_MOVIE", 3, 1, 1);
        assertEquals(2, result.get("pageSize"));
        assertEquals(1, result.get("processed"));
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/ingest"), payload.capture());
        assertEquals("NEW2", payload.getValue().get("mid"));
        assertEquals(false, payload.getValue().get("includeResources"));
    }

    @Test
    void automaticCatalogImmediatelySkipsPreviouslyCollectedExactIdentity() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(1, result.get("processed"));
        assertEquals(1, result.get("skipped"));
        assertEquals(0, result.get("linked"));
        assertEquals(0, result.get("directResourceLinks"));
        assertEquals(List.of("canonical"), result.get("movieIds"));
        verify(gyingSourceClient, never()).get("/resources/mv/DONE1");
        verify(gyingSourceClient, never()).get("/movie/mv/DONE1");
        verify(gyingSourceClient, never()).post(anyString(), anyMap());
        verify(sourceIdentityService, never()).updateById(any(MovieSourceIdentity.class));
        verify(sourceIdentityService, never()).update(any(Wrapper.class));
        ArgumentCaptor<Wrapper<MovieSourceIdentity>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(sourceIdentityService).getOne(query.capture(), eq(false));
        assertTrue(query.getValue().getSqlSegment().contains("BINARY external_id"));
        assertEquals("{\"score\":80,\"reasons\":\"EXACT_TITLE,TYPE,YEAR\"}", identity.getEvidenceJson());
    }

    @Test
    void accountOnlyLegacyTorrentRowsCannotProveCompletedAutomaticCollection() {
        stubAutomaticCatalogMovie();
        when(resourceLinkService.count(any(Wrapper.class))).thenAnswer(call -> {
            Wrapper<ResourceLink> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            var values = ((com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ResourceLink>) query).getParamNameValuePairs().values();
            if (values.contains("DISK")) return 0L;
            assertFalse(sql.contains("type IN"), "Legacy GYING torrents may contain account-only /dbt tickets");
            assertFalse(values.contains("MAGNET"));
            assertTrue(values.contains("GYING_P2P_ARCHIVE"));
            assertTrue(values.contains("TORRENT"));
            return 0L; // Only old account-only torrents exist; no qualifying magnet or owned archive.
        });
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(0, result.get("skipped"));
        verify(gyingSourceClient).get("/resources/mv/DONE1");
    }

    @Test
    void partialMagnetPersistenceWithoutOwnedArchiveRetainsTheAutomaticRetry() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        when(resourceLinkService.count(any(Wrapper.class))).thenAnswer(call -> legacyMagnetOnlyCount(call.getArgument(0)));
        when(gyingSourceClient.get("/resources/mv/DONE1")).thenReturn(Map.of("resources", List.of(
                catalogMagnet("a", "1080P"), catalogMagnet("b", "4K"))));
        when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(true, false, true, true);
        var partial = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(1, partial.get("directResourceFailures"));
        assertFalse(identity.getEvidenceJson().contains("catalogCollection"));
        var retry = service.syncCatalogMetadata("CSCORE_MOVIE", 2, 10, 0);
        assertEquals(0, retry.get("skipped"));
        assertEquals(0, retry.get("directResourceFailures"));
        verify(gyingSourceClient, times(2)).get("/resources/mv/DONE1");
        assertTrue(identity.getEvidenceJson().contains("catalogCollection"));
    }

    @Test
    void failedArchiveEnqueueAfterMagnetPersistenceDoesNotSkipTheNextAutomaticAttempt() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        when(resourceLinkService.count(any(Wrapper.class))).thenAnswer(call -> legacyMagnetOnlyCount(call.getArgument(0)));
        when(gyingSourceClient.get("/resources/mv/DONE1")).thenReturn(Map.of("resources", List.of(catalogMagnet("a", "1080P"))));
        when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(true);
        var archives = mock(P2pArchiveTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        org.mockito.Mockito.doThrow(new IllegalStateException("fixture enqueue unavailable")).doNothing()
                .when(archives).enqueue(eq("canonical"), eq("mv"), eq("DONE1"), any());
        var failed = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(1, failed.get("directResourceFailures"));
        assertFalse(identity.getEvidenceJson().contains("catalogCollection"));
        var retry = service.syncCatalogMetadata("CSCORE_MOVIE", 2, 10, 0);
        assertEquals(0, retry.get("skipped"));
        assertEquals(0, retry.get("directResourceFailures"));
        verify(archives, times(2)).enqueue(eq("canonical"), eq("mv"), eq("DONE1"), any());
        verify(gyingSourceClient, times(2)).get("/resources/mv/DONE1");
    }

    @Test
    void exactCatalogIdentityChoosesTheRequestedSeasonBeforeTheConfidenceLimit() {
        MovieMetadata movie = movie("canonical3", "同一剧 第三季", "tv", "AVAILABLE");
        movie.setYear(2026); movie.setSeason(3);
        MovieSourceIdentity season2 = catalogIdentity("canonical2", "tv", "SERIES1"); season2.setSeason(2);
        MovieSourceIdentity season3 = catalogIdentity("canonical3", "tv", "SERIES1"); season3.setSeason(3); season3.setId(813L);
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MovieSourceIdentity>) call.getArgument(0);
            String sql = query.getSqlSegment();
            return sql.contains("season =") && query.getParamNameValuePairs().containsValue(3) ? season3 : season2;
        });
        when(movieService.getById("canonical3")).thenReturn(movie);
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        when(gyingSourceClient.get("/catalog?typeCode=tv&sort=hits&page=1&limit=100"))
                .thenReturn(Map.of("items", List.of(Map.of("mid", "SERIES1", "title", "同一剧 第三季", "year", 2026, "season", 3))));
        var result = service.syncCatalogMetadata("HITS_TV", 1, 10, 0);
        assertEquals(1, result.get("skipped"));
        assertEquals(0, result.get("failed"));
        assertEquals(List.of("canonical3"), result.get("movieIds"));
        verify(gyingSourceClient, never()).get("/resources/tv/SERIES1");
    }

    private long legacyMagnetOnlyCount(Wrapper<ResourceLink> wrapper) {
        wrapper.getSqlSegment();
        var parameters = ((com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ResourceLink>) wrapper).getParamNameValuePairs();
        return parameters.containsValue("GYING_P2P_ARCHIVE") ? 0L : 1L;
    }

    private Map<String, Object> catalogMagnet(String hashCharacter, String quality) {
        return Map.of("type", "MAGNET", "provider", "P2P", "quality", quality,
                "url", "magnet:?xt=urn:btih:" + hashCharacter.repeat(40), "source_ref", "BT" + quality);
    }

    @Test
    void automaticEmptyResourceCollectionIsCheckpointedAndSkippedAcrossCatalogs() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        var first = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(0, first.get("skipped"));
        assertEquals(0, first.get("directResourceFailures"));
        assertTrue(identity.getEvidenceJson().contains("catalogCollection"));
        var second = service.syncCatalogMetadata("CSCORE_MOVIE", 2, 10, 0);
        assertEquals(1, second.get("skipped"));
        assertEquals(1, second.get("processed"));
        verify(gyingSourceClient, times(1)).get("/resources/mv/DONE1");
        verify(sourceIdentityService, times(1)).update(any(Wrapper.class));
        verifyNoInteractions(transferTaskService, transferRunnerService, xunleiTransferTaskService,
                xunleiTransferRunnerService, publishService);
    }

    @Test
    void catalogChangesInvalidateTheSuccessfulCollectionFingerprint() {
        stubAutomaticCatalogMovie();
        service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=cscore&page=2&limit=100"))
                .thenReturn(Map.of("items", List.of(Map.of("mid", "DONE1", "title", "电影别名", "year", 2026))));
        MovieMetadata movie = movie("canonical", "已采集电影", "mv", "AVAILABLE");
        movie.setTitleEn("电影别名"); movie.setYear(2026);
        when(movieService.getById("canonical")).thenReturn(movie);
        var changed = service.syncCatalogMetadata("CSCORE_MOVIE", 2, 10, 0);
        assertEquals(0, changed.get("skipped"));
        assertEquals(0, changed.get("directResourceFailures"));
        verify(gyingSourceClient, times(2)).get("/resources/mv/DONE1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"upstream", "malformed", "identity", "checkpoint"})
    void incompleteAutomaticResourceCollectionCannotBecomeACompletedDuplicate(String failure) {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        if ("upstream".equals(failure)) when(gyingSourceClient.get("/resources/mv/DONE1"))
                .thenThrow(new IllegalStateException("fixture source unavailable")).thenReturn(Map.of("resources", List.of()));
        if ("malformed".equals(failure)) when(gyingSourceClient.get("/resources/mv/DONE1"))
                .thenReturn(Map.of()).thenReturn(Map.of("resources", List.of()));
        if ("identity".equals(failure)) when(gyingSourceClient.get("/resources/mv/DONE1"))
                .thenReturn(Map.of("mid", "OTHER", "resources", List.of())).thenReturn(Map.of("resources", List.of()));
        if ("checkpoint".equals(failure)) org.mockito.Mockito.doReturn(false)
                .doAnswer(call -> saveCatalogEvidence(call.getArgument(0), identity))
                .when(sourceIdentityService).update(any(Wrapper.class));
        var failed = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(1, failed.get("directResourceFailures"));
        assertFalse(identity.getEvidenceJson().contains("catalogCollection"));
        var retry = service.syncCatalogMetadata("CSCORE_MOVIE", 2, 10, 0);
        assertEquals(0, retry.get("skipped"));
        assertEquals(0, retry.get("directResourceFailures"));
        verify(gyingSourceClient, times(2)).get("/resources/mv/DONE1");
    }

    @Test
    void repeatedCatalogIdentityConsumesItsOffsetWithoutRepeatingResourceRequests() {
        stubAutomaticCatalogMovie();
        Map<String, Object> candidate = Map.of("mid", "DONE1", "title", "已采集电影", "year", 2026);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=1&limit=100"))
                .thenReturn(Map.of("items", List.of(candidate, candidate)));
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(2, result.get("processed"));
        assertEquals(1, result.get("linked"));
        assertEquals(1, result.get("skipped"));
        assertEquals(2, result.get("pageSize"));
        verify(gyingSourceClient, times(1)).get("/resources/mv/DONE1");
    }

    @Test
    void manualCatalogCollectionStillRefreshesPreviouslyCollectedFilms() {
        stubAutomaticCatalogMovie();
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=1&limit=10"))
                .thenReturn(Map.of("items", List.of(Map.of("mid", "DONE1", "title", "已采集电影", "year", 2026))));
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10);
        assertEquals(0, result.get("skipped"));
        verify(gyingSourceClient).get("/resources/mv/DONE1");
        verify(sourceIdentityService, never()).update(any(Wrapper.class));
    }

    @Test
    void sourceIdentityCaseCollisionIsNeverTreatedAsACompletedDuplicate() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        identity.setExternalId("done1");
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10, 0);
        assertEquals(0, result.get("skipped"));
        assertEquals(1, result.get("failed"));
        verify(gyingSourceClient, never()).get("/resources/mv/DONE1");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"TIME_MOVIE,mv,time", "TIME_TV,tv,time", "TIME_ANIME,ac,time",
            "SCORE_MOVIE,mv,score", "SCORE_TV,tv,score", "SCORE_ANIME,ac,score"})
    void newCatalogSourcesUseCorrectTypeAndNeverRequestBeyondPage50(String source, String type, String sort) {
        when(gyingSourceClient.get("/catalog?typeCode=" + type + "&sort=" + sort + "&page=50&limit=100"))
                .thenReturn(Map.of("items", List.of()));
        var result = service.syncCatalogMetadata(source, 51, 10, 0);
        assertEquals(50, result.get("page"));
        assertEquals(0, result.get("processed"));
        verify(gyingSourceClient).get("/catalog?typeCode=" + type + "&sort=" + sort + "&page=50&limit=100");
    }

    @Test void dailyUpdateSeedRequiresCompleteCollectionBeyondMetadataOrPartialP2p() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        Map<String, Object> candidate = Map.of("typeCode", "mv", "mid", "DONE1", "title",
                movieService.getById("canonical").getTitleCn(), "year", 2026);
        assertFalse(service.catalogUpdateComplete(candidate));
        verify(gyingSourceClient, never()).get("/resources/mv/DONE1");
        assertFalse(service.collectCatalogUpdate(candidate));
        assertTrue(identity.getEvidenceJson().contains("catalogCollection"));
        assertTrue(service.catalogUpdateComplete(candidate));
        verify(gyingSourceClient).get("/resources/mv/DONE1");
    }

    @Test void dailyUpdateP2pFailureNeverRecordsCompletionAndKeepsExactIdentityForRetry() {
        MovieSourceIdentity identity = stubAutomaticCatalogMovie();
        Map<String, Object> candidate = Map.of("typeCode", "mv", "mid", "DONE1", "title",
                movieService.getById("canonical").getTitleCn(), "year", 2026);
        when(gyingSourceClient.get("/resources/mv/DONE1")).thenReturn(Map.of("resources", List.of(catalogMagnet("a", "1080P"))));
        when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.collectCatalogUpdate(candidate));
        assertFalse(identity.getEvidenceJson().contains("catalogCollection"));
        assertFalse(service.catalogUpdateComplete(candidate));
        verify(sourceIdentityService, never()).update(any(Wrapper.class));
    }

    @Test void dailyUpdateHeadFetchHasNoPerMovieEnrichmentAndRejectsMissingItems() {
        Map<String,Object> candidate = Map.of("mid", "HEAD1", "title", "Head Film", "year", 2026);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=time&page=1&limit=100")).thenReturn(Map.of("items", List.of(candidate)));
        assertEquals(List.of(candidate), service.catalogUpdateHead("TIME_MOVIE", 1));
        verifyNoInteractions(tmdbClient, movieService, sourceIdentityService, resourceLinkService, discoveryService,
                transferTaskService, transferRunnerService, publishService);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=time&page=2&limit=100")).thenReturn(Map.of());
        assertThrows(IllegalStateException.class, () -> service.catalogUpdateHead("TIME_MOVIE", 2));
        assertThrows(IllegalArgumentException.class, () -> service.catalogUpdateHead("TIME_MOVIE", 3));
    }

    private MovieSourceIdentity catalogIdentity(String movieId, String type, String mid) {
        MovieSourceIdentity identity = new MovieSourceIdentity();
        identity.setId(810L); identity.setMovieId(movieId); identity.setSource("GYING");
        identity.setSourceType(type); identity.setExternalId(mid); identity.setSeason("mv".equals(type) ? 0 : 1);
        identity.setMatchStatus("AUTO"); identity.setConfidence(java.math.BigDecimal.valueOf(80));
        identity.setEvidenceJson("{\"score\":80,\"reasons\":\"EXACT_TITLE,TYPE,YEAR\"}");
        return identity;
    }

    private MovieSourceIdentity stubAutomaticCatalogMovie() {
        MovieMetadata movie = movie("canonical", "已采集电影", "mv", "AVAILABLE"); movie.setYear(2026);
        MovieSourceIdentity identity = catalogIdentity("canonical", "mv", "DONE1");
        when(movieService.getById("canonical")).thenReturn(movie);
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(sourceIdentityService.update(any(Wrapper.class))).thenAnswer(call -> saveCatalogEvidence(call.getArgument(0), identity));
        Map<String, Object> response = Map.of("items", List.of(Map.of("mid", "DONE1", "title", "已采集电影", "year", 2026)));
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=1&limit=100")).thenReturn(response);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=cscore&page=2&limit=100")).thenReturn(response);
        when(gyingSourceClient.get("/resources/mv/DONE1")).thenReturn(Map.of("resources", List.of()));
        return identity;
    }

    private boolean saveCatalogEvidence(Wrapper<MovieSourceIdentity> wrapper, MovieSourceIdentity identity) {
        String where = wrapper.getSqlSegment();
        assertTrue(where.contains("BINARY CAST(evidence_json AS CHAR) = BINARY"));
        assertTrue(where.contains("BINARY movie_id = BINARY"));
        var parameters = ((com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<MovieSourceIdentity>) wrapper).getParamNameValuePairs();
        String evidence = parameters.values().stream().filter(value -> value instanceof String text && text.contains("catalogCollection"))
                .map(String::valueOf).findFirst().orElseThrow();
        identity.setEvidenceJson(evidence);
        return true;
    }

    @Test
    void syncCatalogMetadataDoesNotImportThirdPartyResources() {
        MovieMetadata saved = movie("gying_mv_NEW1", "目录电影", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=1&limit=10"))
                .thenReturn(Map.of("items", List.of(Map.of(
                        "typeCode", "mv",
                        "mid", "NEW1",
                        "title", "目录电影",
                        "year", 2026))));
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of());
        when(movieService.getById("gying_mv_NEW1")).thenReturn(saved);
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", saved.getId()));

        when(gyingSourceClient.get("/resources/mv/NEW1")).thenReturn(Map.of("resources", List.of(
                Map.of("type", "MAGNET", "provider", "P2P", "url", "magnet:?xt=urn:btih:fixture", "title", "磁力"),
                Map.of("type", "TORRENT", "provider", "P2P", "url", "https://example.invalid/test.torrent", "title", "种子"),
                Map.of("type", "DISK", "provider", "QUARK", "url", "https://pan.quark.cn/s/ignored"))));
        when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(true);
        Map<String, Object> result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10);

        assertEquals(1, result.get("inserted"));
        assertEquals(2, result.get("directResourceLinks"));
        ArgumentCaptor<ResourceLink> links = ArgumentCaptor.forClass(ResourceLink.class);
        verify(resourceLinkService, times(2)).save(links.capture());
        assertEquals(List.of("MAGNET", "TORRENT"), links.getAllValues().stream().map(ResourceLink::getType).toList());
        verifyNoInteractions(transferTaskService, transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
        assertEquals(List.of(saved.getId()), result.get("movieIds"));
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).post(eq("/ingest"), payload.capture());
        assertEquals(false, payload.getValue().get("includeResources"));
        assertEquals("gying_mv_NEW1", payload.getValue().get("targetMovieId"));
    }


    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "https://www.xn--wcv59z.com/dbt/naWV",
            "https://mirror.example/dbt/BT1/rotating-ticket",
            "https://mirror.example/DBT/BT1?ticket=fixture",
            "https://mirror.example/%64bt/BT1/ticket"})
    void accountOnlyTorrentIsNeverStoredOrUsedAsPublicResource(String url) {
        stubP2pCatalog(List.of(Map.of("type", "TORRENT", "provider", "P2P", "url", url,
                "source_ref", "BT1", "title", "目录电影 1080p 中字")));
        var archives = mock(P2pArchiveTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        assertEquals(0, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        verifyNoInteractions(resourceLinkService, archives, discoveryService, transferTaskService,
                transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void archiveReceivesPairedTorrentWithoutPersistingItsAccountUrl(boolean legacySource) {
        Map<String, Object> magnet = new java.util.LinkedHashMap<>(Map.of("type", "MAGNET", "provider", "P2P",
                "url", "magnet:?xt=urn:btih:" + "a".repeat(40), "source_ref", "BT1",
                "quality", "1080P", "subtitle", "中文字幕（来源标注）"));
        magnet.put("archive_torrent", !legacySource);
        Map<String, Object> torrent = Map.of("type", "TORRENT", "provider", "P2P",
                "url", "https://www.xn--wcv59z.com/dbt/BT1/ticket", "source_ref", "BT1");
        stubP2pCatalog(legacySource ? List.of(torrent, magnet) : List.of(magnet));
        when(resourceLinkService.save(any(ResourceLink.class))).thenAnswer(call -> {
            ((ResourceLink) call.getArgument(0)).setId(91L); return true;
        });
        var archives = mock(P2pArchiveTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        assertEquals(1, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        var saved = ArgumentCaptor.forClass(ResourceLink.class);
        verify(resourceLinkService).save(saved.capture());
        assertEquals("MAGNET", saved.getValue().getType());
        var selection = ArgumentCaptor.forClass(List.class);
        verify(archives).enqueue(eq("gying_mv_NEW1"), eq("mv"), eq("NEW1"), selection.capture());
        List<ResourceLink> selected = selection.getValue();
        assertEquals(2, selected.size());
        ResourceLink internal = selected.get(1);
        assertEquals("TORRENT", internal.getType()); assertEquals("BT1", internal.getSourceRef());
        assertNull(internal.getId()); assertNull(internal.getUrl());
        P2pArchiveTaskService.validateSelection("gying_mv_NEW1", selected);
        verifyNoInteractions(discoveryService, transferTaskService, transferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
    }

    @Test
    void legacySourceTorrentSubtitleEvidenceIsPreservedOnThePairedMagnet() {
        stubP2pCatalog(List.of(
                Map.of("type", "MAGNET", "provider", "P2P", "source_ref", "BT1", "quality", "1080P",
                        "url", "magnet:?xt=urn:btih:" + "a".repeat(40)),
                Map.of("type", "TORRENT", "provider", "P2P", "source_ref", "BT1", "quality", "1080P",
                        "url", "https://www.xn--wcv59z.com/dbt/BT1/ticket", "subtitle", "中文字幕（来源标注）")));
        when(resourceLinkService.save(any(ResourceLink.class))).thenAnswer(call -> {
            ((ResourceLink) call.getArgument(0)).setId(91L); return true;
        });
        var archives = mock(P2pArchiveTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        assertEquals(1, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        var selection = ArgumentCaptor.forClass(List.class);
        verify(archives).enqueue(eq("gying_mv_NEW1"), eq("mv"), eq("NEW1"), selection.capture());
        List<ResourceLink> selected = selection.getValue();
        assertTrue(selected.stream().allMatch(P2pArchiveTaskService::hasChinese));
        P2pArchiveTaskService.validateSelection("gying_mv_NEW1", selected);
    }

    @Test
    void repeatedMagnetIsUpdatedByUrlWithoutTorrentIdentityFallback() {
        String url = "magnet:?xt=urn:btih:" + "a".repeat(40);
        stubP2pCatalog(List.of(Map.of("type", "MAGNET", "provider", "P2P", "url", url, "source_id", "BT1")));
        ResourceLink existing = new ResourceLink(); existing.setId(92L); existing.setMovieId("gying_mv_NEW1");
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(null, existing);
        when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(true);
        when(resourceLinkService.updateById(existing)).thenReturn(true);
        assertEquals(1, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        assertEquals(1, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        assertEquals(url, existing.getUrl());
        assertEquals("BT1", existing.getSourceRef());
        verify(resourceLinkService).save(any(ResourceLink.class));
        verify(resourceLinkService).updateById(existing);
        verify(resourceLinkService, times(2)).getOne(any(Wrapper.class), eq(false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unsuccessfulP2pPersistenceIsAuditedWithoutDiscardingMetadata(boolean update) {
        stubP2pCatalog(List.of(Map.of("type", "MAGNET", "provider", "P2P",
                "url", "magnet:?xt=urn:btih:" + "a".repeat(40))));
        if (update) {
            ResourceLink existing = new ResourceLink(); existing.setId(93L);
            when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(existing);
            when(resourceLinkService.updateById(existing)).thenReturn(false);
        } else {
            when(resourceLinkService.save(any(ResourceLink.class))).thenReturn(false);
        }
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10);
        assertEquals(1, result.get("inserted"));
        assertEquals(0, result.get("failed"));
        assertEquals(0, result.get("directResourceLinks"));
        assertEquals(1, result.get("directResourceFailures"));
        assertTrue(result.get("errors").toString().contains("IllegalStateException"));
        assertTrue(result.get("failedItems").toString().contains("stage=P2P"));
        verifyNoInteractions(discoveryService, transferTaskService, transferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
    }

    @Test
    void existingMetadataAlsoAuditsUpstreamP2pFailure() {
        stubP2pCatalog(List.of());
        MovieMetadata existing = movie("tmdb_mv_123", "目录电影", "mv", "UNKNOWN");
        existing.setYear(2026);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(existing));
        when(gyingSourceClient.get("/resources/mv/NEW1")).thenThrow(new IllegalStateException("fixture P2P unavailable"));
        var result = service.syncCatalogMetadata("HITS_MOVIE", 1, 10);
        assertEquals(1, result.get("linked"));
        assertEquals(0, result.get("inserted"));
        assertEquals(1, result.get("directResourceFailures"));
        verify(gyingSourceClient, never()).post(eq("/ingest"), any());
        verify(resourceLinkService, never()).save(any(ResourceLink.class));
    }


    @Test
    void newerSelectedReleaseReusesResolutionSlotAndQueuesOnlyMetadataFiles() {
        String url = "magnet:?xt=urn:btih:" + "b".repeat(40);
        stubP2pCatalog(List.of(Map.of("type", "MAGNET", "provider", "P2P", "url", url,
                "source_ref", "BTNEW", "quality", "1080P", "collection_slot", "1080P", "subtitle", "中文字幕（来源标注）")));
        ResourceLink existing = new ResourceLink(); existing.setId(95L); existing.setMovieId("gying_mv_NEW1");
        existing.setUrl("magnet:?xt=urn:btih:" + "a".repeat(40));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(null, existing);
        when(resourceLinkService.updateById(existing)).thenReturn(true);
        var archives = mock(P2pArchiveTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        assertEquals(1, service.syncCatalogMetadata("HITS_MOVIE", 1, 10).get("directResourceLinks"));
        assertEquals(95L, existing.getId()); assertEquals(url, existing.getUrl());
        assertEquals("1080P", existing.getQuality()); assertEquals("中文字幕（来源标注）", existing.getSubtitle());
        verify(resourceLinkService, never()).save(any());
        verify(archives).enqueue("gying_mv_NEW1", "mv", "NEW1", List.of(existing));
        verifyNoInteractions(transferTaskService, transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
    }

    private void stubP2pCatalog(List<Map<String, Object>> resources) {
        MovieMetadata saved = movie("gying_mv_NEW1", "目录电影", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=hits&page=1&limit=10"))
                .thenReturn(Map.of("items", List.of(Map.of("mid", "NEW1", "title", "目录电影", "year", 2026))));
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of());
        when(movieService.getById(saved.getId())).thenReturn(saved);
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", saved.getId()));
        when(gyingSourceClient.get("/resources/mv/NEW1")).thenReturn(Map.of("resources", resources));
    }

    @Test
    void checkPublishedResourcesMarksMappedInvalidLink() {
        String url = "https://pan.quark.cn/s/dead";
        ResourceLink local = new ResourceLink();
        local.setId(8L);
        local.setMovieId("EGER");
        local.setSourceRef("SITE1");
        local.setUrl(url);

        when(gyingSourceClient.get("/my-resources?limit=20")).thenReturn(Map.of(
                "items", List.of(Map.of(
                        "source_id", "SITE1",
                        "mid", "EGER",
                        "type_code", "mv",
                        "title", "后室 4K",
                        "url", url,
                        "provider", "QUARK"))));
        when(panSouClient.checkLinksByProvider(Map.of(url, "QUARK"))).thenReturn(Map.of(
                url, new LinkCheckResult(url, true, false, "invalid")));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(local);

        Map<String, Object> result = service.checkPublishedResources(20, true);

        assertEquals(1, result.get("invalid"));
        assertEquals("mv/EGER", ((List<Map<String, Object>>) result.get("items")).get(0).get("gyingResourceId"));
        assertEquals("INVALID", local.getLinkStatus());
        assertFalse(local.getLastCheckError().isBlank());
        verify(resourceLinkService).updateById(local);
    }

    @Test
    void checkPublishedResourcesBySourceIdsFiltersAndReportsMissingIds() {
        String url = "https://pan.quark.cn/s/dead";
        when(gyingSourceClient.get(eq("/my-resources"), any(Map.class))).thenReturn(Map.of(
                "items", List.of(Map.of(
                        "source_id", "SITE1",
                        "mid", "EGER",
                        "type_code", "mv",
                        "title", "后室 4K",
                        "url", url,
                        "provider", "QUARK"))));
        when(panSouClient.checkLinksByProvider(Map.of(url, "QUARK"))).thenReturn(Map.of(
                url, new LinkCheckResult(url, true, false, "invalid")));

        Map<String, Object> result = service.checkPublishedResourcesBySourceIds(
                List.of("SITE1", "MISSING"), true);

        assertEquals(1, result.get("checked"));
        assertEquals(List.of("MISSING"), result.get("notFound"));
        assertEquals("INVALID", ((List<Map<String, Object>>) result.get("items")).get(0).get("checkStatus"));
        ArgumentCaptor<Map<String, ?>> query = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient).get(eq("/my-resources"), query.capture());
        assertEquals("SITE1,MISSING", query.getValue().get("sourceIds"));
    }

    @Test
    void syncMyPublishedResourcesSkipsExistingSourceAndUrl() {
        ResourceLink existing = new ResourceLink();
        existing.setId(77L);
        existing.setMovieId("EGER");
        when(gyingSourceClient.get("/my-resources?limit=20")).thenReturn(Map.of("items", List.of(
                Map.of("source_id", "OWN-1", "type_code", "mv", "mid", "EGER",
                        "title", "已有资源", "url", "https://pan.quark.cn/s/existing", "provider", "QUARK"))));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(existing);

        Map<String, Object> result = service.syncMyPublishedResources(20);

        assertEquals(1, result.get("checked"));
        assertEquals(0, result.get("imported"));
        assertEquals(1, result.get("skipped"));
        assertEquals("SKIPPED", ((List<Map<String, Object>>) result.get("items")).get(0).get("status"));
        verify(gyingSourceClient, never()).post(eq("/ingest"), any());
        verify(resourceLinkService, never()).save(any());
    }

    @Test
    void syncMyPublishedResourcesImportsNewOwnedLinkOnce() {
        MovieMetadata movie = movie("OWNMOVIE", "我的已发布影片", "mv", "UNKNOWN");
        String url = "https://pan.quark.cn/s/owned-new";
        when(gyingSourceClient.get("/my-resources?limit=20")).thenReturn(Map.of("items", List.of(
                Map.of("source_id", "OWN-2", "type_code", "mv", "mid", "OWNMOVIE",
                        "title", "我的已发布影片 4K", "url", url, "provider", "QUARK"))));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(null);
        when(gyingSourceClient.get("/movie/mv/OWNMOVIE")).thenReturn(Map.of(
                "title", movie.getTitleCn(), "year", 2026, "resources", List.of(), "ownResources", List.of()));
        when(movieService.getById(movie.getId())).thenReturn(movie);

        Map<String, Object> result = service.syncMyPublishedResources(20);

        assertEquals(1, result.get("imported"));
        assertEquals(0, result.get("skipped"));
        ArgumentCaptor<ResourceLink> resource = ArgumentCaptor.forClass(ResourceLink.class);
        verify(resourceLinkService).save(resource.capture());
        assertEquals("GYING_PUBLISHED", resource.getValue().getSource());
        assertEquals("OWN-2", resource.getValue().getSourceRef());
        assertEquals(url, resource.getValue().getUrl());
    }

    @Test
    void ensureMovieResourcesDeduplicatesSelectedRecentCandidates() {
        MovieMetadata movie = movie("EGER", "后室", "mv", "TRAILER");
        when(gyingSourceClient.get("/movie/mv/EGER")).thenReturn(Map.of(
                "title", "后室",
                "resources", List.of(),
                "ownResources", List.of()));
        when(gyingSourceClient.post(eq("/ingest"), any())).thenReturn(Map.of("movieId", "EGER"));
        when(movieService.getById("EGER")).thenReturn(movie);

        Map<String, Object> result = service.ensureMovieResources(List.of(
                Map.of("typeCode", "mv", "mid", "EGER"),
                Map.of("typeCode", "mv", "mid", "EGER")));

        assertEquals(1, result.get("checked"));
        assertEquals(0, result.get("succeeded"));
        assertEquals(1, result.get("partial"));
        assertTrue(((List<?>) result.get("items")).size() == 1);
        verify(gyingSourceClient).get("/movie/mv/EGER");
    }

    @Test
    void ensureRemainingSeasonsNeverTransfersFromPansouWhenGyingUnavailable() {
        MovieMetadata movie = movie("tmdb_tv_900", "示例剧 第二季", "tv", "TRAILER");
        movie.setSeason(2); movie.setSeriesName("示例剧");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(gyingSourceClient.get(anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GYING unavailable"));
        Map<String, Object> result = service.ensureRemainingSeasons(movie.getId(), 2);
        assertEquals("METADATA_AND_EXISTING_COLLECTION", result.get("mode"));
        assertEquals(0, result.get("completed")); assertEquals(0, result.get("bound"));
        verify(transferRunnerService, never()).submitOne(any());
        verify(xunleiTransferRunnerService, never()).submitOne(any());
        verify(publishService, never()).publishDiscovery(any());
        verify(gyingSourceClient, never()).post(anyString(), any());
    }

    @Test
    void ensureRemainingSeasonsReportsSkipWhenPansouFindsNothing() {
        MovieMetadata movie = movie("tmdb_tv_901", "示例剧 第三季", "tv", "TRAILER");
        movie.setSeason(3);
        movie.setSeriesName("示例剧");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceClient.get(anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GYING unavailable"));

        Map<String, Object> result = service.ensureRemainingSeasons(movie.getId(), 2);

        assertEquals("SKIPPED", result.get("status"));
        assertEquals(Boolean.TRUE, result.get("gyingUnavailable"));
        assertEquals(0, result.get("completed"));
        assertTrue(String.valueOf(result.get("reason")).contains("GYING"));
        verify(transferRunnerService, never()).submitOne(any());
    }

    @Test
    void repairMoviePosterSearchPrefersExactSequelOverSeriesTitle() throws Exception {
        MovieMetadata movie = movie("local_mv_avengers2", "复仇者联盟2：奥创纪元", "mv", "AVAILABLE");
        movie.setSeriesName("复仇者联盟");
        movie.setSeason(2);
        movie.setYear(2015);
        when(movieService.getById(movie.getId())).thenReturn(movie);

        TmdbListItem series = new TmdbListItem();
        series.setTmdbId(24428L);
        series.setMediaType("movie");
        series.setTitle("复仇者联盟");
        series.setOriginalTitle("The Avengers");
        series.setReleaseDate("2012-04-25");

        TmdbListItem sequel = new TmdbListItem();
        sequel.setTmdbId(99861L);
        sequel.setMediaType("movie");
        sequel.setTitle("复仇者联盟2：奥创纪元");
        sequel.setOriginalTitle("Avengers: Age of Ultron");
        sequel.setReleaseDate("2015-04-22");

        when(tmdbClient.searchMulti("复仇者联盟2：奥创纪元", 5)).thenReturn(List.of(series, sequel));
        when(tmdbClient.fetchDetails("movie", 99861L))
                .thenReturn(new ObjectMapper().readTree("{\"id\":99861,\"poster_path\":\"/avengers2.jpg\"}"));
        when(posterStorageService.storeTmdbPoster("movie", 99861L, "/avengers2.jpg"))
                .thenReturn("tmdb/movie/99861/poster.jpg");

        Map<String, Object> result = service.repairMoviePoster(movie.getId());

        assertEquals("UPDATED", result.get("status"));
        assertEquals(99861L, result.get("tmdbId"));
        assertEquals(99861L, movie.getTmdbId());
        assertEquals("movie", movie.getTmdbType());
        assertEquals("tmdb/movie/99861/poster.jpg", movie.getPosterUrl());
        verify(posterStorageService, never()).storeTmdbPoster(eq("movie"), eq(24428L), any());
    }
    @Test
    void repairMoviePosterFallsBackToTmdbSearch() throws Exception {
        MovieMetadata movie = movie("local_mv_777", "钢铁侠2", "mv", "AVAILABLE");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        TmdbListItem item = new TmdbListItem();
        item.setTmdbId(10138L);
        item.setMediaType("movie");
        item.setTitle("钢铁侠2");
        item.setOriginalTitle("Iron Man 2");
        when(tmdbClient.searchMulti("钢铁侠2", 5)).thenReturn(List.of(item));
        when(tmdbClient.fetchDetails("movie", 10138L))
                .thenReturn(new ObjectMapper().readTree("{\"id\":10138,\"poster_path\":\"/iron2.jpg\"}"));
        when(posterStorageService.storeTmdbPoster("movie", 10138L, "/iron2.jpg"))
                .thenReturn("tmdb/movie/10138/poster.jpg");

        Map<String, Object> result = service.repairMoviePoster(movie.getId());

        assertEquals("UPDATED", result.get("status"));
        assertEquals("TMDB_SEARCH", result.get("source"));
        assertEquals("tmdb/movie/10138/poster.jpg", movie.getPosterUrl());
        verify(movieService).updateById(movie);
        verify(gyingSourceClient).get(eq("/search"), anyMap());
    }

    @Test
    void repairMoviePosterSkipsWhenGyingUnavailableWithoutOtherPoster() {
        MovieMetadata movie = movie("local_mv_778", "冷门影片", "mv", "AVAILABLE");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(gyingSourceClient.get(anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GYING unavailable"));

        Map<String, Object> result = service.repairMoviePoster(movie.getId());

        assertEquals("SKIPPED", result.get("status"));
        assertTrue(String.valueOf(result.get("reason")).contains("保留原图"));
        assertTrue(String.valueOf(result.get("reason")).contains("GYING"));
        verify(movieService, never()).updateById(any());
    }

    @Test
    void gyingPosterHasPriorityForTmdbOriginWithoutReplacingIdentity() {
        MovieMetadata movie = movie("tmdb_tv_103516_s2", "星际迷航：奇异新世界 第2季", "tv", "AVAILABLE");
        movie.setTmdbId(103516L); movie.setTmdbType("tv"); movie.setSeason(2);
        MovieSourceIdentity gying = new MovieSourceIdentity(); gying.setMovieId(movie.getId());
        gying.setSource("GYING"); gying.setSourceType("tv"); gying.setExternalId("DDBy");
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("TMDB") ? null : gying;
        });
        when(gyingSourceClient.post(eq("/poster"), any())).thenReturn(Map.of("status", "UPDATED", "posterUrl", "tv/DDBy/384.avif"));
        assertEquals("tv/DDBy/384.avif", service.repairMoviePoster(movie.getId()).get("posterUrl"));
        assertEquals(103516L, movie.getTmdbId());
        verifyNoInteractions(tmdbClient, posterStorageService);
    }

    @Test
    void tmdbFallbackUsesSeasonSpecificArtworkAndNeverSeriesPoster() throws Exception {
        MovieMetadata movie = movie("tmdb_tv_103516_s3", "星际迷航：奇异新世界 第3季", "tv", "AVAILABLE");
        movie.setTmdbId(103516L); movie.setTmdbType("tv"); movie.setSeason(3);
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(gyingSourceClient.get(anyString(), anyMap())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        when(tmdbClient.fetchSeasonDetails(103516L, 3)).thenReturn(new ObjectMapper().readTree("{\"season_number\":3,\"poster_path\":\"/season3.jpg\"}"));
        when(posterStorageService.storeTmdbSeasonPoster(103516L, 3, "/season3.jpg")).thenReturn("tmdb/tv/103516/season-3/poster.jpg");
        assertEquals("UPDATED", service.repairMoviePoster(movie.getId()).get("status"));
        assertEquals("tmdb/tv/103516/season-3/poster.jpg", movie.getPosterUrl());
        verify(posterStorageService, never()).storeTmdbPoster(any(), any(), any());
    }

    @Test
    void selectedPosterBatchCannotBecomeUnboundedRefresh() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.repairMissingPosters(20, List.of(), true));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.repairMissingPosters(20, null, true));
        service.repairMissingPosters(20, List.of("selected"), false);
        ArgumentCaptor<Wrapper<MovieMetadata>> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(movieService).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("id IN"));
        assertTrue(query.getValue().getSqlSegment().contains("poster_url"));
        assertTrue(query.getValue().getSqlSegment().contains("LIMIT 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void weeklyQuarkCandidateRequiresDurableOneShotPolicy(boolean persisted) {
        MovieMetadata movie = movie("ONE", "周榜电影", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/movie/mv/ONE")).thenReturn(Map.of("title", "周榜电影", "ownResources", List.of(),
                "resources", List.of(Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/fixture", "source_id", "SRC1", "title", "周榜电影"))));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        var discovery = new ResourceDiscoveryResult(); discovery.setId(8L); discovery.setMovieId(movie.getId());
        when(discoveryService.getOne(any(Wrapper.class), eq(false))).thenReturn(discovery);
        var transfer = new QuarkTransferTask(); transfer.setId(9L); transfer.setDiscoveryResultId(8L); transfer.setStatus("PENDING");
        when(transferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(transfer);
        when(transferTaskService.updateById(transfer)).thenReturn(persisted);
        var failed = new QuarkTransferRunResult(); failed.setFailed(1); failed.getErrors().add("fixture stopped before cloud writes");
        when(transferRunnerService.submitOne(9L)).thenReturn(failed);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> service.ensureWeeklyMovieResource("mv", "ONE"));
        assertTrue(transfer.getRequestPayload().contains("GYING_WEEKLY_ONE_SHOT"));
        if (persisted) verify(transferRunnerService).submitOne(9L);
        else verify(transferRunnerService, never()).submitOne(any());
    }

    private MovieMetadata movie(String id, String title, String category, String resourceStatus) {
        MovieMetadata movie = new MovieMetadata();
        movie.setId(id);
        movie.setTitleCn(title);
        movie.setCategory(category);
        movie.setResourceStatus(resourceStatus);
        movie.setRegions(List.of("美国"));
        movie.setStatus("ACTIVE");
        return movie;
    }
    @Test
    void caseInsensitivePrimaryIdHitNeverReusesAnotherMovie() {
        MovieMetadata batman = movie("dwXo", "蝙蝠侠", "mv", "AVAILABLE"); batman.setYear(1989);
        MovieMetadata casablanca = movie("tmdb_movie_289", "卡萨布兰卡", "mv", "AVAILABLE"); casablanca.setYear(1943);
        casablanca.setActors(List.of("亨弗莱·鲍嘉"));
        when(gyingSourceClient.get("/movie/mv/dWXo")).thenReturn(Map.of("mid", "dWXo", "title", "卡萨布兰卡",
                "year", 1942, "actors", List.of("亨弗莱·鲍嘉")));
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=cscore&page=5&limit=20"))
                .thenReturn(Map.of("items", List.of(Map.of("typeCode", "mv", "mid", "dWXo", "title", "卡萨布兰卡", "year", 1942))));
        when(movieService.getById("dWXo")).thenReturn(batman); // production CI primary key comparison
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(casablanca));
        when(gyingSourceClient.get("/resources/mv/dWXo")).thenReturn(Map.of("resources", List.of()));
        var result = service.syncCatalogMetadata("CSCORE_MOVIE", 5, 20);
        assertEquals(1, result.get("linked")); assertEquals(0, result.get("failed"));
        assertEquals(List.of("tmdb_movie_289"), result.get("movieIds"));
        ArgumentCaptor<MovieSourceIdentity> identity = ArgumentCaptor.forClass(MovieSourceIdentity.class);
        verify(sourceIdentityService).save(identity.capture());
        assertEquals("dWXo", identity.getValue().getExternalId());
        assertEquals("tmdb_movie_289", identity.getValue().getMovieId());
        ArgumentCaptor<Wrapper<MovieSourceIdentity>> queries = ArgumentCaptor.forClass(Wrapper.class);
        verify(sourceIdentityService, org.mockito.Mockito.atLeast(2)).getOne(queries.capture(), eq(false));
        assertTrue(queries.getAllValues().stream().anyMatch(q -> q.getSqlSegment().contains("BINARY external_id")));
        verify(gyingSourceClient, never()).post(anyString(), anyMap());
    }

    @Test
    void impossibleLegacySeasonIsRepairedOnlyAfterStrictPrimaryTitleAndYearMatch() {
        MovieMetadata movie = movie("jP3n", "大明王朝1566", "tv", "AVAILABLE");
        movie.setYear(2007); movie.setSeason(1566);
        when(gyingSourceClient.get("/catalog?typeCode=tv&sort=cscore&page=2&limit=20"))
                .thenReturn(Map.of("items", List.of(Map.of("typeCode", "tv", "mid", "jP3n", "title", "大明王朝1566", "year", 2007, "season", 1))));
        when(movieService.getById("jP3n")).thenReturn(movie);
        when(movieService.updateById(any(MovieMetadata.class))).thenReturn(true);
        when(gyingSourceClient.get("/resources/tv/jP3n")).thenReturn(Map.of("resources", List.of()));
        var result = service.syncCatalogMetadata("CSCORE_TV", 2, 20);
        assertEquals(1, result.get("linked")); assertEquals(0, result.get("failed"));
        ArgumentCaptor<MovieMetadata> patch = ArgumentCaptor.forClass(MovieMetadata.class);
        verify(movieService).updateById(patch.capture());
        assertEquals("jP3n", patch.getValue().getId()); assertEquals(1, patch.getValue().getSeason());
        org.junit.jupiter.api.Assertions.assertNull(patch.getValue().getTitleCn());
    }

    @Test
    void realSeasonMismatchIsRetainedAsAnIsolatedReviewItemNotOverwritten() {
        MovieMetadata movie = movie("SERIES1", "同一剧", "tv", "AVAILABLE"); movie.setYear(2020); movie.setSeason(3);
        when(gyingSourceClient.get("/catalog?typeCode=tv&sort=cscore&page=1&limit=20"))
                .thenReturn(Map.of("items", List.of(Map.of("typeCode", "tv", "mid", "SERIES1", "title", "同一剧", "year", 2020, "season", 2))));
        when(movieService.getById("SERIES1")).thenReturn(movie);
        var result = service.syncCatalogMetadata("CSCORE_TV", 1, 20);
        assertEquals(1, result.get("failed"));
        assertTrue(result.get("failedItems").toString().contains("mid=SERIES1"));
        assertTrue(result.get("failedItems").toString().contains("stage=METADATA"));
        verify(movieService, never()).updateById(any(MovieMetadata.class));
        verify(sourceIdentityService, never()).save(any(MovieSourceIdentity.class));
    }

    @Test
    void failedIdentityPersistenceCannotMasqueradeAsSuccessfulMetadataSync() {
        MovieMetadata movie = movie("CASE1", "测试电影", "mv", "AVAILABLE"); movie.setYear(2020);
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=cscore&page=1&limit=20"))
                .thenReturn(Map.of("items", List.of(Map.of("typeCode", "mv", "mid", "CASE1", "title", "测试电影", "year", 2020))));
        when(movieService.getById("CASE1")).thenReturn(movie);
        when(sourceIdentityService.save(any(MovieSourceIdentity.class))).thenReturn(false);
        var result = service.syncCatalogMetadata("CSCORE_MOVIE", 1, 20);
        assertEquals(1, result.get("failed")); assertEquals(0, result.get("linked"));
        verify(gyingSourceClient, never()).get("/resources/mv/CASE1");
    }
    @Test
    void nearYearSameTitleWithoutIndependentEvidenceRequiresReviewRatherThanDuplicateIngest() {
        MovieMetadata movie = movie("canonical", "同名电影", "mv", "AVAILABLE"); movie.setYear(1943);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        when(gyingSourceClient.get("/catalog?typeCode=mv&sort=cscore&page=1&limit=20"))
                .thenReturn(Map.of("items", List.of(Map.of("typeCode", "mv", "mid", "SOURCE1", "title", "同名电影", "year", 1942))));
        when(gyingSourceClient.get("/movie/mv/SOURCE1")).thenReturn(Map.of("mid", "SOURCE1", "title", "同名电影", "year", 1942));
        var result = service.syncCatalogMetadata("CSCORE_MOVIE", 1, 20);
        assertEquals(1, result.get("failed"));
        verify(gyingSourceClient, never()).post(eq("/ingest"), anyMap());
        verify(sourceIdentityService, never()).save(any(MovieSourceIdentity.class));
    }

    @Test
    void isolatedRetryRefreshesStaleCandidateFromTheExactSource() {
        MovieMetadata movie = movie("jP3n", "大明王朝1566", "tv", "AVAILABLE"); movie.setYear(2007); movie.setSeason(1);
        when(movieService.getById("jP3n")).thenReturn(movie);
        when(gyingSourceClient.get("/movie/tv/jP3n")).thenReturn(Map.of("mid", "jP3n", "title", "大明王朝1566", "year", 2007, "season", 1));
        when(gyingSourceClient.get("/resources/tv/jP3n")).thenReturn(Map.of("resources", List.of()));
        service.retryCatalogItem(Map.of("typeCode", "tv", "mid", "jP3n", "title", "old title", "year", 1900, "season", 99));
        verify(gyingSourceClient).get("/resources/tv/jP3n");
        verify(gyingSourceClient, never()).post(eq("/ingest"), anyMap());
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothManualActionsSkipConfirmedVideoSharesAndIdempotentlyCollectP2p(boolean repair) {
        MovieMetadata movie = stubManualMovie("COMPLETE", ownedVideo("QUARK", "OWN-Q", "q"),
                ownedVideo("XUNLEI", "OWN-X", "x"));
        String magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
        ResourceLink p2p = new ResourceLink(); p2p.setId(90L); p2p.setMovieId(movie.getId());
        when(gyingSourceClient.get("/resources/mv/COMPLETE")).thenReturn(Map.of("resources", List.of(
                Map.of("type", "MAGNET", "provider", "P2P", "url", magnet, "source_ref", "BT1", "quality", "1080P"))));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue(magnet) ? p2p : null;
        });
        when(resourceLinkService.updateById(p2p)).thenReturn(true);
        confirmShares();
        for (int i = 0; i < 2; i++) {
            Map<String, Object> result = manualAction("COMPLETE", repair);
            assertEquals("ALREADY_PUBLISHED", result.get("status"));
            assertEquals(2, result.get("skipped"));
            assertEquals(1, result.get("directResourceLinks"));
            assertEquals("SYNCED", result.get("p2pStatus"));
            assertEquals(0, result.get("failed"));
        }
        assertEquals(movie.getId(), p2p.getMovieId());
        assertEquals("P2P", p2p.getProvider()); assertEquals("NORMAL", p2p.getLinkStatus());
        verify(resourceLinkService, times(2)).updateById(p2p);
        verify(resourceLinkService, never()).save(any());
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, publishService, shareService);
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
        verify(gyingSourceClient, never()).post(eq("/update"), any());
        ArgumentCaptor<Map<String, Object>> ingests = ArgumentCaptor.forClass(Map.class);
        verify(gyingSourceClient, times(2)).post(eq("/ingest"), ingests.capture());
        assertTrue(ingests.getAllValues().stream().allMatch(value -> Boolean.FALSE.equals(value.get("includeResources"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownShareIsReportedWithoutRepublishingOrDuplicatingVideo(boolean repair) {
        Map<String, Object> quark = ownedVideo("QUARK", "OWN-Q", "unknown");
        Map<String, Object> xunlei = ownedVideo("XUNLEI", "OWN-X", "valid");
        MovieMetadata movie = stubManualMovie("UNKNOWN", quark, xunlei);
        ResourceLink local = new ResourceLink(); local.setId(20L); local.setMovieId(movie.getId());
        local.setLinkStatus("INVALID"); local.setUrl(String.valueOf(quark.get("url")));
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("OWN-Q") ? local : null;
        });
        when(panSouClient.checkLinksByProvider(any())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            String url = links.keySet().iterator().next();
            return Map.of(url, new LinkCheckResult(url, !url.contains("unknown"), !url.contains("unknown"), "fixture"));
        });
        Map<String, Object> result = manualAction("UNKNOWN", repair);
        assertEquals("CHECK_REQUIRED", result.get("status")); assertEquals(1, result.get("unclear"));
        assertEquals(1, result.get("skipped")); assertEquals(0, result.get("failed"));
        assertEquals("INVALID", local.getLinkStatus());
        verify(resourceLinkService, never()).updateById(local);
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, publishService, shareService);
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
        verify(gyingSourceClient, never()).post(eq("/update"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUARK", "XUNLEI"})
    void invalidVideoShareIsResharedInPlaceAndTheOtherProviderIsSkipped(String provider) {
        String other = "QUARK".equals(provider) ? "XUNLEI" : "QUARK";
        Map<String, Object> dead = ownedVideo(provider, "DEAD", "dead");
        Map<String, Object> good = ownedVideo(other, "GOOD", "good");
        MovieMetadata movie = stubManualMovie("REPAIR", dead, good);
        String oldUrl = String.valueOf(dead.get("url"));
        String newUrl = String.valueOf(ownedVideo(provider, "DEAD", "new").get("url"));
        ResourceLink local = new ResourceLink(); local.setId(21L); local.setMovieId(movie.getId());
        local.setProvider(provider); local.setUrl(oldUrl); local.setLinkStatus("NORMAL");
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("DEAD") || query.getParamNameValuePairs().containsValue(oldUrl) ? local : null;
        });
        when(resourceLinkService.updateById(local)).thenReturn(true);
        when(panSouClient.checkLinksByProvider(any())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            String url = links.keySet().iterator().next();
            return Map.of(url, new LinkCheckResult(url, true, !oldUrl.equals(url), "fixture"));
        });
        if ("QUARK".equals(provider)) {
            QuarkTransferTask task = new QuarkTransferTask(); task.setId(22L); task.setMovieId(movie.getId());
            task.setSavedPath("/fixture/movie"); task.setShareUrl(oldUrl);
            when(transferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(task);
            when(transferTaskService.updateById(task)).thenReturn(true);
            when(shareService.ensureShareUrl(task)).thenReturn(newUrl);
        } else {
            XunleiTransferTask task = new XunleiTransferTask(); task.setId(23L); task.setMovieId(movie.getId());
            task.setSavedPath("fixture-folder"); task.setShareUrl(oldUrl);
            when(xunleiTransferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(task);
            when(xunleiTransferTaskService.updateById(task)).thenReturn(true);
            when(xunleiTransferTaskService.getById(task.getId())).thenReturn(task);
            when(xunleiTransferRunnerService.submitOne(task.getId())).thenAnswer(call -> {
                assertNull(task.getShareUrl()); assertNull(task.getShareUrlHash());
                task.setShareUrl(newUrl); return new QuarkTransferRunResult();
            });
        }
        when(gyingSourceClient.get("/movie/mv/REPAIR")).thenReturn(
                Map.of("title", movie.getTitleCn(), "ownResources", List.of(dead, good)),
                Map.of("ownResources", List.of(ownedVideo(provider, "DEAD", "new"), good)));
        when(gyingSourceClient.getOwnedResource("DEAD")).thenReturn(Map.of("items", List.of(Map.of(
                "source_id", "DEAD", "provider", provider, "url", oldUrl, "title", "Original label",
                "bind_count", 1, "account_page", 3, "type_code", "mv", "mid", "REPAIR", "login_visible", 1))));
        Map<String, Object> result = service.ensureMovieResource("mv", "REPAIR");
        assertEquals("PUBLISHED", result.get("status"), result.toString()); assertEquals(1, result.get("repaired"));
        assertEquals(1, result.get("reshared")); assertEquals(1, result.get("skipped"));
        assertEquals(0, result.get("failed")); assertEquals("NORMAL", local.getLinkStatus());
        assertEquals(newUrl, local.getUrl()); assertEquals("DEAD", local.getSourceRef());
        verify(resourceLinkService, never()).save(any());
        verify(transferRunnerService, never()).submitOne(any());
        verifyNoInteractions(publishService);
        verify(gyingSourceClient).post(eq("/update"), org.mockito.ArgumentMatchers.argThat(data ->
                "Original label".equals(data.get("title")) && oldUrl.equals(data.get("expectedUrl"))
                && newUrl.equals(data.get("panurl")) && Integer.valueOf(1).equals(data.get("is"))));
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @Test
    void repairKeysResolveResourceIdsAndDeduplicateTheOwningMovie() {
        stubManualMovie("KEYS", ownedVideo("QUARK", "QID", "q"), ownedVideo("XUNLEI", "XID", "x"));
        confirmShares();
        when(gyingSourceClient.get(eq("/my-resources"), anyMap())).thenReturn(Map.of("items", List.of(
                Map.of("source_id", "QID", "type_code", "mv", "mid", "KEYS"),
                Map.of("source_id", "XID", "type_code", "mv", "mid", "KEYS"),
                Map.of("source_id", "UNREQUESTED", "type_code", "mv", "mid", "OTHER"))));
        Map<String, Object> result = service.repairPublishedResourcesByKeys(List.of("MV/KEYS", "QID", "XID", "MISSING", "QID"));
        assertEquals(1, result.get("checked")); assertEquals(4, result.get("requested"));
        assertEquals(List.of("MISSING"), result.get("notFound")); assertEquals(2, result.get("skipped"));
        verify(gyingSourceClient).get("/movie/mv/KEYS");
        verify(gyingSourceClient, never()).get("/movie/mv/OTHER");
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, publishService);
    }

    @Test
    void missingSourceIdsNeverTriggerUnboundedMovieCompletion() {
        when(gyingSourceClient.get(eq("/my-resources"), anyMap())).thenReturn(Map.of("items", List.of()));
        Map<String, Object> result = service.repairPublishedResourcesByKeys(List.of("MISSING"));
        assertEquals(0, result.get("checked")); assertEquals(List.of("MISSING"), result.get("notFound"));
        assertEquals(0, result.get("unclear")); verifyNoInteractions(movieService, transferRunnerService, xunleiTransferRunnerService);
        verify(gyingSourceClient, never()).post(anyString(), any());
    }

    @Test
    void failedP2pCollectionDoesNotPreventIndependentVideoHealthChecks() {
        stubManualMovie("P2PFAIL", ownedVideo("QUARK", "Q", "q"), ownedVideo("XUNLEI", "X", "x"));
        confirmShares();
        when(gyingSourceClient.get("/resources/mv/P2PFAIL")).thenThrow(new IllegalStateException("fixture unavailable"));
        Map<String, Object> result = service.ensureMovieResource("mv", "P2PFAIL");
        assertEquals("PARTIAL", result.get("status")); assertEquals("FAILED", result.get("p2pStatus"));
        assertEquals(1, result.get("failed")); assertEquals(0, result.get("providerFailures"));
        assertEquals(2, result.get("skipped"));
    }

    @Test
    void failedProviderIsCountedAsFailureInBatchCompletion() {
        stubManualMovie("FAIL", ownedVideo("QUARK", "DEAD", "dead"));
        when(panSouClient.checkLinksByProvider(any())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            String url = links.keySet().iterator().next();
            return Map.of(url, new LinkCheckResult(url, true, false, "invalid"));
        });
        Map<String, Object> result = service.ensureMovieResources(List.of(Map.of("typeCode", "mv", "mid", "FAIL")));
        assertEquals(0, result.get("succeeded")); assertEquals(1, result.get("failed"));
        assertEquals("FAILED", ((List<Map<String, Object>>) result.get("items")).get(0).get("status"));
    }

    @Test void weeklyTorrentOnlyDoesNotPublishAnExistingVideoShareOrMarkMovieAvailable() {
        MovieMetadata movie = stubManualMovie("SEEDS");
        properties.getQuark().setVideoEnabled(false); properties.getXunlei().setVideoEnabled(false);
        var video = new ResourceLink(); video.setId(42L); video.setMovieId(movie.getId());
        video.setType("DISK"); video.setProvider("QUARK"); video.setUrl("https://pan.quark.cn/s/video");
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(video);
        var result = service.ensureWeeklyMovieResource("mv", "SEEDS");
        assertEquals("DISABLED", result.get("status")); assertEquals("UNKNOWN", movie.getResourceStatus());
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, publishService, shareService);
    }

    @Test void weeklyTorrentOnlyDoesNotTreatAnExistingPublishedVideoAsAvailable() {
        MovieMetadata movie = stubManualMovie("PUBLISHED-SEEDS", ownedVideo("QUARK", "OLD", "old"));
        properties.getQuark().setVideoEnabled(false); properties.getXunlei().setVideoEnabled(false);
        var result = service.ensureWeeklyMovieResource("mv", "PUBLISHED-SEEDS");
        assertEquals("DISABLED", result.get("status")); assertEquals("UNKNOWN", movie.getResourceStatus());
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, publishService, shareService);
    }

    @Test void missingProviderOnlyInfersExactKnownHostsAndCannotFallThroughToQuark() {
        for (String url : List.of("https://pan.baidu.com.attacker.invalid/s/x", "https://example.invalid/?host=quark.cn")) {
            var candidate = Map.<String, Object>of("url", url, "title", "测试电影");
            assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    service, "transferCandidate", movie("movie", "测试电影", "mv", "TRAILER"), candidate));
        }
        assertEquals("BAIDU", org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "resourceProvider", Map.of("url", "https://pan.baidu.com/s/1fixture")));
        verifyNoInteractions(transferRunnerService, xunleiTransferRunnerService, transferTaskService, xunleiTransferTaskService, publishService);
    }

    private MovieMetadata stubManualMovie(String id, Map<String, Object>... own) {
        MovieMetadata movie = movie(id, "测试电影", "mv", "UNKNOWN");
        when(movieService.getById(id)).thenReturn(movie);
        when(gyingSourceClient.get("/movie/mv/" + id)).thenReturn(Map.of(
                "title", movie.getTitleCn(), "resources", List.of(), "ownResources", List.of(own)));
        when(gyingSourceClient.get("/resources/mv/" + id)).thenReturn(Map.of("resources", List.of()));
        return movie;
    }

    private Map<String, Object> ownedVideo(String provider, String id, String suffix) {
        return Map.of("source_id", id, "provider", provider, "type", "DISK", "url",
                "QUARK".equals(provider) ? "https://pan.quark.cn/s/" + suffix : "https://pan.xunlei.com/s/" + suffix);
    }

    private Map<String, Object> manualAction(String id, boolean repair) {
        if (!repair) return service.ensureMovieResource("mv", id);
        return ((List<Map<String, Object>>) service.repairPublishedResourcesByKeys(List.of("mv/" + id)).get("movieResults")).get(0);
    }

    @ParameterizedTest @ValueSource(strings = {"QUARK", "XUNLEI"})
    void disabledGyingPublishingNeverReadsOrWritesExternalSite(String provider) {
        if ("QUARK".equals(provider)) properties.getQuark().setGyingPublishEnabled(false);
        else properties.getXunlei().setGyingPublishEnabled(false);
        var resource = new ResourceLink(); resource.setId(42L); resource.setMovieId("movie");
        resource.setType("DISK"); resource.setProvider(provider); resource.setUrl("https://example.invalid/own");
        org.junit.jupiter.api.Assertions.assertFalse(service.publishResourceToGying(resource));
        verifyNoInteractions(gyingSourceClient, sourceIdentityService, transferRunnerService, xunleiTransferRunnerService);
    }

    @ParameterizedTest @ValueSource(strings = {"BAIDU", "UNKNOWN"})
    void unsupportedTransferCandidateCannotFallThroughToQuarkAdapter(String provider) {
        var candidate = Map.<String, Object>of("provider", provider, "url", "https://pan.baidu.com/s/source", "title", "测试电影");
        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "transferCandidate", movie("movie", "测试电影", "mv", "TRAILER"), candidate));
        verifyNoInteractions(transferTaskService, xunleiTransferTaskService, transferRunnerService, xunleiTransferRunnerService,
                discoveryService, resourceLinkService, gyingSourceClient);
    }

    @ParameterizedTest @ValueSource(strings = {"QUARK", "XUNLEI"})
    void disabledTransferCandidateNeverCreatesOrExecutesCloudTask(String provider) {
        if ("QUARK".equals(provider)) properties.getQuark().setTransferEnabled(false);
        else properties.getXunlei().setEnabled(false);
        var candidate = Map.<String, Object>of("provider", provider, "url", "https://example.invalid/source", "title", "测试电影");
        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "transferCandidate", movie("movie", "测试电影", "mv", "TRAILER"), candidate));
        verifyNoInteractions(transferTaskService, xunleiTransferTaskService, transferRunnerService, xunleiTransferRunnerService,
                discoveryService, resourceLinkService, gyingSourceClient);
    }

    @ParameterizedTest @ValueSource(strings = {"DISCOVERY", "TRANSFER", "SHARE", "GYING"})
    void weeklyCandidateDisabledByAnyStageIsNotTransferredOrMarkedMissing(String disabledStage) {
        var movie = movie("WEEK-OFF", "周榜电影", "mv", "UNKNOWN");
        if ("DISCOVERY".equals(disabledStage)) properties.getQuark().setDiscoveryEnabled(false);
        if ("TRANSFER".equals(disabledStage)) properties.getQuark().setTransferEnabled(false);
        if ("SHARE".equals(disabledStage)) properties.getQuark().setShareEnabled(false);
        if ("GYING".equals(disabledStage)) properties.getQuark().setGyingPublishEnabled(false);
        when(gyingSourceClient.get("/movie/mv/WEEK-OFF")).thenReturn(Map.of("title", movie.getTitleCn(), "ownResources", List.of(),
                "resources", List.of(Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/source", "source_id", "Q1", "title", movie.getTitleCn()))));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        var result = service.ensureWeeklyMovieResource("mv", "WEEK-OFF");
        assertEquals("DISABLED", result.get("status")); assertEquals("UNKNOWN", movie.getResourceStatus());
        verifyNoInteractions(transferTaskService, xunleiTransferTaskService, transferRunnerService, xunleiTransferRunnerService, discoveryService);
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @Test void weeklySelectionCanUseXunleiWhenHigherQualityQuarkCandidateIsDisabled() {
        properties.getQuark().setTransferEnabled(false);
        var movie = movie("WEEK-XL", "周榜电影", "mv", "UNKNOWN");
        when(gyingSourceClient.get("/movie/mv/WEEK-XL")).thenReturn(Map.of("title", movie.getTitleCn(), "ownResources", List.of(),
                "resources", List.of(
                    Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/quark", "source_id", "Q1", "title", "周榜电影 4K"),
                    Map.of("provider", "XUNLEI", "url", "https://pan.xunlei.com/s/xunlei", "source_id", "X1", "title", "周榜电影 720P"))));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        var discovery = new ResourceDiscoveryResult(); discovery.setId(8L); discovery.setMovieId(movie.getId());
        when(discoveryService.getOne(any(Wrapper.class), eq(false))).thenReturn(discovery);
        var transfer = new XunleiTransferTask(); transfer.setId(9L); transfer.setDiscoveryResultId(8L); transfer.setStatus("PENDING");
        when(xunleiTransferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(transfer);
        when(xunleiTransferTaskService.getById(9L)).thenReturn(transfer);
        when(xunleiTransferRunnerService.submitOne(9L)).thenReturn(new QuarkTransferRunResult());
        assertThrows(IllegalStateException.class, () -> service.ensureWeeklyMovieResource("mv", "WEEK-XL"));
        assertEquals("XUNLEI", discovery.getProvider());
        verify(xunleiTransferRunnerService).submitOne(9L);
        verifyNoInteractions(transferTaskService, transferRunnerService);
    }

    @ParameterizedTest @ValueSource(strings = {"QUARK", "XUNLEI"})
    void disabledSharingRepairNeverClearsExistingShareOrTouchesTransferTask(String provider) {
        if ("QUARK".equals(provider)) properties.getQuark().setShareEnabled(false);
        else properties.getXunlei().setShareEnabled(false);
        var local = new ResourceLink(); local.setId(42L); local.setMovieId("movie"); local.setProvider(provider); local.setUrl("https://example.invalid/old-share");
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(local);
        var item = new java.util.LinkedHashMap<String, Object>(Map.of("provider", provider, "url", local.getUrl(), "source_id", "OWN1", "checkStatus", "INVALID"));
        Map<String, Object> result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "repairCheckedPublishedResources", Map.of("items", List.of(item)));
        assertEquals(1, result.get("skipped")); assertEquals("https://example.invalid/old-share", local.getUrl());
        verifyNoInteractions(transferTaskService, xunleiTransferTaskService, transferRunnerService, xunleiTransferRunnerService, shareService);
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        verifyNoInteractions(gyingSourceClient);
    }

    private void confirmShares() {
        when(panSouClient.checkLinksByProvider(any())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            Map<String, LinkCheckResult> checks = new java.util.LinkedHashMap<>();
            links.forEach((url, provider) -> checks.put(url, new LinkCheckResult(url, true, true, "valid")));
            return checks;
        });
    }

    private MovieSourceIdentity linkedSeedIdentity() {
        MovieSourceIdentity identity = new MovieSourceIdentity(); identity.setId(100L); identity.setMovieId("movie1");
        identity.setSource("GYING"); identity.setSourceType("mv"); identity.setExternalId("CaSe1"); identity.setMatchStatus("CONFIRMED");
        when(movieService.getById("movie1")).thenReturn(movie("movie1", "Known movie", "mv", "AVAILABLE"));
        when(sourceIdentityService.getById(100L)).thenReturn(identity);
        return identity;
    }
    private Map<String, Object> knownSeed() {
        return Map.of("type", "MAGNET", "provider", "P2P", "url", "magnet:?xt=urn:btih:" + "a".repeat(40),
                "source_ref", "BT1", "quality", "1080P", "subtitle", "中文字幕（来源标注）", "archive_torrent", true, "title", "Known seed");
    }
    @Test void exactLinkedIdentityCollectionDoesNotSearchIngestPublishOrEnqueueOtherProviders() {
        linkedSeedIdentity(); when(gyingSourceClient.get("/resources/mv/CaSe1")).thenReturn(Map.of("resources", List.of(knownSeed())));
        when(resourceLinkService.save(any(ResourceLink.class))).thenAnswer(call -> { ((ResourceLink)call.getArgument(0)).setId(31L); return true; });
        var archives = mock(P2pArchiveTaskService.class); org.springframework.test.util.ReflectionTestUtils.setField(service, "p2pArchiveTaskService", archives);
        var result = service.collectMovieP2pResources("movie1", 100L); assertEquals("CaSe1", result.mid()); assertEquals(100L, result.identityId());
        assertEquals(List.of("MAGNET", "TORRENT"), result.selected().stream().map(ResourceLink::getType).toList()); assertNull(result.selected().get(1).getUrl());
        verify(gyingSourceClient).get("/resources/mv/CaSe1"); verify(gyingSourceClient, never()).post(anyString(), any());
        verify(sourceIdentityService, never()).getOne(any(Wrapper.class), anyBoolean());
        verifyNoInteractions(archives, discoveryService, transferTaskService, transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
    }
    @Test void exactSeedCollectionPreservesManualResourceEvenIfItHasTheSameUrl() {
        linkedSeedIdentity(); var seed = knownSeed(); when(gyingSourceClient.get("/resources/mv/CaSe1")).thenReturn(Map.of("resources", List.of(seed)));
        ResourceLink manual = new ResourceLink(); manual.setId(77L); manual.setMovieId("movie1"); manual.setName("User supplied release"); manual.setUrl((String)seed.get("url"));
        manual.setSource("MANUAL"); manual.setProvider("P2P"); manual.setAutoCollected(false);
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(manual);
        when(resourceLinkService.save(any(ResourceLink.class))).thenAnswer(call -> { ((ResourceLink)call.getArgument(0)).setId(78L); return true; });
        var result = service.collectMovieP2pResources("movie1", 100L); assertEquals(78L, result.selected().get(0).getId());
        assertEquals("User supplied release", manual.getName()); assertEquals("MANUAL", manual.getSource()); assertFalse(manual.getAutoCollected());
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        var scope = ArgumentCaptor.forClass(Wrapper.class); verify(resourceLinkService).getOne(scope.capture(), eq(false));
        assertTrue(scope.getValue().getSqlSegment().contains("auto_collected")); assertTrue(scope.getValue().getSqlSegment().contains("source"));
    }
    @Test void mappingChangedDuringGyingReadRejectsLocalWrites() {
        MovieSourceIdentity before = linkedSeedIdentity(); MovieSourceIdentity changed = new MovieSourceIdentity(); changed.setId(100L); changed.setMovieId("other-movie");
        changed.setSource("GYING"); changed.setSourceType("mv"); changed.setExternalId("CaSe1"); changed.setMatchStatus("CONFIRMED");
        when(sourceIdentityService.getById(100L)).thenReturn(before, changed);
        when(gyingSourceClient.get("/resources/mv/CaSe1")).thenReturn(Map.of("resources", List.of(knownSeed())));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> service.collectMovieP2pResources("movie1", 100L));
        verifyNoInteractions(resourceLinkService, discoveryService, transferTaskService, transferRunnerService, publishService);
    }


    @Test void temporaryBaiduResourcesCannotBePublishedToGyingThroughEitherEntry() {
        properties.getBaidu().setGyingPublishEnabled(true);
        var temporary = new ResourceLink(); temporary.setId(88L); temporary.setMovieId("movie1");
        temporary.setSource("BAIDU_TEMP"); temporary.setSourceRef(TEMP_SCOPE); temporary.setType("DISK"); temporary.setProvider("BAIDU");
        temporary.setUrl("https://pan.baidu.com/s/1temp");
        assertFalse(service.publishResourceToGying(temporary));
        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "publishLocalResource", "mv", "MID1", new MovieMetadata(), temporary));
        verifyNoInteractions(gyingSourceClient);
        verify(sourceIdentityService, never()).getOne(any(), anyBoolean());
        assertEquals(TEMP_SCOPE, temporary.getSourceRef());
    }

    @Test void gyingLocalPublicationFallbacksCannotSelectOrRepairTemporaryLinks() {
        var temporary = new ResourceLink(); temporary.setId(88L); temporary.setSource("BAIDU_TEMP"); temporary.setSourceRef(TEMP_SCOPE);
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenAnswer(call -> {
            permanentResourceQuery(call.getArgument(0)); return temporary;
        });
        Object local = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "findPublishableLocalResource", "movie1", "BAIDU");
        Object bySource = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "findResourceBySourceIds", "movie1", List.of(TEMP_SCOPE));
        Object published = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "findLocalPublishedResource",
                Map.of("source_id", "SOURCE1", "url", "https://pan.baidu.com/s/1temp"));
        assertNull(local); assertNull(bySource); assertNull(published);
        verify(resourceLinkService, times(4)).getOne(any(Wrapper.class), eq(false));
        verify(resourceLinkService, never()).updateById(any()); verifyNoInteractions(gyingSourceClient);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void gyingBaiduTransferKeepsCloneHistoryAndPersistsItsOwnPermanentScope(boolean insertRace) {
        var tasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        var runner = mock(com.gying.movie.service.IBaiduTransferRunnerService.class);
        var client = mock(com.gying.movie.client.BaiduWebClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferRunnerService", runner);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduWebClient", client);
        var movie = new MovieMetadata(); movie.setId("movie1"); movie.setTitleEn("Known movie"); movie.setCategory("mv");
        var clone = new com.gying.movie.entity.ResourceDiscoveryResult(); clone.setId(990L); clone.setMovieId("movie1");
        clone.setProvider("BAIDU"); clone.setSource("QQ_BOT"); clone.setSourceRef("BAIDU_TEMP:" + TEMP_SCOPE);
        var persistedDiscovery = new java.util.concurrent.atomic.AtomicReference<com.gying.movie.entity.ResourceDiscoveryResult>();
        var persistedTask = new java.util.concurrent.atomic.AtomicReference<com.gying.movie.entity.BaiduTransferTask>();
        when(discoveryService.getOne(any(), eq(false))).thenAnswer(call -> { permanentDiscoveryQuery(call.getArgument(0)); return clone; });
        when(discoveryService.save(any())).thenAnswer(call -> {
            com.gying.movie.entity.ResourceDiscoveryResult row = call.getArgument(0); row.setId(991L); persistedDiscovery.set(row); return true;
        });
        when(discoveryService.getById(991L)).thenAnswer(call -> persistedDiscovery.get());
        when(tasks.getOne(any(), eq(false))).thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return persistedTask.get(); });
        when(tasks.save(any())).thenAnswer(call -> {
            com.gying.movie.entity.BaiduTransferTask task = call.getArgument(0); task.setId(992L); persistedTask.set(task);
            if (insertRace) throw new org.springframework.dao.DuplicateKeyException("fixture race"); return true;
        });
        when(runner.submitOne(992L)).thenAnswer(call -> {
            var task = persistedTask.get(); task.setStatus("SUCCEEDED"); task.setShareUrl("https://pan.baidu.com/s/1owned");
            return new QuarkTransferRunResult();
        });
        when(client.validateOwnShare("https://pan.baidu.com/s/1owned")).thenReturn(true);
        Object outcome = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "transferBaiduCandidate", movie,
                Map.of("provider", "BAIDU", "title", "Known movie", "source_id", "SOURCE1"), "https://pan.baidu.com/s/1source");
        assertNotNull(outcome); assertEquals("PERMANENT", persistedTask.get().getScopeKey());
        assertEquals(991L, persistedTask.get().getDiscoveryResultId()); assertEquals("SOURCE1", persistedDiscovery.get().getSourceRef());
        assertEquals("QQ_BOT", clone.getSource()); assertEquals("BAIDU_TEMP:" + TEMP_SCOPE, clone.getSourceRef());
        verify(discoveryService, never()).updateById(any()); verify(runner).submitOne(992L);
        verifyNoInteractions(gyingSourceClient, transferRunnerService, xunleiTransferRunnerService);
    }

    private MovieMetadata strictUpdateMovie(String type) {
        MovieMetadata movie = new MovieMetadata(); movie.setId("tmdb-canonical"); movie.setStatus("ACTIVE");
        movie.setCategory(type); movie.setTmdbId(9876L); movie.setTmdbType("mv".equals(type) ? "movie" : "tv");
        movie.setYear(2026); movie.setSeason("mv".equals(type) ? 3 : 2); movie.setTitleCn("Strict Film");
        movie.setTitleEn("Strict Original"); movie.setTmdbLastSyncAt(java.time.LocalDateTime.now());
        when(movieService.getById(movie.getId())).thenReturn(movie); when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie));
        return movie;
    }
    private Map<String, Object> strictSource(String type, String mid, int year, int season) {
        return Map.of("typeCode", type, "mid", mid, "title", "Strict Film", "year", year, "season", season);
    }
    private void acknowledgeStrictIdentity() {
        AtomicReference<MovieSourceIdentity> persisted = new AtomicReference<>();
        when(sourceIdentityService.list(any(Wrapper.class))).thenAnswer(c -> persisted.get() == null ? List.of() : List.of(persisted.get()));
        when(sourceIdentityService.save(any())).thenAnswer(c -> {
            MovieSourceIdentity identity = c.getArgument(0); identity.setId(88L); persisted.set(identity); return true;
        });
        when(sourceIdentityService.getById(88L)).thenAnswer(c -> persisted.get());
    }

    @Test void automaticStrictMovieSearchAcceptsMoviePartAndRequiresPersistedUniqueCanonicalIdentity() {
        var movie = strictUpdateMovie("mv"); acknowledgeStrictIdentity();
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("items", List.of(strictSource("mv", "MiD1", 2026, 1))));
        MovieSourceIdentity identity = service.resolveTmdbUpdateGyingIdentity(movie.getId());
        assertEquals("MiD1", identity.getExternalId()); assertEquals(0, identity.getSeason());
        assertEquals("TMDB_UPDATE_EXACT_SEARCH", identity.getMatchMethod());
        verify(gyingSourceClient, times(2)).get(eq("/search"), anyMap());
        verifyNoInteractions(resourceLinkService, transferTaskService, transferRunnerService, panSouClient);
    }

    @Test void automaticStrictSearchAggregatesAmbiguityAcrossChineseAndOriginalQueriesBeforeBinding() {
        var movie = strictUpdateMovie("mv");
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenAnswer(c -> {
            Map<String, Object> query = c.getArgument(1);
            return Map.of("items", List.of(strictSource("mv", "Strict Film".equals(query.get("q")) ? "MID1" : "MID2", 2026, 1)));
        });
        assertEquals("GYING_AMBIGUOUS_STRICT_MATCH", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(sourceIdentityService, never()).save(any()); verifyNoInteractions(resourceLinkService, panSouClient);
    }

    @Test void automaticStrictTvRejectsWrongYearMissingSeasonAndWrongReturnedTypeWithoutBinding() {
        var movie = strictUpdateMovie("tv");
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("items", List.of(
                strictSource("tv", "WRONGYEAR", 2020, 2),
                Map.of("typeCode", "tv", "mid", "NOSEASON", "title", "Strict Film", "year", 2026),
                strictSource("mv", "WRONGTYPE", 2026, 2), strictSource("tv", "WRONGSEASON", 2026, 1),
                Map.of("typeCode", "tv", "mid", "FLOAT", "title", "Strict Film", "year", 2026.0, "season", 2))));
        assertEquals("GYING_NO_STRICT_MATCH", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(sourceIdentityService, never()).save(any()); verifyNoInteractions(resourceLinkService, panSouClient);
    }

    @Test void automaticStrictSearchDistinguishesMalformedResponseFromEmptyResultAndNeverFallsBackToCatalog() {
        var movie = strictUpdateMovie("mv");
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("error", "upstream"));
        assertEquals("GYING_SEARCH_RESPONSE_INVALID", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(gyingSourceClient).get(eq("/search"), anyMap()); verifyNoMoreInteractions(gyingSourceClient);
        verify(sourceIdentityService, never()).save(any());
    }

    @Test void automaticStrictSearchRejectsDuplicateLocalCanonicalOwnersBeforeWritingIdentity() {
        var movie = strictUpdateMovie("mv"); var duplicate = strictUpdateMovie("mv"); duplicate.setId("another-canonical");
        when(movieService.getById(movie.getId())).thenReturn(movie); when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie, duplicate));
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("items", List.of(strictSource("mv", "MID1", 2026, 1))));
        assertEquals("GYING_CANONICAL_REVIEW_REQUIRED", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(sourceIdentityService, never()).save(any());
    }

    @Test void automaticStrictTrustedMidStillRequiresExactLiveYearBeforeAnyCollection() {
        var movie = strictUpdateMovie("tv"); MovieSourceIdentity identity = new MovieSourceIdentity(); identity.setId(77L);
        identity.setMovieId(movie.getId()); identity.setSource("GYING"); identity.setSourceType("tv"); identity.setExternalId("KNOWN");
        identity.setSeason(2); identity.setMatchStatus("CONFIRMED"); when(sourceIdentityService.list(any(Wrapper.class))).thenReturn(List.of(identity));
        when(gyingSourceClient.get("/movie/tv/KNOWN")).thenReturn(strictSource("tv", "KNOWN", 2020, 2));
        assertEquals("GYING_STRICT_DETAIL_REVIEW_REQUIRED", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(gyingSourceClient, never()).get(eq("/search"), anyMap()); verifyNoInteractions(resourceLinkService, panSouClient);
    }

    @Test void automaticStrictSearchTreatsOriginalGyingMovieWithoutTmdbBindingAsCanonicalConflict() {
        var movie = strictUpdateMovie("mv"); MovieMetadata original = new MovieMetadata(); original.setId("gying_mv_MID1");
        original.setStatus("ACTIVE"); original.setCategory("mv"); original.setTitleCn("Strict Film"); original.setYear(2026);
        when(movieService.list(any(Wrapper.class))).thenReturn(List.of(movie, original));
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("items", List.of(strictSource("mv", "MID1", 2026, 1))));
        assertEquals("GYING_CANONICAL_REVIEW_REQUIRED", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(sourceIdentityService, never()).save(any()); verifyNoInteractions(resourceLinkService, panSouClient);
    }

    @Test void automaticStrictCanonicalQueryIncludesNormalizedTitlesOfLegacyMovies() {
        var movie = strictUpdateMovie("mv"); MovieMetadata original = new MovieMetadata(); original.setId("old-gying");
        original.setStatus("ACTIVE"); original.setCategory("mv"); original.setTitleCn("Strict-Film"); original.setYear(2026);
        when(movieService.list(any(Wrapper.class))).thenAnswer(c -> {
            QueryWrapper<MovieMetadata> query = c.getArgument(0); assertTrue(query.getSqlSegment().contains("REGEXP_REPLACE"));
            return List.of(movie, original);
        });
        when(gyingSourceClient.get(eq("/search"), anyMap())).thenReturn(Map.of("items", List.of(strictSource("mv", "MID1", 2026, 1))));
        assertEquals("GYING_CANONICAL_REVIEW_REQUIRED", assertThrows(IllegalStateException.class,
                () -> service.resolveTmdbUpdateGyingIdentity(movie.getId())).getMessage());
        verify(sourceIdentityService, never()).save(any());
    }


    @Test void domesticWeeklySelectionUsesXunleiDespiteHigherQualityAndExistingOwnedQuark() {
        var movie = movie("WEEK-CN", "国产周榜", "mv", "AVAILABLE"); movie.setRegions(List.of("中国大陆"));
        when(gyingSourceClient.get("/movie/mv/WEEK-CN")).thenReturn(Map.of("title", movie.getTitleCn(),
                "ownResources", List.of(ownedVideo("QUARK", "OLD-OWN", "old")), "resources", List.of(
                    Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/quark", "source_id", "Q1", "title", "国产周榜 4K"),
                    Map.of("provider", "XUNLEI", "url", "https://pan.xunlei.com/s/xunlei", "source_id", "X1", "title", "国产周榜 720P"))));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        var discovery = new ResourceDiscoveryResult(); discovery.setId(8L); discovery.setMovieId(movie.getId());
        when(discoveryService.getOne(any(Wrapper.class), eq(false))).thenReturn(discovery);
        var transfer = new XunleiTransferTask(); transfer.setId(9L); transfer.setDiscoveryResultId(8L); transfer.setStatus("PENDING");
        when(xunleiTransferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(transfer);
        when(xunleiTransferTaskService.getById(9L)).thenReturn(transfer);
        when(xunleiTransferRunnerService.submitOne(9L)).thenReturn(new QuarkTransferRunResult());

        assertThrows(IllegalStateException.class, () -> service.ensureWeeklyMovieResource("mv", "WEEK-CN"));

        assertEquals("XUNLEI", discovery.getProvider()); verify(xunleiTransferRunnerService).submitOne(9L);
        verifyNoInteractions(transferTaskService, transferRunnerService, shareService);
        assertEquals("AVAILABLE", movie.getResourceStatus());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void domesticWeeklyReportsUnavailableAlternativesWithoutEnablingThemOrMarkingTrailer(boolean alternativeEnabled) {
        properties.getXunlei().setEnabled(alternativeEnabled); properties.getXunlei().setDiscoveryEnabled(alternativeEnabled);
        properties.getBaidu().setEnabled(false); properties.getBaidu().setDiscoveryEnabled(false);
        var movie = movie("WEEK-NONE", "国产周榜", "mv", "AVAILABLE"); movie.setRegions(List.of("CN"));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(gyingSourceClient.get("/movie/mv/WEEK-NONE")).thenReturn(Map.of("title", movie.getTitleCn(), "resources", List.of(
                Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/quark", "source_id", "Q1", "title", "国产周榜 4K"))));

        var result = service.ensureWeeklyMovieResource("mv", "WEEK-NONE");

        assertEquals(alternativeEnabled ? "NO_TRANSFERABLE_RESOURCE" : "DISABLED", result.get("status"));
        assertTrue(String.valueOf(result.get("reason")).contains("百度"));
        assertEquals("AVAILABLE", movie.getResourceStatus()); assertEquals(alternativeEnabled, properties.getXunlei().isEnabled());
        assertFalse(properties.getBaidu().isEnabled());
        verifyNoInteractions(transferTaskService, transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService, discoveryService);
        verify(gyingSourceClient, never()).post(eq("/publish"), any());
    }

    @ParameterizedTest @ValueSource(strings = {"中国大陆", "UNKNOWN"})
    void domesticAndUnverifiedQuarkTransferFailsBeforeAnyTaskOrSourceWrite(String region) {
        var movie = movie("CN-GATE", "国产影片", "mv", "AVAILABLE");
        movie.setRegions("UNKNOWN".equals(region) ? List.of() : List.of(region));
        var candidate = Map.<String, Object>of("provider", "QUARK", "url", "https://pan.quark.cn/s/source", "title", movie.getTitleCn());

        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "transferCandidate", movie, candidate));

        verifyNoInteractions(transferTaskService, transferRunnerService, discoveryService, publishService, shareService, resourceLinkService);
    }

    @Test void domesticQuarkRepairPreservesOldShareAndSavedPathWithoutResharing() {
        var movie = movie("CN-REPAIR", "国产影片", "mv", "AVAILABLE"); movie.setRegions(List.of("中国大陆"));
        when(movieService.getById(movie.getId())).thenReturn(movie);
        var local = new ResourceLink(); local.setId(42L); local.setMovieId(movie.getId()); local.setProvider("QUARK");
        local.setUrl("https://pan.quark.cn/s/old-share");
        var transfer = new QuarkTransferTask(); transfer.setId(43L); transfer.setMovieId(movie.getId());
        transfer.setSavedPath("/old-path"); transfer.setShareUrl(local.getUrl()); transfer.setStatus("SUCCEEDED");
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(local);
        when(transferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(transfer);
        var item = new java.util.LinkedHashMap<String, Object>(Map.of("provider", "QUARK", "url", local.getUrl(), "source_id", "OLD1", "checkStatus", "INVALID"));

        Map<String, Object> result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "repairCheckedPublishedResources", Map.of("items", List.of(item)));

        assertEquals(1, result.get("skipped")); assertEquals("SUCCEEDED", transfer.getStatus());
        assertEquals(local.getUrl(), transfer.getShareUrl()); assertEquals("/old-path", transfer.getSavedPath());
        verify(transferTaskService, never()).updateById(any(QuarkTransferTask.class));
        verify(resourceLinkService, never()).updateById(any(ResourceLink.class));
        verifyNoInteractions(transferRunnerService, shareService, xunleiTransferTaskService, xunleiTransferRunnerService, gyingSourceClient);
    }

    @Test void originalGyingDiscoveryReadsDomesticThirdPartyLinksWithoutCheckingOwnedSharesOrFileCollectionFlags() {
        var movie = movie("CN-ORIGINAL", "国产影片", "mv", "AVAILABLE"); movie.setRegions(List.of("中国大陆"));
        properties.getQuark().setVideoEnabled(false); properties.getQuark().setTransferEnabled(false);
        var identity = new MovieSourceIdentity(); identity.setMovieId(movie.getId()); identity.setSource("GYING");
        identity.setSourceType("mv"); identity.setExternalId("CN-ORIGINAL");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(gyingSourceClient.get("/movie/mv/CN-ORIGINAL")).thenReturn(Map.of("title", movie.getTitleCn(),
                "ownResources", List.of(ownedVideo("QUARK", "OWN", "old")), "resources", List.of(
                    Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/source", "source_id", "Q1", "title", movie.getTitleCn()),
                    Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/own", "source_id", "OWN", "title", movie.getTitleCn(), "is_own", true))));

        var links = service.discoverOriginalResources(movie, 10);

        assertEquals(1, links.size()); assertEquals("https://pan.quark.cn/s/source", links.get(0).getUrl());
        assertEquals("GYING", links.get(0).getSource());
        verifyNoInteractions(panSouClient, transferTaskService, transferRunnerService, shareService, discoveryService, resourceLinkService, publishService);
    }

    @Test void normalGyingDiscoveryNeverChecksDomesticQuarkCandidates() {
        var movie = movie("CN-NORMAL", "国产影片", "mv", "AVAILABLE"); movie.setRegions(List.of("中国大陆"));
        var identity = new MovieSourceIdentity(); identity.setMovieId(movie.getId()); identity.setSource("GYING");
        identity.setSourceType("mv"); identity.setExternalId("CN-NORMAL");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        when(gyingSourceClient.get("/movie/mv/CN-NORMAL")).thenReturn(Map.of("title", movie.getTitleCn(), "resources", List.of(
                Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/source", "source_id", "Q1", "title", movie.getTitleCn()))));

        assertTrue(service.discoverResources(movie, 10).isEmpty());

        var checked = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(panSouClient).checkLinksByProvider(checked.capture()); assertTrue(checked.getValue().isEmpty());
        verifyNoInteractions(transferTaskService, transferRunnerService, discoveryService, shareService);
    }

    @Test void originalLinkMarkerCannotBeTransferredOrReusedAsPermanentDiscovery() {
        var movie = movie("ORIGINAL-GATE", "Known movie", "mv", "AVAILABLE");
        var candidate = Map.<String, Object>of("provider", "XUNLEI", "url", "https://pan.xunlei.com/s/original", "source", "QQ_BOT_ORIGINAL_LINK");
        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "transferCandidate", movie, candidate));
        var marker = new ResourceDiscoveryResult(); marker.setSource("QQ_BOT_ORIGINAL_LINK");
        ResourceDiscoveryResult reusable = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "permanentDiscovery", marker);
        assertNull(reusable); verifyNoInteractions(discoveryService, transferTaskService, transferRunnerService, xunleiTransferTaskService, xunleiTransferRunnerService);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void gyingDiscoveryExcludesTruthyOwnFlagsAndSnapshotOwnedUrlsOrSourceIds(boolean originalLinksOnly) {
        var movie = movie("OWN-SAFETY", "Known movie", "mv", "AVAILABLE");
        var identity = new MovieSourceIdentity(); identity.setMovieId(movie.getId()); identity.setSource("GYING");
        identity.setSourceType("mv"); identity.setExternalId("OWN-SAFETY");
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        var resources = new java.util.ArrayList<Map<String, Object>>();
        int index = 0;
        for (Object ownFlag : List.of(true, 1, 1L, "true", "TRUE", "1", " yes ")) {
            resources.add(Map.of("provider", "QUARK", "title", "Known movie 8K",
                    "url", "https://pan.quark.cn/s/owned-flag-" + index++, "is_own", ownFlag));
        }
        resources.add(Map.of("provider", "QUARK", "title", "Known movie 4K",
                "url", "https://pan.quark.cn/s/owned-url", "source_id", "OTHER-ID", "is_own", false));
        resources.add(Map.of("provider", "QUARK", "title", "Known movie 4K",
                "url", "https://pan.quark.cn/s/moved-owned-url", "source_id", "OWN-ID", "is_own", "0"));
        resources.add(Map.of("provider", "QUARK", "title", "Known movie 1080P",
                "url", "https://pan.quark.cn/s/third-party", "source_id", "SAFE-ID", "is_own", "false"));
        when(gyingSourceClient.get("/movie/mv/OWN-SAFETY")).thenReturn(Map.of("title", movie.getTitleCn(),
                "resources", resources, "ownResources", List.of(Map.of("url", "https://pan.quark.cn/s/owned-url", "source_id", "OWN-ID"))));

        var links = originalLinksOnly ? service.discoverOriginalResources(movie, 10) : service.discoverResources(movie, 10);

        assertEquals(1, links.size()); assertEquals("https://pan.quark.cn/s/third-party", links.get(0).getUrl());
        if (originalLinksOnly) verifyNoInteractions(panSouClient);
        else {
            var checked = org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(panSouClient).checkLinksByProvider(checked.capture());
            assertEquals(Map.of("https://pan.quark.cn/s/third-party", "QUARK"), checked.getValue());
        }
        verifyNoInteractions(transferTaskService, transferRunnerService, shareService, discoveryService, resourceLinkService, publishService);
    }

    @Test void ownFlagParserPreservesExplicitFalseThirdPartyRows() {
        var resources = new java.util.ArrayList<Map<String, Object>>();
        int index = 0;
        for (Object ownFlag : List.of(false, 0, 0L, "false", "FALSE", "0", "no")) {
            resources.add(Map.of("provider", "QUARK", "url", "https://pan.quark.cn/s/source-" + index++, "is_own", ownFlag));
        }
        List<Map<String, Object>> selected = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "thirdPartyResources", Map.of("resources", resources));
        assertEquals(resources, selected); verifyNoInteractions(panSouClient, gyingSourceClient, discoveryService, transferTaskService);
    }
    @Test
    void interactiveGyingDiscoveryKeepsAllSixtyFiveSameProviderSourcesWhileBackendStaysCurated() {
        var movie = movie("gying_tv_selected-first-season", "指环王：力量之戒 第一季", "tv", "AVAILABLE");
        movie.setSeason(1); movie.setYear(2022); movie.setRegions(List.of("美国"));
        var identity = new MovieSourceIdentity(); identity.setMovieId(movie.getId()); identity.setSource("GYING");
        identity.setSourceType("tv"); identity.setExternalId("SELECTED1"); identity.setSeason(1);
        when(sourceIdentityService.getOne(any(Wrapper.class), eq(false))).thenReturn(identity);
        var resources = new java.util.ArrayList<Map<String, Object>>();
        for (int n = 1; n <= 65; n++) resources.add(Map.of("provider", "QUARK", "source_id", "SOURCE" + n,
                "url", "https://pan.quark.cn/s/source-" + n, "title", "指环王：力量之戒 第一季 4K 版本" + n));
        when(gyingSourceClient.get("/movie/tv/SELECTED1")).thenReturn(Map.of("title", movie.getTitleCn(), "resources", resources));

        var interactive = service.discoverOriginalResources(movie, 300);

        assertEquals(65, interactive.size());
        assertEquals(65, interactive.stream().map(DiscoveredResource::getUrl).distinct().count());
        assertTrue(interactive.stream().allMatch(row -> "GYING".equals(row.getSource()) && "QUARK".equals(row.getProvider())));
        verifyNoInteractions(panSouClient, transferTaskService, transferRunnerService, shareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, publishService);

        var backend = service.discoverResources(movie, 300);

        assertEquals(5, backend.size());
        var checked = ArgumentCaptor.forClass(Map.class);
        verify(panSouClient).checkLinksByProvider(checked.capture());
        assertEquals(20, checked.getValue().size());
        verifyNoInteractions(transferTaskService, transferRunnerService, shareService,
                xunleiTransferTaskService, xunleiTransferRunnerService, publishService);
        verify(gyingSourceClient, never()).get(org.mockito.ArgumentMatchers.contains("SELECTED2"));
    }

    @Test
    void checkPublishedResourcesMarksEmptyQuarkShareInvalidWhenPanSouReportsOk() {
        var quarkShareClient = mock(com.gying.movie.client.QuarkShareClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "quarkShareClient", quarkShareClient);
        String emptyUrl = "https://pan.quark.cn/s/emptyshare123";
        Map<String, Object> published = Map.of(
                "source_id", "SRC-EMPTY-1",
                "type_code", "tv",
                "mid", "EMPTY1",
                "provider", "QUARK",
                "url", emptyUrl,
                "title", "指环王 4K");
        when(gyingSourceClient.get("/my-resources?limit=10")).thenReturn(Map.of("items", List.of(published)));
        when(panSouClient.checkLinksByProvider(anyMap())).thenReturn(Map.of(
                emptyUrl, new LinkCheckResult(emptyUrl, true, true, "链接有效")));
        when(quarkShareClient.verifyAnonymousShareNotEmpty(emptyUrl)).thenReturn(
                new LinkCheckResult(emptyUrl, true, false, "Quark share is empty (files deleted or moved)"));

        Map<String, Object> result = service.checkPublishedResources(10, false);

        assertEquals(1, result.get("checked"));
        assertEquals(0, result.get("valid"));
        assertEquals(1, result.get("invalid"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");
        assertEquals("INVALID", items.get(0).get("checkStatus"));
    }

    @Test
    void repairPublishedResourcesSkipsSharedParentWithoutUpdatingChildren() {
        String oldUrl = "https://pan.quark.cn/s/old-parent-share";
        String newUrl = "https://pan.quark.cn/s/new-parent-share";
        MovieMetadata movie = movie("tmdb_tv_parent", "指环王：力量之戒 第三季", "tv", "AVAILABLE");
        movie.setYear(2026);
        movie.setRegions(List.of("美国"));
        ResourceLink parent = new ResourceLink();
        parent.setId(28989L);
        parent.setMovieId(movie.getId());
        parent.setProvider("QUARK");
        parent.setType("DISK");
        parent.setSource("GYING_PUBLISHED");
        parent.setSourceRef("SRC-PARENT-1");
        parent.setUrl(oldUrl);
        parent.setLinkStatus("INVALID");

        ResourceLink childBinding = new ResourceLink();
        childBinding.setId(29442L);
        childBinding.setMovieId("gying_tv_lKkQ");
        childBinding.setProvider("QUARK");
        childBinding.setType("DISK");
        childBinding.setSource("RESOURCE_BINDING");
        childBinding.setSourceRef("28989");
        childBinding.setUrl(oldUrl);
        childBinding.setLinkStatus("INVALID");

        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(7001L);
        task.setMovieId(movie.getId());
        task.setSavedPath("/GYing Resource Hub/tv/lotr");
        task.setShareUrl(oldUrl);
        task.setStatus("SUBMITTED");

        Map<String, Object> published = Map.of(
                "source_id", "SRC-PARENT-1", "bind_count", 1, "account_page", 2,
                "type_code", "tv",
                "mid", "vBqx",
                "provider", "QUARK",
                "url", oldUrl,
                "title", "指环王：力量之戒 第三季");
        when(gyingSourceClient.get("/my-resources?limit=10")).thenReturn(Map.of("items", List.of(published)));
        when(gyingSourceClient.get("/movie/tv/vBqx")).thenReturn(Map.of("ownResources", List.of(
                Map.of("source_id", "SRC-PARENT-1", "url", newUrl, "provider", "QUARK", "is_own", true))));
        when(panSouClient.checkLinksByProvider(anyMap())).thenAnswer(call -> {
            Map<String, String> links = call.getArgument(0);
            Map<String, LinkCheckResult> res = new java.util.LinkedHashMap<>();
            for (String u : links.keySet()) {
                boolean ok = newUrl.equals(u);
                res.put(u, new LinkCheckResult(u, true, ok, ok ? "ok" : "invalid"));
            }
            return res;
        });
        when(resourceLinkService.getOne(any(Wrapper.class), eq(false))).thenReturn(parent);
        when(resourceLinkService.count(any(Wrapper.class))).thenReturn(1L);
        when(resourceLinkService.updateById(any(ResourceLink.class))).thenReturn(true);
        when(movieService.getById(movie.getId())).thenReturn(movie);
        when(transferTaskService.getOne(any(Wrapper.class), eq(false))).thenReturn(task);
        when(transferTaskService.updateById(any(QuarkTransferTask.class))).thenReturn(true);
        when(shareService.ensureShareUrl(task)).thenReturn(newUrl);

        Map<String, Object> result = service.repairPublishedResources(10);

        assertEquals(0, result.get("repaired"));
        assertEquals(1, result.get("skipped"));
        assertEquals(oldUrl, parent.getUrl());
        assertEquals(oldUrl, childBinding.getUrl());
        verify(resourceLinkService, never()).updateById(childBinding);
        verify(gyingSourceClient, never()).post(any(), any());
        verifyNoInteractions(shareService);
    }

}
