package com.gying.movie.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.ApiResponse;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.dto.ResourceHubConfigResponse;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IBaiduTransferRunnerService;
import com.gying.movie.service.IBaiduTransferTaskService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceHubWorkerService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceHubConfigService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.service.impl.GyingSourceWorkflowService;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class ResourceHubAdminControllerRetryTest {

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "FAILED"})
    void selectedFilmDiscoveryStopsBeforeTheGlobalTransferAndPublicationQueues(String outcome) {
        var movies = mock(IMovieMetadataService.class);
        var movie = movie();
        movie.setStatus("ACTIVE");
        when(movies.getById(movie.getId())).thenReturn(movie);
        var discovery = mock(IResourceDiscoveryService.class);
        var publisher = mock(IResourceHubPublishService.class);
        var config = mock(IResourceHubConfigService.class);
        var controller = controller(null, null, null, publisher, null, movies, discovery, config);
        var request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId());
        request.setRunNow(true);
        request.setDeferTransfer(true);
        var task = new ResourceHubTask();
        task.setId(81L);
        var run = new ResourceDiscoveryRunResult();
        run.setStatus(outcome);
        when(discovery.enqueue(request)).thenReturn(task);
        when(discovery.runTask(81L)).thenReturn(run);
        try {
            var started = (Map<?, ?>) controller.enqueueResourceDiscovery(request, "Bearer test").getData();
            var jobId = (String) started.get("jobId");
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(() -> {
                var result = controller.getDiscoveryPipelineJob(jobId, "Bearer test").getData();
                assertEquals(outcome, result.get("status"));
                assertEquals(Map.of("discovery", run), result.get("result"));
            });
            verifyNoInteractions(config, publisher);
        } finally {
            controller.shutdownDiscoveryPipelineExecutor();
        }
    }

    @Test
    void discoveryDoesNotUseAnAliasOrTitleWhenTheSelectedFilmHasChanged() {
        var movies = mock(IMovieMetadataService.class);
        var movie = movie();
        movie.setStatus("ACTIVE");
        when(movies.getById("old-id")).thenReturn(movie);
        var discovery = mock(IResourceDiscoveryService.class);
        var controller = controller(null, null, null, null, null, movies, discovery, null);
        var request = new ResourceDiscoveryRequest();
        request.setMovieId("old-id");
        request.setDeferTransfer(true);
        var error = assertThrows(ResponseStatusException.class,
                () -> controller.enqueueResourceDiscovery(request, "Bearer test"));
        assertEquals(409, error.getStatusCode().value());
        verifyNoInteractions(discovery);
    }

    @Test
    void resumesWaitingShareWithoutRestoringAgain() {
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        IXunleiTransferTaskService taskService = mock(IXunleiTransferTaskService.class);
        IXunleiTransferRunnerService runner = mock(IXunleiTransferRunnerService.class);
        IResourceHubPublishService publisher = mock(IResourceHubPublishService.class);
        IResourceLinkService linkService = mock(IResourceLinkService.class);

        ResourceDiscoveryResult discovery = discovery(11L);
        MovieMetadata movie = movie();
        XunleiTransferTask task = new XunleiTransferTask();
        task.setId(101L);
        task.setDiscoveryResultId(11L);
        task.setMovieId("movie-1");
        task.setStatus("WAITING_SHARE");
        task.setSavedPath("saved-folder-id");
        task.setAttempts(3);
        AtomicReference<String> statusAtRunner = new AtomicReference<>();

        when(discoveryService.getById(11L)).thenReturn(discovery, refreshedDiscovery(11L));
        when(movieService.getById("movie-1")).thenReturn(movie);
        when(taskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(taskService.getById(101L)).thenReturn(task);
        when(runner.submitOne(101L)).thenAnswer(invocation -> {
            statusAtRunner.set(task.getStatus());
            task.setShareUrl("https://pan.xunlei.com/s/owned?pwd=code");
            task.setShareUrlHash("hash");
            QuarkTransferRunResult result = new QuarkTransferRunResult();
            result.setSubmitted(1);
            return result;
        });
        ResourceHubPublishResult publishResult = new ResourceHubPublishResult();
        publishResult.setPublished(1);
        publishResult.setResourceIds(List.of(200L));
        when(publisher.publishDiscovery(11L)).thenReturn(publishResult);
        when(linkService.count(any(QueryWrapper.class))).thenReturn(0L, 1L);

        ResourceHubAdminController controller = controller(
                discoveryService, taskService, runner, publisher, linkService, movieService,
                mock(IResourceDiscoveryService.class), mock(IResourceHubConfigService.class));

        ApiResponse<Map<String, Object>> response = controller.retryShareAndPublish(11L, "Bearer test");

        assertEquals("WAITING_SHARE", statusAtRunner.get());
        assertEquals(1, response.getData().get("transferSubmitted"));
        verify(taskService).updateById(task);
    }

    @Test
    void returnsConflictAndPersistsFailureReasonWhenRetryCannotRecover() {
        IResourceDiscoveryResultService discoveryService = mock(IResourceDiscoveryResultService.class);
        IMovieMetadataService movieService = mock(IMovieMetadataService.class);
        IXunleiTransferTaskService taskService = mock(IXunleiTransferTaskService.class);
        IXunleiTransferRunnerService runner = mock(IXunleiTransferRunnerService.class);
        IResourceDiscoveryService resourceDiscoveryService = mock(IResourceDiscoveryService.class);
        IResourceHubConfigService configService = mock(IResourceHubConfigService.class);

        ResourceDiscoveryResult discovery = discovery(12L);
        MovieMetadata movie = movie();
        AtomicReference<XunleiTransferTask> taskRef = new AtomicReference<>();
        when(discoveryService.getById(12L)).thenReturn(discovery);
        when(movieService.getById("movie-1")).thenReturn(movie);
        when(taskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(null);
        when(taskService.save(any(XunleiTransferTask.class))).thenAnswer(invocation -> {
            XunleiTransferTask task = invocation.getArgument(0);
            task.setId(102L);
            taskRef.set(task);
            return true;
        });
        when(taskService.getById(anyLong())).thenAnswer(invocation -> taskRef.get());
        QuarkTransferRunResult transferResult = new QuarkTransferRunResult();
        transferResult.setFailed(1);
        transferResult.getErrors().add("source unavailable");
        when(runner.submitOne(102L)).thenReturn(transferResult);

        ResourceHubTask rediscoveryTask = new ResourceHubTask();
        rediscoveryTask.setId(77L);
        when(resourceDiscoveryService.enqueue(any())).thenReturn(rediscoveryTask);
        when(resourceDiscoveryService.runTask(77L)).thenReturn(new ResourceDiscoveryRunResult());
        when(discoveryService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(configService.getConfig()).thenReturn(new ResourceHubConfigResponse());

        ResourceHubAdminController controller = controller(
                discoveryService, taskService, runner, null, mock(IResourceLinkService.class), movieService,
                resourceDiscoveryService, configService);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller.retryShareAndPublish(12L, "Bearer test"));

        assertEquals(409, error.getStatusCode().value());
        assertEquals("source unavailable", error.getReason());
        assertEquals("source unavailable", discovery.getFailureReason());
        verify(discoveryService).updateById(discovery);
    }

    @Test
    void discoverySearchFiltersByTaskAndMovieBeforePaging() {
        try (var f = new SelectionFixture()) {
            when(f.rows.page(any(Page.class), any(QueryWrapper.class)))
                    .thenReturn(new Page<ResourceDiscoveryResult>().setRecords(List.of(f.row)));
            var page = f.controller.discoveries(null, null, 81L, "movie-1", "DISCOVERED", null,
                    null, "desc", 1, 20, "admin").getData();
            var filter = ArgumentCaptor.forClass(QueryWrapper.class);
            verify(f.rows).page(any(Page.class), filter.capture());
            String sql = filter.getValue().getSqlSegment();
            assertTrue(sql.contains("task_id =") && sql.contains("movie_id =") && sql.contains("source_ref"));
            assertTrue(filter.getValue().getParamNameValuePairs().values().containsAll(List.of(81L, "movie-1", "DISCOVERED")));
            assertEquals(List.of(f.row), page.getRecords());
            verify(f.auth).requireAdmin("admin");
        }
    }

    @Test
    void savingRequiresAnAdministratorAndOneExplicitUnambiguousSelection() {
        try (var f = new SelectionFixture()) {
            when(f.auth.requireAdmin("guest")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
            var denied = assertThrows(ResponseStatusException.class, () -> f.controller.saveSelected(11L, f.body(), "guest"));
            assertEquals(403, denied.getStatusCode().value());
            for (String malformed : List.of("{}", f.body() + "{}", f.body().replace("true", "false"),
                    f.body().replace("true", "\"true\""), f.body().replace("81", "81.2"), f.body().replace("81", "0"),
                    f.body().replace("XUNLEI", "GUANGYA"), f.body().replace("true", "true,\"extra\":1"),
                    f.body().replace("true", "false,\"confirmed\":true"))) {
                var error = assertThrows(ResponseStatusException.class, () -> f.controller.saveSelected(11L, malformed, "admin"));
                assertEquals(400, error.getStatusCode().value());
            }
            verifyNoInteractions(f.rows, f.searches, f.xRunner, f.qRunner, f.discovery, f.publisher, f.gying);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"movie", "inactive", "provider", "task", "taskType", "failed", "rerun", "unrelated",
            "qq", "readonly", "temporary", "defer", "payload", "outsideScope", "wrongSource", "ignored", "saved",
            "hasShare", "unavailable", "hash", "title", "shareDisabled", "region"})
    void rejectsStaleOrUnselectedCandidatesBeforeAnyTransfer(String reason) {
        try (var f = new SelectionFixture()) {
            switch (reason) {
                case "movie" -> f.row.setMovieId("movie-2");
                case "inactive" -> f.film.setDeletedAt(LocalDateTime.now());
                case "provider" -> f.row.setProvider("QUARK");
                case "task" -> f.row.setTaskId(82L);
                case "taskType" -> f.search.setTaskType("METADATA_SYNC");
                case "failed" -> f.search.setStatus("FAILED");
                case "rerun" -> f.row.setCreatedAt(f.search.getStartedAt().minusMinutes(1));
                case "unrelated" -> f.search.setMovieId("other");
                case "qq" -> f.search.setSource("QQ_BOT");
                case "readonly" -> f.row.setSource("QQ_BOT_ORIGINAL_LINK");
                case "temporary" -> f.row.setSourceRef("BAIDU_TEMP:fixture");
                case "defer" -> f.search.setPayload(f.search.getPayload().replace("true", "\"true\""));
                case "payload" -> f.search.setPayload(f.search.getPayload().replace("movie-1", "movie-2"));
                case "outsideScope" -> f.search.setPayload(f.search.getPayload().replace("XUNLEI", "BAIDU"));
                case "wrongSource" -> f.row.setSource("OTHER");
                case "ignored" -> f.row.setStatus("IGNORED");
                case "saved" -> f.row.setResourceLinkId(25L);
                case "hasShare" -> f.row.setShareUrl(f.share);
                case "unavailable" -> f.row.setFailureReason("invalid");
                case "hash" -> f.row.setOriginalUrlHash("wrong");
                case "title" -> f.row.setTitle("另一部电影");
                case "shareDisabled" -> f.properties.getXunlei().setShareEnabled(false);
                case "region" -> { f.selectProvider("QUARK"); f.film.setRegions(List.of("中国大陆")); }
            }
            assertEquals(409, assertThrows(ResponseStatusException.class, f::start).getStatusCode().value());
            verifyNoInteractions(f.xRunner, f.qRunner, f.baiduRunner, f.discovery, f.publisher, f.worker, f.gying);
        }
    }

    @Test
    void concurrentSaveAndReplayCannotSendTheSameVersionTwice() throws Exception {
        try (var f = new SelectionFixture()) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(f.xRunner.submitOne(101L)).thenAnswer(call -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
                return f.completeXunlei();
            });
            String job = f.start();
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertEquals(409, assertThrows(ResponseStatusException.class, f::start).getStatusCode().value());
            } finally {
                release.countDown();
            }
            f.finish(job, "SUCCEEDED");
            assertEquals(409, assertThrows(ResponseStatusException.class, f::start).getStatusCode().value());
            verify(f.xRunner).submitOne(101L);
            verify(f.publisher).publishDiscovery(eq(11L), any(ResourceDiscoveryResult.class));
            verify(f.xRunner, never()).submitPending(org.mockito.ArgumentMatchers.anyInt());
            verify(f.publisher, never()).publishPending(org.mockito.ArgumentMatchers.anyInt());
            verifyNoInteractions(f.qRunner, f.baiduRunner, f.discovery, f.worker, f.gying);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCOVERED", "FAILED"})
    void oldManualEntriesCannotStartAnotherSaveOrFallbackSearch(String status) {
        try (var f = new SelectionFixture()) {
            f.selectProvider("QUARK");
            f.row.setStatus(status);
            f.row.setSource("ADMIN_MANUAL");
            f.row.setSourceRef("19");
            f.search.setSource("ADMIN_MANUAL");
            f.search.setPayload(f.search.getPayload().replace("AUTO", "ADMIN_MANUAL"));
            var save = assertThrows(ResponseStatusException.class, f::start);
            assertEquals(HttpStatus.CONFLICT, save.getStatusCode());
            assertTrue(save.getReason().contains("影片发布流"));
            var retry = assertThrows(ResponseStatusException.class, () -> f.controller.retryShareAndPublish(11L, "admin"));
            assertEquals(save.getReason(), retry.getReason());
            var batch = f.controller.batchRetryShareAndPublish(List.of(11L), "admin").getData();
            assertEquals(1, batch.get("failed"));
            assertEquals(status, f.row.getStatus());
            verify(f.rows, never()).updateById(any(ResourceDiscoveryResult.class));
            verifyNoInteractions(f.links, f.qTasks, f.qRunner, f.discovery, f.publisher, f.gying, f.worker);
        }
    }

    @Test
    void anExternalSearchFromBeforeTheManualEntryCannotTransferTheSameShare() {
        try (var f = new SelectionFixture()) {
            f.selectProvider("QUARK");
            when(f.links.count(any(QueryWrapper.class))).thenReturn(1L);
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, f::start).getStatusCode());
            var retry = assertThrows(ResponseStatusException.class, () -> f.controller.retryShareAndPublish(11L, "admin"));
            assertTrue(retry.getReason().contains("影片发布流"));
            verifyNoInteractions(f.qTasks, f.qRunner, f.discovery, f.publisher, f.gying, f.worker);
        }
    }

    @Test
    void aQuarkVersionUsesTheIsolatedRunnerAndOnlyItsReturnedShare() {
        try (var f = new SelectionFixture()) {
            f.selectProvider("QUARK");
            var task = new AtomicReference<QuarkTransferTask>();
            when(f.qTasks.save(any(QuarkTransferTask.class))).thenAnswer(call -> {
                var created = (QuarkTransferTask) call.getArgument(0);
                created.setId(101L);
                task.set(created);
                return true;
            });
            when(f.qTasks.getById(101L)).thenAnswer(call -> task.get());
            when(f.qRunner.submitSelected(101L)).thenAnswer(call -> {
                task.get().setShareUrl(f.share);
                task.get().setShareUrlHash(ResourceHubHashUtils.sha256(f.share));
                task.get().setStatus("SUBMITTED");
                return f.confirmShare();
            });
            f.finish(f.start(), "SUCCEEDED");
            verify(f.qRunner).submitSelected(101L);
            verify(f.qRunner, never()).submitOne(any());
            verify(f.publisher).publishDiscovery(eq(11L), any(ResourceDiscoveryResult.class));
            verifyNoInteractions(f.discovery, f.xRunner, f.baiduRunner, f.worker, f.gying);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "skipped", "stale", "missing", "sameSource", "wrongShare", "wrongHost", "wrongTask"})
    void anUnconfirmedTransferNeverPublishesOrSearchesForAnotherVersion(String reason) {
        try (var f = new SelectionFixture()) {
            if ("sameSource".equals(reason)) f.share = "https://pan.xunlei.com/s/source?pwd=other";
            if ("wrongHost".equals(reason)) f.share = "https://pan.quark.cn/s/owned";
            when(f.xRunner.submitOne(101L)).thenAnswer(call -> {
                var result = f.completeXunlei();
                switch (reason) {
                    case "failed" -> result.setFailed(1);
                    case "skipped" -> result.setSkipped(1);
                    case "stale" -> f.xTask.setStatus("WAITING_SHARE");
                    case "missing" -> f.xTask.setShareUrl(null);
                    case "wrongShare" -> f.row.setShareUrl("https://pan.xunlei.com/s/other");
                    case "wrongTask" -> f.xTask.setDiscoveryResultId(12L);
                }
                return result;
            });
            f.finish(f.start(), "FAILED");
            verifyNoInteractions(f.discovery, f.publisher, f.worker, f.gying);
        }
    }

    @Test
    void anOlderPermanentBaiduTaskCannotBeSubmittedOnBehalfOfANewSelection() {
        try (var f = new SelectionFixture()) {
            f.selectProvider("BAIDU");
            var task = new BaiduTransferTask();
            task.setId(102L); task.setMovieId(f.row.getMovieId()); task.setDiscoveryResultId(88L);
            task.setOriginalUrl(f.row.getOriginalUrl()); task.setOriginalUrlHash(f.row.getOriginalUrlHash());
            task.setStatus("PENDING"); task.setPhase("NEW"); task.setAttempts(0);
            when(f.discovery.ensureTransferTask(11L)).thenReturn(true);
            when(f.baiduTasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
            f.finish(f.start(), "FAILED");
            verifyNoInteractions(f.baiduRunner, f.publisher, f.gying);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "wrongMovie", "wrongSource", "wrongLink", "missingRow"})
    void successRequiresTheExactSavedResourceAndTheConfirmedOwnShare(String outcome) {
        try (var f = new SelectionFixture()) {
            when(f.xRunner.submitOne(101L)).thenAnswer(call -> f.completeXunlei());
            f.afterPublish = () -> {
                switch (outcome) {
                    case "failed" -> f.published.setFailed(1);
                    case "wrongMovie" -> f.link.setMovieId("other");
                    case "wrongSource" -> f.link.setSource("ADMIN_MANUAL");
                    case "wrongLink" -> f.link.setUrl("https://pan.xunlei.com/s/another");
                    case "missingRow" -> f.row.setResourceLinkId(null);
                }
            };
            f.finish(f.start(), "FAILED");
            verify(f.publisher).publishDiscovery(eq(11L), any(ResourceDiscoveryResult.class));
            verifyNoInteractions(f.discovery, f.worker, f.gying);
        }
    }

    private static final class SelectionFixture implements AutoCloseable {
        final AuthHelper auth = mock(AuthHelper.class);
        final ResourceHubProperties properties = workflowProperties();
        final IResourceHubTaskService searches = mock(IResourceHubTaskService.class);
        final IResourceDiscoveryResultService rows = mock(IResourceDiscoveryResultService.class);
        final IResourceDiscoveryService discovery = mock(IResourceDiscoveryService.class);
        final IResourceHubWorkerService worker = mock(IResourceHubWorkerService.class);
        final IResourceHubPublishService publisher = mock(IResourceHubPublishService.class);
        final IResourceLinkService links = mock(IResourceLinkService.class);
        final IMovieMetadataService movies = mock(IMovieMetadataService.class);
        final IXunleiTransferTaskService xTasks = mock(IXunleiTransferTaskService.class);
        final IXunleiTransferRunnerService xRunner = mock(IXunleiTransferRunnerService.class);
        final IQuarkTransferTaskService qTasks = mock(IQuarkTransferTaskService.class);
        final IQuarkTransferRunnerService qRunner = mock(IQuarkTransferRunnerService.class);
        final IBaiduTransferTaskService baiduTasks = mock(IBaiduTransferTaskService.class);
        final IBaiduTransferRunnerService baiduRunner = mock(IBaiduTransferRunnerService.class);
        final GyingSourceWorkflowService gying = mock(GyingSourceWorkflowService.class);
        final ResourceHubAdminController controller = new ResourceHubAdminController(
                auth, properties, searches, rows, qTasks, xTasks, null, discovery, qRunner, xRunner, publisher,
                worker, mock(IResourceHubConfigService.class), links, null, null, movies, null, null, null, gying);
        final ResourceDiscoveryResult row = discovery(11L);
        final MovieMetadata film = movie();
        final ResourceHubTask search = new ResourceHubTask();
        final ResourceHubPublishResult published = new ResourceHubPublishResult();
        final ResourceLink link = new ResourceLink();
        XunleiTransferTask xTask;
        String provider;
        String share;
        Runnable afterPublish = () -> {};

        SelectionFixture() {
            properties.getXunlei().setShareEnabled(true);
            properties.getBaidu().setEnabled(true);
            properties.getBaidu().setShareEnabled(true);
            properties.getBaidu().setVideoEnabled(true);
            properties.getBaidu().setDiscoveryEnabled(true);
            ReflectionTestUtils.setField(controller, "baiduTransferRunnerService", baiduRunner);
            ReflectionTestUtils.setField(controller, "baiduTransferTaskService", baiduTasks);
            film.setStatus("ACTIVE");
            search.setId(81L); search.setSource("AUTO"); search.setTaskType("RESOURCE_DISCOVERY");
            search.setMovieId(film.getId()); search.setStatus("SUCCEEDED");
            search.setFinishedAt(LocalDateTime.now()); search.setStartedAt(search.getFinishedAt().minusSeconds(5));
            row.setTaskId(search.getId()); row.setCreatedAt(search.getFinishedAt().minusSeconds(1));
            row.setSource("GYING"); row.setResourceType("DISK");
            selectProvider("XUNLEI");
            when(auth.requireAdmin("admin")).thenReturn(new AuthUser(1L, "test", "ADMIN"));
            when(searches.getById(81L)).thenReturn(search);
            when(rows.getById(11L)).thenReturn(row);
            when(movies.getById(film.getId())).thenReturn(film);
            when(xTasks.save(any(XunleiTransferTask.class))).thenAnswer(call -> {
                xTask = call.getArgument(0);
                xTask.setId(101L);
                return true;
            });
            when(xTasks.getById(101L)).thenAnswer(call -> xTask);
            when(links.getById(200L)).thenReturn(link);
            when(publisher.publishDiscovery(eq(11L), any(ResourceDiscoveryResult.class))).thenAnswer(call -> {
                link.setId(200L); link.setMovieId(film.getId()); link.setProvider(provider);
                link.setType("DISK"); link.setStatus("ACTIVE"); link.setLinkStatus("NORMAL");
                link.setUrl(row.getShareUrl()); link.setUrlHash(row.getShareUrlHash());
                link.setSource("RESOURCE_HUB"); link.setSourceUrl(row.getOriginalUrl());
                link.setAutoCollected(true); link.setAuditStatus(1); link.setValidatedAt(LocalDateTime.now());
                row.setResourceLinkId(link.getId()); row.setStatus("SAVED");
                published.setDiscoveryResultId(row.getId()); published.setPublished(1);
                published.setResourceIds(List.of(link.getId()));
                afterPublish.run();
                return published;
            });
        }

        void selectProvider(String drive) {
            provider = drive;
            String prefix = switch (drive) {
                case "QUARK" -> "https://pan.quark.cn/s/";
                case "BAIDU" -> "https://pan.baidu.com/s/1";
                default -> "https://pan.xunlei.com/s/";
            };
            share = prefix + "owned";
            row.setProvider(drive);
            row.setOriginalUrl(prefix + "source");
            row.setOriginalUrlHash(ResourceHubHashUtils.sha256(row.getOriginalUrl()));
            search.setPayload("""
                    {"movieId":"movie-1","source":"AUTO","deferTransfer":true,"providers":["%s"]}
                    """.formatted(drive));
        }

        String body() {
            return """
                    {"movieId":"movie-1","taskId":81,"provider":"%s","confirmed":true}
                    """.formatted(provider);
        }

        String start() {
            var job = controller.saveSelected(11L, body(), "admin").getData();
            assertEquals(81L, job.get("taskId"));
            return (String) job.get("jobId");
        }

        void finish(String id, String status) {
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
                var job = controller.getDiscoveryPipelineJob(id, "admin").getData();
                assertEquals(status, job.get("status"), () -> String.valueOf(job.get("errors")));
                var result = (Map<?, ?>) job.get("result");
                assertEquals(11L, result.get("discoveryResultId"));
                if ("SUCCEEDED".equals(status)) {
                    assertEquals(published, result.get("published"));
                } else {
                    assertTrue(!((List<?>) job.get("errors")).isEmpty());
                    assertTrue(!result.containsKey("published"));
                }
            });
        }

        QuarkTransferRunResult completeXunlei() {
            xTask.setStatus("SUCCEEDED");
            xTask.setShareUrl(share);
            xTask.setShareUrlHash(ResourceHubHashUtils.sha256(share));
            return confirmShare();
        }

        QuarkTransferRunResult confirmShare() {
            row.setShareUrl(share);
            row.setShareUrlHash(ResourceHubHashUtils.sha256(share));
            var result = new QuarkTransferRunResult();
            result.setTaskId(101L);
            result.setSubmitted(1);
            return result;
        }

        @Override
        public void close() {
            controller.shutdownDiscoveryPipelineExecutor();
        }
    }

    private static ResourceHubAdminController controller(
            IResourceDiscoveryResultService discoveryService,
            IXunleiTransferTaskService taskService,
            IXunleiTransferRunnerService runner,
            IResourceHubPublishService publisher,
            IResourceLinkService linkService,
            IMovieMetadataService movieService,
            IResourceDiscoveryService resourceDiscoveryService,
            IResourceHubConfigService configService) {
        return new ResourceHubAdminController(
                mock(AuthHelper.class),
                workflowProperties(),
                null,
                discoveryService,
                null,
                taskService,
                null,
                resourceDiscoveryService,
                null,
                runner,
                publisher,
                null,
                configService,
                linkService,
                null,
                null,
                movieService,
                null,
                null,
                null,
                null);
    }

    private static ResourceHubProperties workflowProperties() {
        var properties = new ResourceHubProperties(); properties.setEnabled(true); properties.getXunlei().setEnabled(true); return properties;
    }

    private static ResourceDiscoveryResult discovery(Long id) {
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setId(id);
        discovery.setMovieId("movie-1");
        discovery.setProvider("XUNLEI");
        discovery.setStatus("DISCOVERED");
        discovery.setTitle("测试影片");
        discovery.setOriginalUrl("https://pan.xunlei.com/s/source?pwd=abcd");
        return discovery;
    }

    private static ResourceDiscoveryResult refreshedDiscovery(Long id) {
        ResourceDiscoveryResult discovery = discovery(id);
        discovery.setResourceLinkId(200L);
        return discovery;
    }

    private static MovieMetadata movie() {
        MovieMetadata movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId("movie-1");
        movie.setTitleCn("测试影片");
        movie.setCategory("movie");
        return movie;
    }
}