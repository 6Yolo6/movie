package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.BaiduScopeTestAssertions.*;
import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceLinkService;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ResourceHubPublishServiceImplTest {

    @Test
    void websitePublicationDoesNotTreatAMovieSeasonAsATvSeasonAndKeepsTechnicalMetadata() {
        ResourceHubProperties properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var discovery = new ResourceDiscoveryResult(); discovery.setId(100L); discovery.setMovieId("movie-thunder");
        discovery.setStatus("DISCOVERED"); discovery.setTitle("雷霆特攻队* (2025) 4K 中字");
        discovery.setResourceType("DISK"); discovery.setProvider("XUNLEI");
        discovery.setOriginalUrl("https://pan.xunlei.com/s/source"); discovery.setShareUrl("https://pan.xunlei.com/s/owned");
        discovery.setQuality("4K"); discovery.setSubtitle("中文字幕");
        var movie = new MovieMetadata(); movie.setId(discovery.getMovieId()); movie.setTitleCn("雷霆特攻队*");
        movie.setSeason(1); movie.setCategory("mv"); movie.setTmdbType("movie"); movie.setYear(2025);
        movie.setGenres(java.util.List.of("剧情", "科幻", "动作"));
        when(discoveries.getById(discovery.getId())).thenReturn(discovery); when(movies.getById(movie.getId())).thenReturn(movie);
        var saved = new AtomicReference<ResourceLink>();
        doAnswer(call -> { saved.set(call.getArgument(0)); return true; }).when(resources).save(any(ResourceLink.class));
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources, mock(IQuarkTransferTaskService.class),
                mock(IQuarkShareService.class), movies);

        var result = service.publishDiscovery(discovery.getId());

        assertEquals(1, result.getPublished()); assertEquals(0, result.getFailed());
        assertEquals("【剧情科幻动作】雷霆特攻队* 4K 中文字幕 (2025)", saved.get().getName());
        assertEquals("4K", saved.get().getQuality()); assertEquals("中文字幕", saved.get().getSubtitle());
    }

    @Test
    void doesNotPublishOriginalXunleiLinkBeforeOwnShareIsReady() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IResourceLinkService resourceService = mock(IResourceLinkService.class);
        IQuarkTransferTaskService transferService = mock(IQuarkTransferTaskService.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        ResourceHubPublishServiceImpl service = new ResourceHubPublishServiceImpl(
                properties, discoveryService, resourceService, transferService, shareService, movieService);

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(900L);
        discovery.setMovieId("bLL9W");
        discovery.setTitle("青年华盛顿 (2026) 4K");
        discovery.setProvider("XUNLEI");
        discovery.setResourceType("DISK");
        discovery.setOriginalUrl("https://pan.xunlei.com/s/source-share");
        discovery.setOriginalUrlHash("source-hash");
        discovery.setStatus("DISCOVERED");
        MovieMetadata movie = new MovieMetadata();
        movie.setId(discovery.getMovieId());
        movie.setTitleCn("青年华盛顿");
        movie.setYear(2026);
        movie.setStatus("ACTIVE");

        when(discoveryService.getById(900L)).thenReturn(discovery);
        when(movieService.getById(discovery.getMovieId())).thenReturn(movie);

        ResourceHubPublishResult result = service.publishDiscovery(900L);

        assertEquals(0, result.getPublished());
        assertEquals(1, result.getSkipped());
        assertEquals(0, result.getFailed());
        assertEquals("Xunlei own share is not ready", discovery.getFailureReason());
        verify(resourceService, never()).save(any(ResourceLink.class));
    }

    @Test
    void recoversFailedShareAndPublishesResource() {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.setEnabled(true);
        properties.setAutoApprove(true);
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IResourceLinkService resourceService = mock(IResourceLinkService.class);
        IQuarkTransferTaskService transferService = mock(IQuarkTransferTaskService.class);
        IQuarkShareService shareService = mock(IQuarkShareService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        ResourceHubPublishServiceImpl service = new ResourceHubPublishServiceImpl(
                properties,
                discoveryService,
                resourceService,
                transferService,
                shareService,
                movieService);

        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(585L);
        discovery.setMovieId("tmdb_tv_312949");
        discovery.setTitle("尼古喵喵 (2026)");
        discovery.setProvider("QUARK");
        discovery.setResourceType("DISK");
        discovery.setOriginalUrl("https://pan.quark.cn/s/source");
        discovery.setOriginalUrlHash("source-hash");
        discovery.setStatus("FAILED");
        discovery.setFailureReason("share creation failed: Saved Quark folder is empty");
        MovieMetadata movie = new MovieMetadata();
        movie.setId(discovery.getMovieId());
        movie.setTitleCn("尼古喵喵");
        movie.setSeason(1);
        movie.setCategory("tv");
        movie.setYear(2026);
        movie.setStatus("ACTIVE");
        QuarkTransferTask transfer = new QuarkTransferTask();
        transfer.setId(220L);
        transfer.setDiscoveryResultId(585L);
        transfer.setMovieId(discovery.getMovieId());
        transfer.setStatus("FAILED");
        transfer.setSavedPath("/GYing Resource Hub/tv/尼古喵喵");

        when(discoveryService.getById(585L)).thenReturn(discovery);
        when(movieService.getById(discovery.getMovieId())).thenReturn(movie);
        when(transferService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(transfer);
        when(shareService.ensureShareUrl(transfer)).thenReturn("https://pan.quark.cn/s/own-share");
        AtomicReference<ResourceLink> savedLink = new AtomicReference<>();
        doAnswer(invocation -> {
            ResourceLink link = invocation.getArgument(0);
            link.setId(1700L);
            savedLink.set(link);
            return true;
        }).when(resourceService).save(any(ResourceLink.class));

        ResourceHubPublishResult result = service.publishDiscovery(585L);

        assertEquals(1, result.getPublished());
        assertEquals(0, result.getSkipped());
        assertEquals(0, result.getFailed());
        assertEquals("SAVED", discovery.getStatus());
        assertEquals(1700L, discovery.getResourceLinkId());
        assertEquals("\u5c3c\u53e4\u55b5\u55b5 \u7b2c1\u5b63 (2026)", savedLink.get().getName());
    }
    @Test
    void publishesCollectionRangeAndResolutionInsteadOfOverwritingWithSeasonOne() {
        ResourceHubProperties properties = new ResourceHubProperties(); properties.setEnabled(true);
        IResourceDiscoveryResultService discoveries = mock(IResourceDiscoveryResultService.class);
        IResourceLinkService resources = mock(IResourceLinkService.class);
        IMovieMetadataService movies = mock(IMovieMetadataService.class);
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(100L); discovery.setMovieId("series"); discovery.setStatus("DISCOVERED");
        discovery.setTitle("【全六季】《破产姐妹》1-6季【1080P蓝光】");
        discovery.setResourceType("DISK"); discovery.setProvider("XUNLEI");
        discovery.setOriginalUrl("https://pan.xunlei.com/s/source");
        discovery.setShareUrl("https://pan.xunlei.com/s/owned");
        MovieMetadata movie = new MovieMetadata(); movie.setId("series"); movie.setTitleCn("破产姐妹 第一季");
        movie.setSeriesName("破产姐妹"); movie.setSeason(1); movie.setCategory("tv");
        when(discoveries.getById(100L)).thenReturn(discovery); when(movies.getById("series")).thenReturn(movie);
        AtomicReference<ResourceLink> saved = new AtomicReference<>();
        doAnswer(call -> { ResourceLink link=call.getArgument(0); link.setId(101L); saved.set(link); return true; })
                .when(resources).save(any(ResourceLink.class));
        ResourceHubPublishResult result = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies).publishDiscovery(100L);
        assertEquals(1, result.getPublished());
        assertEquals("破产姐妹 第1-6季合集 1080P", saved.get().getName());
    }

    @Test
    void publishesTheReportedCountedCollectionWithItsFullSeasonRangeAndQuality() {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var discovery = new ResourceDiscoveryResult();
        discovery.setId(11533L);
        discovery.setMovieId("VPL8");
        discovery.setStatus("DISCOVERED");
        discovery.setTitle("✅✅✅单身即地狱（5季合）4K高码率 韩语中字 【类型：爱情 / 真人秀】【440G】");
        discovery.setResourceType("DISK");
        discovery.setProvider("QUARK");
        discovery.setOriginalUrl("https://pan.quark.cn/s/five-season-fixture");
        discovery.setShareUrl("https://pan.quark.cn/s/owned-collection-fixture");
        var movie = new MovieMetadata();
        movie.setId("VPL8");
        movie.setTitleCn("单身即地狱第四季");
        movie.setSeriesName("单身即地狱");
        movie.setSeason(4);
        movie.setCategory("tv");
        when(discoveries.getById(discovery.getId())).thenReturn(discovery);
        when(movies.getById(movie.getId())).thenReturn(movie);
        AtomicReference<ResourceLink> saved = new AtomicReference<>();
        doAnswer(call -> {
            ResourceLink link = call.getArgument(0);
            link.setId(115340L);
            saved.set(link);
            return true;
        }).when(resources).save(any(ResourceLink.class));
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);

        var result = service.publishDiscovery(discovery.getId());

        assertEquals(1, result.getPublished(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        assertEquals("单身即地狱 第1-5季合集 4K 中文字幕", saved.get().getName());
        assertEquals(movie.getId(), saved.get().getMovieId());
        assertEquals(discovery.getShareUrl(), saved.get().getUrl());
        assertEquals("SAVED", discovery.getStatus());
    }

    @Test void temporaryCloneIsRejectedWithoutChangingItsHistoryOrPublishing() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class); var movies = mock(IMovieMetadataService.class);
        var shares = mock(IQuarkShareService.class); var transfers = mock(IQuarkTransferTaskService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources, transfers, shares, movies);
        var clone = new ResourceDiscoveryResult(); clone.setId(991L); clone.setStatus("SAVED");
        clone.setSource("QQ_BOT"); clone.setSourceRef("BAIDU_TEMP:" + TEMP_SCOPE); clone.setResourceLinkId(88L);
        clone.setShareUrl("https://pan.baidu.com/s/1temporary"); clone.setFailureReason("original history");
        when(discoveries.getById(991L)).thenReturn(clone);
        var result = service.publishDiscovery(991L);
        assertEquals(1, result.getFailed()); assertEquals(0, result.getPublished());
        assertEquals("original history", clone.getFailureReason()); assertEquals("SAVED", clone.getStatus());
        verify(discoveries, never()).updateById(any());
        org.mockito.Mockito.verifyNoInteractions(resources, movies, shares, transfers);
    }

    @Test
    void staleManualDiscoveryCannotBeRepublishedAsAnImportedResource() {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        var row = publishableDiscovery("QUARK");
        row.setSource("ADMIN_MANUAL");
        row.setSourceRef("77");
        row.setShareUrl("https://pan.quark.cn/s/owned");
        when(discoveries.getById(row.getId())).thenReturn(row);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.publishDiscovery(row.getId()));
        var rejected = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.publishDiscovery(row.getId(), row));
        assertEquals(409, rejected.getStatusCode().value());
        assertTrue(rejected.getReason().contains("影片发布流"));
        verify(discoveries, never()).updateById(any());
        org.mockito.Mockito.verifyNoInteractions(resources, movies);
    }

    @Test
    void publishingASelectionLeavesOtherInvalidQuarkVersionsAlone() {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        var row = publishableDiscovery("XUNLEI");
        row.setSource("PANSOU");
        row.setTaskId(8L);
        var film = publishableMovie(); film.setStatus("ACTIVE");
        when(discoveries.getById(row.getId())).thenReturn(row);
        when(movies.getById(row.getMovieId())).thenReturn(film);
        when(resources.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("source_url =") && sql.contains("source =") && sql.contains("deleted_at IS NULL"));
            assertTrue(query.getParamNameValuePairs().containsValue("RESOURCE_HUB"));
            assertFalse(query.getParamNameValuePairs().containsValue("QUARK"));
            return null;
        });
        var created = new AtomicReference<ResourceLink>();
        when(resources.save(any(ResourceLink.class))).thenAnswer(call -> {
            ResourceLink link = call.getArgument(0);
            link.setId(41L);
            created.set(link);
            return true;
        });

        var result = service.publishDiscovery(row.getId(), row);

        assertEquals(1, result.getPublished());
        assertEquals(41L, row.getResourceLinkId());
        var link = created.get();
        assertEquals("RESOURCE_HUB", link.getSource());
        assertEquals(row.getMovieId(), link.getMovieId());
        assertEquals(row.getOriginalUrl(), link.getSourceUrl());
        assertEquals(row.getShareUrl(), link.getUrl());
        assertEquals("NORMAL", link.getLinkStatus());
        assertEquals(1, link.getAuditStatus());
        assertTrue(link.getAutoCollected());
        assertNotNull(link.getValidatedAt());
        verify(resources, never()).updateById(any());
    }

    @Test
    void publishingASelectionRejectsAChangedShareAndConflictingLinkOwnership() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        var row = publishableDiscovery("XUNLEI");
        var expected = publishableDiscovery("XUNLEI");
        var film = publishableMovie(); film.setStatus("ACTIVE");
        when(discoveries.getById(row.getId())).thenReturn(row);
        row.setShareUrl("https://pan.xunlei.com/s/replaced");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.publishDiscovery(row.getId(), expected));
        org.mockito.Mockito.verifyNoInteractions(resources, movies);

        var manual = new ResourceLink(); manual.setId(75L); manual.setSource("ADMIN_MANUAL");
        when(movies.getById(row.getMovieId())).thenReturn(film);
        when(resources.getOne(any(QueryWrapper.class))).thenReturn(manual);
        assertEquals(1, service.publishDiscovery(row.getId(), row).getFailed());
        assertEquals(1, service.publishDiscovery(row.getId()).getFailed());
        assertEquals("ADMIN_MANUAL", manual.getSource());
        verify(resources, never()).save(any());
        verify(resources, never()).updateById(any());
    }

    @Test
    void ordinaryDiscoveryCannotRecoverASelectedQuarkTransferWithTheSameSource() {
        var properties = new ResourceHubProperties();
        properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var movies = mock(IMovieMetadataService.class);
        var tasks = mock(IQuarkTransferTaskService.class);
        var shares = mock(IQuarkShareService.class);
        var links = mock(IResourceLinkService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, links, tasks, shares, movies);
        var row = publishableDiscovery("QUARK");
        row.setOriginalUrl("https://pan.quark.cn/s/source");
        row.setOriginalUrlHash("same-source");
        row.setShareUrl(null);
        when(discoveries.getById(row.getId())).thenReturn(row);
        when(movies.getById(row.getMovieId())).thenReturn(publishableMovie());
        var selected = new QuarkTransferTask();
        selected.setDiscoveryResultId(row.getId() + 1);
        selected.setOriginalUrlHash(row.getOriginalUrlHash());
        selected.setMovieId(row.getMovieId());
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            String condition = query.getSqlSegment();
            if (!condition.contains("original_url_hash")) return null;
            return condition.contains("NOT EXISTS") && condition.contains("$.deferTransfer") ? null : selected;
        });

        assertEquals(1, service.publishDiscovery(row.getId()).getSkipped());
        verify(tasks, org.mockito.Mockito.times(2)).getOne(any(QueryWrapper.class), eq(false));
        org.mockito.Mockito.verifyNoInteractions(shares, links);
    }

    @Test void pendingPublicationExcludesClonesBeforeApplyingItsLimit() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        when(discoveries.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            permanentDiscoveryQuery(query);
            assertTrue(query.getSqlSegment().contains("$.deferTransfer"));
            return java.util.List.of();
        });
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, mock(IResourceLinkService.class),
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), mock(IMovieMetadataService.class));
        assertEquals(0, service.publishPending(1).getPublished());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {TEMP_SCOPE, "UNRECOGNIZED"})
    void baiduPublishCannotUseATemporaryOrUnknownScopeTask(String scope) {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        var resources = mock(IResourceLinkService.class); var movies = mock(IMovieMetadataService.class);
        var tasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        var client = mock(com.gying.movie.client.BaiduWebClient.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduWebClient", client);
        var discovery = publishableDiscovery("BAIDU");
        when(discoveries.getById(992L)).thenReturn(discovery); when(movies.getById("movie1")).thenReturn(publishableMovie());
        var temporary = new com.gying.movie.entity.BaiduTransferTask(); temporary.setScopeKey(scope);
        temporary.setStatus("SUCCEEDED"); temporary.setPhase("SHARED"); temporary.setShareUrl(discovery.getShareUrl());
        when(tasks.getOne(any(), eq(false))).thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return temporary; });
        var result = service.publishDiscovery(992L);
        assertEquals(1, result.getSkipped()); assertEquals(0, result.getPublished());
        org.mockito.Mockito.verifyNoInteractions(client, resources);
    }

    @Test void permanentPublicationCannotOverwriteAnExplicitlyLinkedTemporaryResource() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        var discovery = publishableDiscovery("XUNLEI"); discovery.setResourceLinkId(88L);
        var temporary = new ResourceLink(); temporary.setId(88L); temporary.setSource("BAIDU_TEMP");
        temporary.setSourceRef(TEMP_SCOPE); temporary.setUrl("https://pan.baidu.com/s/1temporary");
        when(discoveries.getById(992L)).thenReturn(discovery); when(movies.getById("movie1")).thenReturn(publishableMovie());
        when(resources.getById(88L)).thenReturn(temporary);
        assertEquals(1, service.publishDiscovery(992L).getFailed());
        assertEquals("BAIDU_TEMP", temporary.getSource()); assertEquals(TEMP_SCOPE, temporary.getSourceRef());
        assertEquals("https://pan.baidu.com/s/1temporary", temporary.getUrl());
        verify(resources, never()).updateById(any()); verify(resources, never()).update(any()); verify(resources, never()).save(any());
    }

    @Test void permanentPublicationDoesNotReuseTemporaryLinksFoundByUrlOrSourceUrl() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        var discovery = publishableDiscovery("XUNLEI");
        var temporary = new ResourceLink(); temporary.setId(88L); temporary.setSource("BAIDU_TEMP"); temporary.setSourceRef(TEMP_SCOPE);
        when(discoveries.getById(992L)).thenReturn(discovery); when(movies.getById("movie1")).thenReturn(publishableMovie());
        when(resources.getOne(any())).thenAnswer(call -> { permanentResourceQuery(call.getArgument(0)); return temporary; });
        when(resources.getOne(any(), eq(false))).thenAnswer(call -> { permanentResourceQuery(call.getArgument(0)); return temporary; });
        when(resources.save(any())).thenAnswer(call -> { ((ResourceLink) call.getArgument(0)).setId(89L); return true; });
        assertEquals(1, service.publishDiscovery(992L).getPublished());
        assertEquals("BAIDU_TEMP", temporary.getSource()); assertEquals(TEMP_SCOPE, temporary.getSourceRef());
        verify(resources, never()).updateById(any()); verify(resources, never()).update(any());
    }

    private ResourceDiscoveryResult publishableDiscovery(String provider) {
        var row = new ResourceDiscoveryResult(); row.setId(992L); row.setMovieId("movie1"); row.setTitle("Known movie");
        row.setProvider(provider); row.setResourceType("DISK"); row.setStatus("DISCOVERED");
        row.setOriginalUrl("BAIDU".equals(provider) ? "https://pan.baidu.com/s/1source" : "https://pan.xunlei.com/s/source");
        row.setShareUrl("BAIDU".equals(provider) ? "https://pan.baidu.com/s/1owned" : "https://pan.xunlei.com/s/owned");
        return row;
    }

    private MovieMetadata publishableMovie() {
        var movie = new MovieMetadata(); movie.setId("movie1"); movie.setTitleEn("Known movie"); movie.setCategory("mv");
        return movie;
    }


    @Test void permanentBaiduShareStillRequiresLiveValidationAndPublishes() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        properties.getBaidu().setEnabled(true); properties.getBaidu().setVideoEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class); var tasks = mock(com.gying.movie.service.IBaiduTransferTaskService.class);
        var client = mock(com.gying.movie.client.BaiduWebClient.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources,
                mock(IQuarkTransferTaskService.class), mock(IQuarkShareService.class), movies);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduTransferTaskService", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "baiduWebClient", client);
        var discovery = publishableDiscovery("BAIDU"); var task = new com.gying.movie.entity.BaiduTransferTask();
        task.setStatus("SUCCEEDED"); task.setPhase("SHARED"); task.setShareUrl(discovery.getShareUrl());
        when(discoveries.getById(992L)).thenReturn(discovery); when(movies.getById("movie1")).thenReturn(publishableMovie());
        when(tasks.getOne(any(), eq(false))).thenAnswer(call -> { permanentTaskQuery(call.getArgument(0)); return task; });
        when(client.validateOwnShare(discovery.getShareUrl())).thenReturn(true);
        when(resources.getOne(any())).thenAnswer(call -> { permanentResourceQuery(call.getArgument(0)); return null; });
        when(resources.getOne(any(), eq(false))).thenAnswer(call -> { permanentResourceQuery(call.getArgument(0)); return null; });
        when(resources.save(any())).thenAnswer(call -> { ((ResourceLink) call.getArgument(0)).setId(89L); return true; });
        assertEquals(1, service.publishDiscovery(992L).getPublished());
        verify(client).validateOwnShare(discovery.getShareUrl());
        var saved = org.mockito.ArgumentCaptor.forClass(ResourceLink.class); verify(resources).save(saved.capture());
        assertEquals("RESOURCE_HUB", saved.getValue().getSource());
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QUARK", "XUNLEI", "BAIDU"})
    void originalLinkDiscoveryCannotPublishOrReviveALinkEvenWithAnOldShare(String provider) {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class); var tasks = mock(IQuarkTransferTaskService.class);
        var shares = mock(IQuarkShareService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources, tasks, shares, movies);
        var original = publishableDiscovery(provider); original.setSource("QQ_BOT_ORIGINAL_LINK");
        original.setResourceLinkId(88L); original.setFailureReason("retained history");
        when(discoveries.getById(992L)).thenReturn(original);

        var result = service.publishDiscovery(992L);

        assertEquals(1, result.getFailed()); assertEquals(0, result.getPublished()); assertEquals(0, result.getUpdated());
        assertTrue(result.getErrors().get(0).contains("QQ_ORIGINAL_LINK_DISCOVERY_NOT_PUBLISHABLE"));
        assertEquals("DISCOVERED", original.getStatus()); assertEquals("retained history", original.getFailureReason());
        assertEquals(88L, original.getResourceLinkId());
        org.mockito.Mockito.verifyNoInteractions(resources, movies, tasks, shares);
        verify(discoveries, never()).updateById(any()); verify(discoveries, never()).update(any());
    }

    @Test void originalLinkDiscoveryCannotRecoverAnOldQuarkTaskBySourceHashOrSavedPath() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class); var tasks = mock(IQuarkTransferTaskService.class);
        var shares = mock(IQuarkShareService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources, tasks, shares, movies);
        var original = publishableDiscovery("QUARK"); original.setSource("QQ_BOT_ORIGINAL_LINK");
        original.setOriginalUrl("https://pan.quark.cn/s/source"); original.setOriginalUrlHash("old-source-hash"); original.setShareUrl(null);
        var oldTask = new QuarkTransferTask(); oldTask.setId(44L); oldTask.setMovieId(original.getMovieId());
        oldTask.setOriginalUrlHash(original.getOriginalUrlHash()); oldTask.setSavedPath("/deleted-old-directory");
        oldTask.setShareUrl("https://pan.quark.cn/s/deleted-old-share"); oldTask.setStatus("SUBMITTED");
        when(discoveries.getById(992L)).thenReturn(original);
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(oldTask);

        assertEquals(1, service.publishDiscovery(992L).getFailed());

        assertNull(original.getShareUrl()); assertEquals("DISCOVERED", original.getStatus());
        assertEquals("/deleted-old-directory", oldTask.getSavedPath()); assertEquals("SUBMITTED", oldTask.getStatus());
        org.mockito.Mockito.verifyNoInteractions(resources, movies, tasks, shares);
        verify(discoveries, never()).updateById(any()); verify(discoveries, never()).update(any());
    }

    @Test void pendingPublicationExcludesOriginalMarkerAndStillRejectsOneReturnedByTheStore() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var discoveries = mock(IResourceDiscoveryResultService.class); var resources = mock(IResourceLinkService.class);
        var movies = mock(IMovieMetadataService.class); var tasks = mock(IQuarkTransferTaskService.class);
        var shares = mock(IQuarkShareService.class);
        var service = new ResourceHubPublishServiceImpl(properties, discoveries, resources, tasks, shares, movies);
        var original = publishableDiscovery("QUARK"); original.setSource("QQ_BOT_ORIGINAL_LINK");
        when(discoveries.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(call -> {
            var query = (QueryWrapper<?>) call.getArgument(0); permanentDiscoveryQuery(query);
            assertTrue(query.getSqlSegment().contains("source <>"));
            assertTrue(query.getParamNameValuePairs().containsValue("QQ_BOT_ORIGINAL_LINK"));
            return java.util.List.of(original);
        });

        var result = service.publishPending(1);

        assertEquals(1, result.getFailed()); assertEquals(0, result.getPublished());
        org.mockito.Mockito.verifyNoInteractions(resources, movies, tasks, shares);
        assertEquals("DISCOVERED", original.getStatus());
        verify(discoveries, never()).updateById(any()); verify(discoveries, never()).update(any());
    }
}
