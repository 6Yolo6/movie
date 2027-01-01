package com.gying.movie.controller;

import static com.gying.movie.service.impl.ResourceDiscoveryServiceImpl.MANUAL_SOURCE;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.QqChannelPublisherClient;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.ApiResponse;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceHubConfigRequest;
import com.gying.movie.dto.MetadataCrawlRange;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.JsonParser;
import com.gying.movie.dto.ResourceHubConfigResponse;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.dto.ResourceHubMetadataSyncRequest;
import com.gying.movie.dto.ResourceHubWorkerResult;
import com.gying.movie.dto.TmdbSyncResult;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.entity.QqChannelPostLog;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.entity.UserFavorite;
import com.gying.movie.entity.Comment;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.service.IResourceHubConfigService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceHubWorkerService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IQqAutomationConfigService;
import com.gying.movie.service.IQqChannelPostLogService;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IUserFavoriteService;
import com.gying.movie.service.ICommentService;
import com.gying.movie.service.ITmdbMetadataSyncService;
import com.gying.movie.service.impl.GyingSourceWorkflowService;
import com.gying.movie.service.impl.ResourceDiscoveryServiceImpl;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.SeasonSearchUtils;
import com.gying.movie.utils.ShareCodeUtils;
import com.gying.movie.utils.ResourceTitleMatcher;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/resource-hub")
public class ResourceHubAdminController {
    private static final Logger log = LoggerFactory.getLogger(ResourceHubAdminController.class);
    private static final int MISSING_RESOURCE_BATCH_LIMIT = 20;
    private static final ObjectMapper PAUSE_REQUEST_MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final AuthHelper authHelper;
    private final ResourceHubProperties resourceHubProperties;
    private final IResourceHubTaskService taskService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IXunleiTransferTaskService xunleiTransferTaskService;
    private final ITmdbMetadataSyncService tmdbMetadataSyncService;
    private final IResourceDiscoveryService resourceDiscoveryService;
    private final IQuarkTransferRunnerService quarkTransferRunnerService;
    private final IXunleiTransferRunnerService xunleiTransferRunnerService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.gying.movie.service.IBaiduTransferRunnerService baiduTransferRunnerService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.gying.movie.service.IBaiduTransferTaskService baiduTransferTaskService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.gying.movie.service.impl.P2pArchiveTaskService p2pArchiveTaskService;
    private final IResourceHubPublishService resourceHubPublishService;
    private final IResourceHubWorkerService resourceHubWorkerService;
    private final IResourceHubConfigService resourceHubConfigService;
    private final IResourceLinkService resourceLinkService;
    private final IQqAutomationConfigService qqAutomationConfigService;
    private final IQqChannelPostLogService qqChannelPostLogService;
    private final IMovieMetadataService movieService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.gying.movie.service.impl.MovieDuplicateScannerService duplicateScannerService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.gying.movie.service.impl.MovieDuplicateMergeService duplicateMergeService;
    private final IUserFavoriteService favoriteService;
    private final ICommentService commentService;
    private final QqChannelPublisherClient qqChannelPublisherClient;
    private final GyingSourceWorkflowService gyingSourceWorkflowService;
    private final ExecutorService discoveryPipelineExecutor = createDiscoveryPipelineExecutor();
    private final Map<String, DiscoveryPipelineJob> discoveryPipelineJobs = new ConcurrentHashMap<>();
    private final Set<String> savingSelectedMovies = ConcurrentHashMap.newKeySet();

    private static ExecutorService createDiscoveryPipelineExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "resource-discovery-pipeline");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public ResourceHubAdminController(
            AuthHelper authHelper,
            ResourceHubProperties resourceHubProperties,
            IResourceHubTaskService taskService,
            IResourceDiscoveryResultService discoveryResultService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            ITmdbMetadataSyncService tmdbMetadataSyncService,
            IResourceDiscoveryService resourceDiscoveryService,
            IQuarkTransferRunnerService quarkTransferRunnerService,
            IXunleiTransferRunnerService xunleiTransferRunnerService,
            IResourceHubPublishService resourceHubPublishService,
            IResourceHubWorkerService resourceHubWorkerService,
            IResourceHubConfigService resourceHubConfigService,
            IResourceLinkService resourceLinkService,
            IQqAutomationConfigService qqAutomationConfigService,
            IQqChannelPostLogService qqChannelPostLogService,
            IMovieMetadataService movieService,
            IUserFavoriteService favoriteService,
            ICommentService commentService,
            QqChannelPublisherClient qqChannelPublisherClient,
            GyingSourceWorkflowService gyingSourceWorkflowService) {
        this.authHelper = authHelper;
        this.resourceHubProperties = resourceHubProperties;
        this.taskService = taskService;
        this.discoveryResultService = discoveryResultService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.xunleiTransferTaskService = xunleiTransferTaskService;
        this.tmdbMetadataSyncService = tmdbMetadataSyncService;
        this.resourceDiscoveryService = resourceDiscoveryService;
        this.quarkTransferRunnerService = quarkTransferRunnerService;
        this.xunleiTransferRunnerService = xunleiTransferRunnerService;
        this.resourceHubPublishService = resourceHubPublishService;
        this.resourceHubWorkerService = resourceHubWorkerService;
        this.resourceHubConfigService = resourceHubConfigService;
        this.resourceLinkService = resourceLinkService;
        this.qqAutomationConfigService = qqAutomationConfigService;
        this.qqChannelPostLogService = qqChannelPostLogService;
        this.movieService = movieService;
        this.favoriteService = favoriteService;
        this.commentService = commentService;
        this.qqChannelPublisherClient = qqChannelPublisherClient;
        this.gyingSourceWorkflowService = gyingSourceWorkflowService;
    }

    @PreDestroy
    public void shutdownDiscoveryPipelineExecutor() {
        discoveryPipelineExecutor.shutdownNow();
    }

    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview(
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        ResourceHubConfigResponse config = resourceHubConfigService.getConfig();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", config.isEnabled());
        result.put("autoApprove", config.isAutoApprove());
        result.put("tmdbConfigured", config.isTmdbConfigured());
        result.put("pansouBaseUrl", nullToEmpty(resourceHubProperties.getPansou().getBaseUrl()));
        result.put("pansouApiBaseUrl", nullToEmpty(resourceHubProperties.getPansou().getApiBaseUrl()));
        result.put("pansouApiConfigured", hasText(resourceHubProperties.getPansou().getApiKey()));
        result.put("quarkBaseUrl", nullToEmpty(resourceHubProperties.getQuark().getBaseUrl()));
        result.put("xunleiEnabled", resourceHubProperties.getXunlei().isEnabled());
        result.put("xunleiConfigured", resourceHubProperties.getXunlei().isEnabled()
                && hasText(resourceHubProperties.getXunlei().getAuthorization())
                && hasText(resourceHubProperties.getXunlei().getCaptchaToken()));
        result.put("config", config);
        result.put("worker", workerStatusMap(config));
        result.put("taskStatusCounts", taskService.countByStatus());
        result.put("discoveredCount", discoveryResultService.count(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .eq("status", "DISCOVERED")));
        result.put("savedDiscoveryCount", discoveryResultService.count(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .eq("status", "DISCOVERED")
                .isNotNull("share_url")
                .isNull("resource_link_id")));
        result.put("pendingQuarkTransfers", quarkTransferTaskService.count(new QueryWrapper<QuarkTransferTask>()
                .eq("status", "PENDING")));
        result.put("collectionStats", collectionStats());
        return ApiResponse.ok(result);
    }

    @GetMapping("/config")
    public ApiResponse<ResourceHubConfigResponse> config(
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceHubConfigService.getConfig());
    }

    @PutMapping("/config")
    public ApiResponse<ResourceHubConfigResponse> updateConfig(
            @RequestBody(required = false) ResourceHubConfigRequest request,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceHubConfigService.updateConfig(request));
    }

    @PutMapping("/gying/sources/{source}/pause")
    public ApiResponse<Map<String, Object>> pauseGyingSource(
            @PathVariable String source,
            @RequestBody(required = false) String body,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        if (source == null || !MetadataCrawlRange.sources("GYING").contains(source)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid GYING catalog source");
        }
        JsonNode request;
        try {
            if (body == null) throw new IllegalArgumentException();
            request = PAUSE_REQUEST_MAPPER.readTree(body);
            if (request == null || !request.isObject() || request.size() != 1
                    || !request.path("paused").isBoolean()) throw new IllegalArgumentException();
        } catch (Exception invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected only a boolean paused field");
        }
        boolean paused = request.path("paused").asBoolean();
        resourceHubConfigService.setGyingSourcePaused(source, paused);
        return ApiResponse.ok(Map.of("source", source, "paused", paused));
    }

    @GetMapping("/worker/status")
    public ApiResponse<Map<String, Object>> workerStatus(
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(workerStatusMap());
    }

    @PostMapping("/worker/run-once")
    public ApiResponse<ResourceHubWorkerResult> runWorkerOnce(
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceHubWorkerService.runOnce(force));
    }

    @GetMapping("/tasks")
    public ApiResponse<Page<ResourceHubTask>> tasks(
            @RequestParam(required = false) Long taskId,
            @RequestParam(required = false) String movieId,
            @RequestParam(required = false) String taskType,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        QueryWrapper<ResourceHubTask> query = new QueryWrapper<>();
        if (taskId != null) query.eq("id", taskId);
        if (hasText(movieId)) query.eq("movie_id", movieId.trim());
        if (hasText(taskType)) {
            query.eq("task_type", taskType.trim().toUpperCase());
        }
        if (hasText(status)) {
            query.eq("status", status.trim().toUpperCase());
        }
        query.orderByDesc("priority").orderByAsc("scheduled_at").orderByDesc("created_at");
        Page<ResourceHubTask> result = taskService.page(
                new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 100)),
                query);
        // Task details include source links, extraction codes and short-lived URLs.
        for (ResourceHubTask task : result.getRecords()) {
            if ("QQ_MATERIAL_TRANSFER".equals(task.getTaskType())) task.setPayload(null);
        }
        return ApiResponse.ok(result);
    }

    @PostMapping("/tmdb/metadata-sync")
    public ApiResponse<Object> enqueueTmdbMetadataSync(
            @RequestBody(required = false) ResourceHubMetadataSyncRequest request,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        ResourceHubTask task = tmdbMetadataSyncService.enqueue(request);
        if (request != null && Boolean.TRUE.equals(request.getRunNow())) {
            TmdbSyncResult result = tmdbMetadataSyncService.runTask(task.getId());
            if ("FAILED".equalsIgnoreCase(result.getStatus())) {
                throw new IllegalStateException(result.getErrors().isEmpty()
                        ? "TMDB metadata sync failed"
                        : result.getErrors().get(0));
            }
            return ApiResponse.ok(result);
        }
        return ApiResponse.ok(task);
    }

    @PostMapping("/tmdb/metadata-sync/{taskId}/run")
    public ApiResponse<TmdbSyncResult> runTmdbMetadataSync(
            @PathVariable Long taskId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(tmdbMetadataSyncService.runTask(taskId));
    }

    @PostMapping("/discover")
    public ApiResponse<Object> enqueueResourceDiscovery(
            @RequestBody ResourceDiscoveryRequest request,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        boolean discoveryOnly = request != null && Boolean.TRUE.equals(request.getDeferTransfer());
        if (discoveryOnly && request.getMovieId() != null) {
            // An explicit film from the publishing flow must not fall back to a similarly named title.
            requireSelectedMovie(request.getMovieId().trim());
        }
        ResourceHubTask task = resourceDiscoveryService.enqueue(request);
        if (request != null && Boolean.TRUE.equals(request.getRunNow())) {
            DiscoveryPipelineJob job = new DiscoveryPipelineJob(UUID.randomUUID().toString(), task.getId());
            discoveryPipelineJobs.put(job.jobId, job);
            trimDiscoveryPipelineJobs();
            discoveryPipelineExecutor.submit(() -> runDiscoveryPipelineJob(job, discoveryOnly));
            return ApiResponse.ok(job.toResponse());
        }
        return ApiResponse.ok(task);
    }

    @GetMapping("/discover/jobs/{jobId}")
    public ApiResponse<Map<String, Object>> getDiscoveryPipelineJob(
            @PathVariable String jobId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        DiscoveryPipelineJob job = discoveryPipelineJobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Discovery pipeline job not found");
        }
        return ApiResponse.ok(job.toResponse());
    }

    @PostMapping("/discover/{taskId}/run")
    public ApiResponse<ResourceDiscoveryRunResult> runResourceDiscovery(
            @PathVariable Long taskId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceDiscoveryService.runTask(taskId));
    }

    @GetMapping("/links/{id}/review")
    public ApiResponse<ResourceLink> reviewLink(@PathVariable Long id,
            @RequestParam(required = false) String movieId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        var query = new QueryWrapper<ResourceLink>()
                .select("id", "movie_id", "name", "link_status", "last_check_error")
                .eq("id", id).isNull("deleted_at");
        if (hasText(movieId)) query.eq("movie_id", movieId.trim());
        return ApiResponse.ok(resourceLinkService.getOne(query));
    }

    public ApiResponse<Page<ResourceDiscoveryResult>> discoveries(Long discoveryId, Long resourceLinkId,
            String movieId, String status, String source, String keyword, String sortOrder, int page, int size, String token) {
        return discoveries(discoveryId, resourceLinkId, null, movieId, status, source, keyword, sortOrder, page, size, token);
    }

    @GetMapping("/discoveries")
    public ApiResponse<Page<ResourceDiscoveryResult>> discoveries(
            @RequestParam(required = false) Long discoveryId,
            @RequestParam(required = false) Long resourceLinkId,
            @RequestParam(required = false) Long taskId,
            @RequestParam(required = false) String movieId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "desc") String sortOrder,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        QueryWrapper<ResourceDiscoveryResult> query = new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX));
        if (discoveryId != null) query.eq("id", discoveryId);
        if (resourceLinkId != null) query.eq("resource_link_id", resourceLinkId);
        if (taskId != null) query.eq("task_id", taskId);
        if (hasText(movieId)) query.eq("movie_id", movieId.trim());
        if (hasText(status)) {
            query.eq("status", status.trim().toUpperCase());
        }
        if (hasText(source)) {
            query.eq("source", source.trim().toUpperCase());
        }
        if (hasText(keyword)) {
            String text = keyword.trim();
            query.and(w -> w.like("title", text)
                    .or().like("movie_id", text)
                    .or().like("original_url", text)
                    .or().like("share_url", text));
        }
        query.orderBy(true, "asc".equalsIgnoreCase(sortOrder), "created_at", "id");
        Page<ResourceDiscoveryResult> result = discoveryResultService.page(
                new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 100)),
                query);
        result.setRecords(result.getRecords().stream()
                .filter(discovery -> !BaiduTemporaryScope.isTemporaryDiscovery(discovery)).toList());
        return ApiResponse.ok(result);
    }

    @PostMapping("/discoveries/publish")
    public ApiResponse<ResourceHubPublishResult> publishDiscoveries(
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceHubPublishService.publishPending(limit));
    }

    @PostMapping("/discoveries/{discoveryResultId}/publish")
    public ApiResponse<ResourceHubPublishResult> publishDiscovery(
            @PathVariable Long discoveryResultId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        return ApiResponse.ok(resourceHubPublishService.publishDiscovery(discoveryResultId));
    }

    @PostMapping("/discoveries/{discoveryResultId}/save-selected")
    public ApiResponse<Map<String, Object>> saveSelected(
            @PathVariable Long discoveryResultId,
            @RequestBody(required = false) String body,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        SelectedDiscovery selection = parseSelection(discoveryResultId, body);
        if (!savingSelectedMovies.add(selection.movieId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该影片正在保存，请等待结果");
        }
        DiscoveryPipelineJob job = new DiscoveryPipelineJob(UUID.randomUUID().toString(), selection.taskId());
        try {
            ResourceDiscoveryResult row = unsavedSelection(selection);
            String originalUrl = row.getOriginalUrl();
            job.result.put("discoveryResultId", selection.id());
            discoveryPipelineJobs.put(job.jobId, job);
            trimDiscoveryPipelineJobs();
            discoveryPipelineExecutor.execute(() -> runSelectedSave(job, selection, originalUrl));
        } catch (RuntimeException failure) {
            discoveryPipelineJobs.remove(job.jobId);
            savingSelectedMovies.remove(selection.movieId());
            throw failure;
        }
        return ApiResponse.ok(job.toResponse());
    }

    @PostMapping("/discoveries/{discoveryResultId}/retry-share-publish")
    public ApiResponse<Map<String, Object>> retryShareAndPublish(
            @PathVariable Long discoveryResultId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(retryShareAndPublishOne(discoveryResultId));
    }

    @PostMapping("/discoveries/batch/retry-share-publish")
    public ApiResponse<Map<String, Object>> batchRetryShareAndPublish(
            @RequestBody(required = false) List<Long> discoveryResultIds,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(runDiscoveryBatch(discoveryResultIds, this::retryShareAndPublishOne));
    }

    @PostMapping("/discoveries/retry-discovered")
    public ApiResponse<Map<String, Object>> retryDiscoveredTransfers(
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(resourceHubWorkerService.retryDiscoveredTransfers(true));
    }

    @PostMapping("/discoveries/reconcile")
    public ApiResponse<Map<String, Object>> reconcileDiscoveries(
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestParam(defaultValue = "2000") int limit,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(reconcileDiscoveryStates(dryRun, limit));
    }

    @PostMapping("/discoveries/batch/publish")
    public ApiResponse<Map<String, Object>> batchPublishDiscoveries(
            @RequestBody(required = false) List<Long> discoveryResultIds,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(runDiscoveryBatch(discoveryResultIds, id -> {
            ResourceHubPublishResult published = resourceHubPublishService.publishDiscovery(id);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("discoveryResultId", id);
            item.put("published", published.getPublished());
            item.put("updated", published.getUpdated());
            item.put("failed", published.getFailed());
            item.put("errors", published.getErrors());
            return item;
        }));
    }

    @PostMapping("/discoveries/{discoveryResultId}/qq-channel-post")
    public ApiResponse<Map<String, Object>> queueDiscoveryForQqChannel(
            @PathVariable Long discoveryResultId,
            @RequestParam(defaultValue = "true") boolean runNow,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(queueDiscoveryForQqChannel(discoveryResultId, runNow));
    }

    @PostMapping("/discoveries/batch/qq-channel-post")
    public ApiResponse<Map<String, Object>> batchPostDiscoveriesToQqChannel(
            @RequestBody(required = false) List<Long> discoveryResultIds,
            @RequestParam(defaultValue = "true") boolean runNow,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(runDiscoveryBatch(
                discoveryResultIds,
                id -> {
                    Map<String, Object> item = queueDiscoveryForQqChannel(id, runNow);
                    if (runNow && !Boolean.TRUE.equals(item.get("immediate"))) {
                        Object error = item.get("error");
                        throw new IllegalStateException(error == null
                                ? "QQ channel post was queued but not posted immediately"
                                : String.valueOf(error));
                    }
                    return item;
                }));
    }

    private Map<String, Object> queueDiscoveryForQqChannel(Long discoveryResultId, boolean runNow) {
        ResourceDiscoveryResult discovery = requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        if (discovery == null) {
            throw new IllegalArgumentException("Discovery result not found");
        }
        if (discovery.getResourceLinkId() == null) {
            resourceHubPublishService.publishDiscovery(discoveryResultId);
            discovery = requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        }
        if (discovery == null || discovery.getResourceLinkId() == null) {
            throw new IllegalStateException("Discovery result has not produced a publishable resource link");
        }
        ResourceLink resource = permanentResource(resourceLinkService.getById(discovery.getResourceLinkId()));
        if (resource == null || !"ACTIVE".equalsIgnoreCase(resource.getStatus())) {
            throw new IllegalStateException("Resource link is not active");
        }
        MovieMetadata movie = movieService.getById(resource.getMovieId());
        if (movie == null) {
            throw new IllegalStateException("Movie not found: " + resource.getMovieId());
        }
        if (!ResourceTitleMatcher.isRelevant(movie, resource.getName(), null)) {
            throw new IllegalStateException("Resource title does not match movie title");
        }
        String channelType = resolveChannelType(movie);
        String channelId = resolveChannelId(channelType);
        QqChannelPostLog log = qqChannelPostLogService.getOne(new QueryWrapper<QqChannelPostLog>()
                .eq("resource_link_id", resource.getId())
                .last("LIMIT 1"), false);
        LocalDateTime now = LocalDateTime.now();
        if (log == null) {
            log = new QqChannelPostLog();
            log.setResourceLinkId(resource.getId());
            log.setCreatedAt(now);
        }
        log.setMovieId(resource.getMovieId());
        log.setTitle(firstText(movie.getTitleCn(), movie.getTitleEn(), resource.getName(), movie.getId()));
        log.setLinkUrl(resource.getUrl());
        log.setChannelType(channelType);
        log.setChannelId(channelId);
        log.setStatus("PENDING");
        log.setErrorMessage(null);
        log.setPostedAt(null);
        if (log.getId() == null) {
            qqChannelPostLogService.save(log);
        } else {
            qqChannelPostLogService.updateById(log);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("postLogId", log.getId());
        result.put("resourceLinkId", resource.getId());
        result.put("status", log.getStatus());
        result.put("immediate", false);
        if (runNow) {
            try {
                result.put("publisher", qqChannelPublisherClient.publish(log.getId()));
                QqChannelPostLog refreshed = qqChannelPostLogService.getById(log.getId());
                result.put("status", refreshed == null ? log.getStatus() : refreshed.getStatus());
                result.put("immediate", refreshed != null && "POSTED".equalsIgnoreCase(refreshed.getStatus()));
                result.put("error", refreshed == null ? null : refreshed.getErrorMessage());
            } catch (Exception error) {
                result.put("error", safeText(error.getMessage()));
            }
        }
        return result;
    }

    @PostMapping("/transfers/run")
    public ApiResponse<QuarkTransferRunResult> runCloudDriveTransfers(
            @RequestBody(required = false) String body,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        JsonNode request;
        try {
            request = body == null ? null : PAUSE_REQUEST_MAPPER.readTree(body);
            if (request == null || !request.isObject() || !request.path("provider").isTextual()
                    || request.size() > 2 || (request.size() == 2 && !request.has("limit"))
                    || (request.has("limit") && !request.path("limit").isInt())) {
                throw new IllegalArgumentException();
            }
        } catch (Exception invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "须指定网盘 provider 和可选的整数 limit");
        }
        var provider = com.gying.movie.config.CloudDriveProvider.from(request.path("provider").textValue());
        if (provider == null || !provider.isSupported()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该网盘尚未接入转存工作流");
        }
        if (request.has("limit") && (request.path("limit").intValue() < 1 || request.path("limit").intValue() > 20)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每批转存数量须为 1–20");
        }
        resourceHubConfigService.reload();
        if (!resourceHubProperties.isEnabled() || !resourceHubProperties.isDriveTransferEnabled(provider.name())
                || !resourceHubProperties.isDriveFileCollectionEnabled(provider.name())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "资源中心或该网盘转存已关闭");
        }
        int limit = request.has("limit") ? request.path("limit").intValue() : switch (provider) {
            case QUARK -> resourceHubProperties.getWorker().getQuarkLimit();
            case XUNLEI -> resourceHubProperties.getWorker().getXunleiLimit();
            case BAIDU -> resourceHubProperties.getWorker().getBaiduLimit();
        };
        if (limit < 1 || limit > 20) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每批转存数量须为 1–20");
        }
        var result = new QuarkTransferRunResult();
        if (resourceHubProperties.isDriveShareTransferEnabled(provider.name())) {
            var transfers = switch (provider) {
                case QUARK -> quarkTransferRunnerService.submitPending(limit);
                case XUNLEI -> xunleiTransferRunnerService.submitPending(limit);
                case BAIDU -> {
                    if (baiduTransferRunnerService == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "百度转存服务未就绪");
                    yield baiduTransferRunnerService.submitPending(limit);
                }
            };
            result.setSubmitted(transfers.getSubmitted()); result.setFailed(transfers.getFailed()); result.setSkipped(transfers.getSkipped());
            result.getErrors().addAll(transfers.getErrors());
        }
        int remaining = limit - result.getSubmitted() - result.getFailed() - result.getSkipped();
        if (remaining > 0 && resourceHubProperties.isDriveTorrentEnabled(provider.name()) && p2pArchiveTaskService != null) {
            var archives = p2pArchiveTaskService.submitPending(provider.name(), remaining);
            result.setSubmitted(result.getSubmitted() + archives.getSubmitted());
            result.setFailed(result.getFailed() + archives.getFailed()); result.setSkipped(result.getSkipped() + archives.getSkipped());
            for (String error : archives.getErrors()) if (result.getErrors().size() < 10) result.getErrors().add(error);
        }
        return ApiResponse.ok(result);
    }

    @GetMapping("/baidu/transfers")
    public ApiResponse<Page<com.gying.movie.entity.BaiduTransferTask>> baiduTransfers(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        if (baiduTransferTaskService == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var result = baiduTransferTaskService.page(new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 100)),
                new QueryWrapper<com.gying.movie.entity.BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT).orderByDesc("updated_at", "id"));
        result.setRecords(result.getRecords().stream().filter(BaiduTemporaryScope::isPermanent).toList());
        // The task payload contains source provenance, not account sessions. Leases are internal.
        result.getRecords().forEach(task -> { task.setLeaseOwner(null); task.setResponsePayload(null); task.setRequestPayload(null); });
        return ApiResponse.ok(result);
    }

    @PostMapping("/baidu/transfers/{taskId}/submit")
    public ApiResponse<QuarkTransferRunResult> submitBaiduTransfer(@PathVariable Long taskId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        if (baiduTransferRunnerService == null || baiduTransferTaskService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        var task = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>()
                .eq("scope_key", BaiduTemporaryScope.PERMANENT).eq("id", taskId), false);
        if (!BaiduTemporaryScope.isPermanent(task)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "BAIDU_TEMPORARY_TASK_REQUIRES_DEDICATED_RECOVERY");
        }
        resourceHubConfigService.reload();
        return ApiResponse.ok(baiduTransferRunnerService.submitOne(taskId));
    }

    @PostMapping("/quark/transfers/submit")
    public ApiResponse<QuarkTransferRunResult> submitPendingQuarkTransfers(
            @RequestParam(defaultValue = "5") int limit,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(quarkTransferRunnerService.submitPending(limit));
    }

    @PostMapping("/quark/transfers/{taskId}/submit")
    public ApiResponse<QuarkTransferRunResult> submitQuarkTransfer(
            @PathVariable Long taskId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(quarkTransferRunnerService.submitOne(taskId));
    }

    @GetMapping("/missing-resources")
    public ApiResponse<Map<String, Object>> missingResources(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "desc") String sortOrder,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        QueryWrapper<MovieMetadata> query = new QueryWrapper<MovieMetadata>()
                .eq("status", "ACTIVE")
                .isNull("deleted_at")
                .apply("""
                        NOT EXISTS (
                          SELECT 1 FROM resource_link rl
                          WHERE rl.movie_id = movie_metadata.id
                            AND rl.status = 'ACTIVE'
                            AND rl.deleted_at IS NULL
                            AND rl.type = 'DISK'
                            AND COALESCE(rl.link_status, 'NORMAL') <> 'INVALID'
                        )
                        """);
        if (hasText(keyword)) {
            String text = keyword.trim();
            query.and(w -> w.like("title_cn", text)
                    .or().like("title_en", text)
                    .or().like("series_name", text)
                    .or().like("aliases", text)
                    .or().eq("id", text));
        }
        if ("asc".equalsIgnoreCase(sortOrder)) {
            query.orderByAsc("updated_at");
        } else {
            query.orderByDesc("updated_at");
        }
        Page<MovieMetadata> movies = movieService.page(
                new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 100)),
                query);
        List<Map<String, Object>> records = movies.getRecords().stream().map(movie -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", movie.getId());
            item.put("title", firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getSeriesName(), movie.getId()));
            item.put("category", movie.getCategory());
            item.put("year", movie.getYear());
            item.put("resourceStatus", movie.getResourceStatus());
            item.put("updatedAt", movie.getUpdatedAt());
            return item;
        }).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("total", movies.getTotal());
        result.put("current", movies.getCurrent());
        result.put("size", movies.getSize());
        return ApiResponse.ok(result);
    }

    @PostMapping("/missing-resources/{movieId}/resolve")
    public ApiResponse<Map<String, Object>> resolveMissingResource(
            @PathVariable String movieId,
            @RequestParam(defaultValue = "PANSOU") String source,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        MovieMetadata movie = movieService.getById(movieId);
        if (movie == null || "DELETED".equalsIgnoreCase(movie.getStatus())) {
            throw new IllegalArgumentException("Movie not found: " + movieId);
        }
        DiscoveryPipelineJob job = new DiscoveryPipelineJob(UUID.randomUUID().toString(), null);
        discoveryPipelineJobs.put(job.jobId, job);
        trimDiscoveryPipelineJobs();
        discoveryPipelineExecutor.submit(() -> runMissingResourceJob(job, movie, source));
        return ApiResponse.ok(job.toResponse());
    }

    @PostMapping("/missing-resources/batch/resolve")
    public ApiResponse<Map<String, Object>> resolveMissingResources(
            @RequestBody(required = false) List<String> movieIds,
            @RequestParam(defaultValue = "PANSOU") String source,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        List<String> ids = movieIds == null
                ? List.of()
                : movieIds.stream().filter(this::hasText).map(String::trim).distinct().toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("Select at least one missing-resource movie");
        }
        if (ids.size() > MISSING_RESOURCE_BATCH_LIMIT) {
            throw new IllegalArgumentException(
                    "Select at most " + MISSING_RESOURCE_BATCH_LIMIT
                            + " missing-resource movies per batch");
        }
        DiscoveryPipelineJob job = new DiscoveryPipelineJob(UUID.randomUUID().toString(), null);
        discoveryPipelineJobs.put(job.jobId, job);
        trimDiscoveryPipelineJobs();
        discoveryPipelineExecutor.submit(() -> runMissingResourceBatchJob(job, ids, source));
        return ApiResponse.ok(job.toResponse());
    }

    private void runDiscoveryPipelineJob(DiscoveryPipelineJob job, boolean discoveryOnly) {
        try {
            ResourceDiscoveryRunResult discovery = resourceDiscoveryService.runTask(job.taskId);
            job.result.put("discovery", discovery);
            if (discoveryOnly) {
                // Leave the versions for the operator to choose. The pending queues span all films.
                job.status = "SUCCEEDED".equals(discovery.getStatus()) ? "SUCCEEDED" : "FAILED";
                return;
            }
            QuarkTransferRunResult transfers = quarkTransferRunnerService.submitPending(
                    resourceHubConfigService.getConfig().getWorkerQuarkLimit());
            job.result.put("transfers", transfers);
            ResourceHubPublishResult published = resourceHubPublishService.publishPending(
                    resourceHubConfigService.getConfig().getWorkerPublishLimit());
            job.result.put("published", published);
            job.status = "SUCCEEDED";
        } catch (Exception e) {
            job.status = "FAILED";
            job.errors.add(safeText(e.getMessage()));
        } finally {
            job.finishedAt = LocalDateTime.now();
        }
    }

    private void runMissingResourceJob(DiscoveryPipelineJob job, MovieMetadata movie, String source) {
        try {
            String normalizedSource = hasText(source) ? source.trim().toUpperCase() : "PANSOU";
            job.result.put("source", normalizedSource);
            job.result.put("movieId", movie.getId());
            if ("GYING".equals(normalizedSource)) {
                try {
                    job.result.put("gying", gyingSourceWorkflowService.ensureLocalMovieResource(movie.getId()));
                    requirePublishedResource(movie.getId());
                } catch (Exception gyingError) {
                    job.result.put("gyingError", safeText(gyingError.getMessage()));
                    job.result.put("fallbackSource", "PANSOU");
                    runPanSouMissingResourceJob(job, movie);
                }
            } else if ("PANSOU".equals(normalizedSource)) {
                runPanSouMissingResourceJob(job, movie);
            } else {
                throw new IllegalArgumentException("Unsupported missing-resource source: " + source);
            }
            job.status = "SUCCEEDED";
        } catch (Exception error) {
            job.status = "FAILED";
            job.errors.add(safeText(error.getMessage()));
        } finally {
            job.finishedAt = LocalDateTime.now();
        }
    }

    private void runMissingResourceBatchJob(
            DiscoveryPipelineJob batchJob,
            List<String> movieIds,
            String source) {
        List<Map<String, Object>> items = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;
        for (String movieId : movieIds) {
            MovieMetadata movie = movieService.getById(movieId);
            if (movie == null || "DELETED".equalsIgnoreCase(movie.getStatus())) {
                items.add(Map.of(
                        "movieId", movieId,
                        "status", "FAILED",
                        "error", "Movie not found"));
                failed++;
                continue;
            }
            DiscoveryPipelineJob itemJob = new DiscoveryPipelineJob(UUID.randomUUID().toString(), null);
            runMissingResourceJob(itemJob, movie, source);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("movieId", movieId);
            item.put("status", itemJob.status);
            item.put("result", itemJob.result);
            item.put("errors", new ArrayList<>(itemJob.errors));
            items.add(item);
            if ("SUCCEEDED".equals(itemJob.status)) {
                succeeded++;
            } else {
                failed++;
            }
        }
        batchJob.result.put("selected", movieIds.size());
        batchJob.result.put("succeeded", succeeded);
        batchJob.result.put("failed", failed);
        batchJob.result.put("items", items);
        batchJob.status = "SUCCEEDED";
        batchJob.finishedAt = LocalDateTime.now();
    }

    private void runPanSouMissingResourceJob(DiscoveryPipelineJob job, MovieMetadata movie) {
        int transfers = 0;
        int published = 0;
        int failed = 0;
        List<String> errors = new ArrayList<>();
        List<ResourceDiscoveryRunResult> discoveryAttempts = new ArrayList<>();
        List<String> searchKeywords = new ArrayList<>();
        if (movie.getSeason() != null && movie.getSeason() > 0) {
            if (hasText(movie.getTitleCn())) {
                String keyword = SeasonSearchUtils.seasonQualifiedTitle(movie.getTitleCn(), movie.getSeason());
                searchKeywords.addAll(SeasonSearchUtils.searchVariants(movie.getTitleCn(), keyword));
                searchKeywords.add(movie.getTitleCn().trim());
            }
            if (hasText(movie.getTitleEn()) && !movie.getTitleEn().equalsIgnoreCase(movie.getTitleCn())) {
                searchKeywords.add(movie.getTitleEn().trim() + " Season " + movie.getSeason());
                searchKeywords.add(movie.getTitleEn().trim() + " S" + String.format("%02d", movie.getSeason()));
                searchKeywords.add(movie.getTitleEn().trim());
            }
        } else {
            searchKeywords.add(null);
            if (hasText(movie.getTitleCn())) {
                searchKeywords.add(movie.getTitleCn().trim());
            }
            if (hasText(movie.getTitleEn()) && !movie.getTitleEn().equalsIgnoreCase(movie.getTitleCn())) {
                searchKeywords.add(movie.getTitleEn().trim());
            }
        }

        for (String keyword : searchKeywords) {
            ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
            request.setMovieId(movie.getId());
            request.setKeyword(keyword);
            request.setSource("PANSOU");
            request.setMaxResults(resourceHubConfigService.getConfig().getTmdbDiscoveryMaxResults());
            ResourceHubTask task = resourceDiscoveryService.enqueue(request);
            ResourceDiscoveryRunResult discovery = resourceDiscoveryService.runTask(task.getId());
            discoveryAttempts.add(discovery);

            List<ResourceDiscoveryResult> rows = discoveryResultService.list(
                    new QueryWrapper<ResourceDiscoveryResult>()
                            .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                            .eq("task_id", task.getId())
                            .eq("status", "DISCOVERED")
                            .orderByDesc("confidence")
                            .orderByAsc("id"));
            for (ResourceDiscoveryResult row : rows) {
                if (BaiduTemporaryScope.isTemporaryDiscovery(row)) continue;
                if (!resourceHubProperties.isDriveShareTransferEnabled(row.getProvider())) continue;
                DiscoveryTransfer attempt = submitDiscoveryTransfer(row);
                QuarkTransferRunResult transferResult = attempt.result();
                errors.addAll(transferResult.getErrors());
                if (transferResult.getFailed() > 0 || !attempt.hasOwnShare()) {
                    failed++;
                    continue;
                }
                transfers++;
                ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(row.getId());
                int saved = publishResult.getPublished() + publishResult.getUpdated();
                published += saved;
                failed += publishResult.getFailed();
                errors.addAll(publishResult.getErrors());
                if (saved > 0) {
                    break;
                }
            }
            if (published > 0) {
                break;
            }
        }
        job.result.put("discovery", discoveryAttempts.isEmpty() ? null : discoveryAttempts.get(0));
        job.result.put("discoveryAttempts", discoveryAttempts);
        job.result.put("transfers", transfers);
        job.result.put("published", published);
        job.result.put("failed", failed);
        job.result.put("errors", errors.stream().limit(10).toList());
        if (published == 0) {
            if (resourceHubProperties.isDriveShareCollectionEnabled("QUARK")
                    && resourceHubProperties.isDriveShareCollectionEnabled("XUNLEI")
                    && resourceHubProperties.isDriveShareTransferEnabled("QUARK")
                    && resourceHubProperties.isDriveShareTransferEnabled("XUNLEI")
                    && resourceHubProperties.isDriveShareEnabled("QUARK")
                    && resourceHubProperties.isDriveShareEnabled("XUNLEI")) {
                markMovieWithoutResource(movie);
            }
            throw new IllegalStateException(errors.isEmpty()
                    ? "PanSou found no candidate that could be transferred and published"
                    : errors.get(errors.size() - 1));
        }
        requirePublishedResource(movie.getId());
    }
    private QuarkTransferTask findOrCreateTransfer(ResourceDiscoveryResult discovery) {
        return findOrCreateTransfer(discovery, false);
    }

    private QuarkTransferTask findOrCreateTransfer(ResourceDiscoveryResult discovery, boolean selectedOnly) {
        if ("QQ_BOT_ORIGINAL_LINK".equalsIgnoreCase(discovery.getSource())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "原始链接候选仅用于搜索，不能转存或创建自有分享");
        }
        MovieMetadata movie = movieService.getById(discovery.getMovieId());
        if (!DriveTransferPolicy.allowed(movie, discovery.getProvider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, DriveTransferPolicy.userMessage(movie, discovery.getProvider()));
        }
        if (!"QUARK".equalsIgnoreCase(discovery.getProvider())
                || !resourceHubProperties.isDriveShareTransferEnabled("QUARK")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该候选不能进入夸克转存");
        }
        QuarkTransferTask transfer = quarkTransferTaskService.getOne(
                new QueryWrapper<QuarkTransferTask>()
                        .eq("discovery_result_id", discovery.getId())
                        .orderByDesc("updated_at")
                        .last("LIMIT 1"),
                false);
        if (selectedOnly && transfer != null) throw previousTransfer();
        if (transfer != null && !"CANCELED".equalsIgnoreCase(transfer.getStatus())) {
            return transfer;
        }
        if (!hasText(discovery.getOriginalUrl())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Discovery result has no source URL to transfer");
        }
        LocalDateTime now = LocalDateTime.now();
        transfer = new QuarkTransferTask();
        transfer.setDiscoveryResultId(discovery.getId());
        transfer.setMovieId(discovery.getMovieId());
        transfer.setOriginalUrl(discovery.getOriginalUrl());
        transfer.setOriginalUrlHash(firstText(
                discovery.getOriginalUrlHash(),
                ResourceHubHashUtils.sha256(discovery.getOriginalUrl())));
        transfer.setStatus("PENDING");
        transfer.setAttempts(0);
        transfer.setCreatedAt(now);
        transfer.setUpdatedAt(now);
        boolean saved = quarkTransferTaskService.save(transfer);
        if (selectedOnly && (!saved || transfer.getId() == null)) throw unconfirmedTransfer();
        return transfer;
    }

    private boolean isTemporaryResource(ResourceLink resource) {
        return resource != null && BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(resource.getSource());
    }

    private ResourceLink permanentResource(ResourceLink resource) {
        return isTemporaryResource(resource) ? null : resource;
    }

    private boolean isOriginalLinkDiscovery(ResourceDiscoveryResult discovery) {
        return discovery != null && "QQ_BOT_ORIGINAL_LINK".equalsIgnoreCase(discovery.getSource());
    }

    private ResourceDiscoveryResult permanentDiscovery(ResourceDiscoveryResult discovery) {
        return isOriginalLinkDiscovery(discovery) || BaiduTemporaryScope.isTemporaryDiscovery(discovery) ? null : discovery;
    }

    private ResourceDiscoveryResult requirePermanentDiscovery(ResourceDiscoveryResult discovery) {
        if (isOriginalLinkDiscovery(discovery)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "QQ_ORIGINAL_LINK_CANDIDATE_READ_ONLY");
        }
        if (BaiduTemporaryScope.isTemporaryDiscovery(discovery)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "BAIDU_TEMPORARY_DISCOVERY_REQUIRES_DEDICATED_RECOVERY");
        }
        return discovery;
    }

    private void requirePublishedResource(String movieId) {
        long count = resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("status", "ACTIVE")
                .eq("type", "DISK")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status").or().ne("link_status", "INVALID")));
        if (count == 0) {
            throw new IllegalStateException("Missing-resource workflow did not publish an active resource");
        }
    }

    private void markMovieWithoutResource(MovieMetadata movie) {
        if (movie == null || "TRAILER".equalsIgnoreCase(movie.getResourceStatus())) {
            return;
        }
        movie.setResourceStatus("TRAILER");
        movie.setUpdatedAt(LocalDateTime.now());
        movieService.updateById(movie);
    }

    private record SelectedDiscovery(Long id, String movieId, Long taskId, String provider) {}

    private SelectedDiscovery parseSelection(Long discoveryResultId, String body) {
        try {
            JsonNode request = PAUSE_REQUEST_MAPPER.readTree(body);
            String movieId = request.path("movieId").textValue();
            String provider = request.path("provider").textValue();
            JsonNode taskId = request.path("taskId");
            if (discoveryResultId == null || discoveryResultId <= 0 || !request.isObject() || request.size() != 4
                    || !hasText(movieId) || !movieId.equals(movieId.trim()) || !request.path("confirmed").booleanValue()
                    || !taskId.isIntegralNumber() || !taskId.canConvertToLong() || taskId.longValue() <= 0
                    || provider == null || !Set.of("QUARK", "XUNLEI", "BAIDU").contains(provider)) {
                throw new IllegalArgumentException();
            }
            return new SelectedDiscovery(discoveryResultId, movieId, taskId.longValue(), provider);
        } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请确认所选影片、搜索任务和网盘后再保存");
        }
    }

    private ResourceDiscoveryResult unsavedSelection(SelectedDiscovery selection) {
        resourceHubConfigService.reload();
        ResourceDiscoveryResult row = selectedCandidate(selection);
        shareKey(selection.provider(), row.getOriginalUrl(), false);
        if (row.getShareUrl() != null || row.getShareUrlHash() != null
                || resourceLinkService.count(ResourceDiscoveryServiceImpl.savedSelection(
                        selection.movieId(), row.getOriginalUrlHash(), row.getOriginalUrl())) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该版本已有分享，请刷新资源列表");
        }
        return row;
    }

    // Keep slow transfer and verification off the HTTP request. Recheck when this job reaches the worker.
    private void runSelectedSave(DiscoveryPipelineJob job, SelectedDiscovery selection, String original) {
        try {
            ResourceDiscoveryResult candidate = unsavedSelection(selection);
            if (!original.equals(candidate.getOriginalUrl())) throw unconfirmedTransfer();
            String sourceKey = shareKey(selection.provider(), original, false);
            DiscoveryTransfer transfer = submitDiscoveryTransfer(candidate, true);
            String ownShare = transfer.shareUrl();
            if (!transfer.hasOwnShare() || sourceKey.equals(shareKey(selection.provider(), ownShare, true))) {
                throw unconfirmedTransfer();
            }
            ResourceDiscoveryResult ready = selectedCandidate(selection);
            if (!original.equals(ready.getOriginalUrl()) || !ownShare.equals(ready.getShareUrl())
                    || !ResourceHubHashUtils.sha256(ownShare).equals(ready.getShareUrlHash())) {
                throw unconfirmedTransfer();
            }
            ResourceHubPublishResult result = resourceHubPublishService.publishDiscovery(selection.id(), ready);
            ResourceLink saved = requireSavedSelection(selection, original, ownShare, result);
            job.result.put("requiresReview", !Integer.valueOf(1).equals(saved.getAuditStatus()));
            job.result.put("published", result);
        } catch (ResponseStatusException rejected) {
            job.errors.add(safeText(rejected.getReason()));
        } catch (RuntimeException failure) {
            log.warn("Selected discovery {} not confirmed ({})", selection.id(), failure.getClass().getSimpleName());
            job.errors.add("入库结果待核对，请先查看同片记录");
        } finally {
            savingSelectedMovies.remove(selection.movieId());
            job.finishedAt = LocalDateTime.now();
            job.status = job.result.containsKey("published") ? "SUCCEEDED" : "FAILED";
        }
    }

    private MovieMetadata requireSelectedMovie(String id) {
        MovieMetadata movie = movieService.getById(id);
        if (id.isBlank() || movie == null || !id.equals(movie.getId()) || movie.getDeletedAt() != null
                || !"ACTIVE".equals(movie.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Refresh the selected film");
        }
        return movie;
    }

    private ResourceDiscoveryResult selectedCandidate(SelectedDiscovery selected) {
        ResourceDiscoveryResult row = requirePermanentDiscovery(discoveryResultService.getById(selected.id()));
        if (!matchesSelection(selected, row) || !"DISCOVERED".equals(row.getStatus()) || row.getResourceLinkId() != null
                || !hasText(row.getOriginalUrl()) || !ResourceHubHashUtils.sha256(row.getOriginalUrl()).equals(row.getOriginalUrlHash())
                || !isSelectedSearch(taskService.getById(selected.taskId()), row)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "候选与本次搜索不匹配或已处理，请刷新后重新选择");
        }
        if (MANUAL_SOURCE.equals(row.getSource())) requireManualOrigin(row);
        MovieMetadata movie = requireSelectedMovie(selected.movieId());
        if (!ResourceTitleMatcher.isRelevant(movie, row.getTitle(), null)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "候选标题与所选影片不匹配");
        }
        String provider = selected.provider();
        if (!DriveTransferPolicy.allowed(movie, provider)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, DriveTransferPolicy.userMessage(movie, provider));
        }
        if (!resourceHubProperties.isEnabled() || !resourceHubProperties.isDriveShareTransferEnabled(provider)
                || !resourceHubProperties.isDriveVideoEnabled(provider) || !resourceHubProperties.isDriveShareEnabled(provider)
                || ("QUARK".equals(provider) && !resourceHubProperties.getQuark().isRunImmediately())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先启用该网盘的视频转存、即时执行和分享");
        }
        return row;
    }

    private void requireManualOrigin(ResourceDiscoveryResult row) {
        Long id;
        try {
            id = Long.valueOf(row.getSourceRef());
        } catch (NumberFormatException invalid) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请重新选择手工链接");
        }
        ResourceLink link = resourceLinkService.getOne(ResourceDiscoveryServiceImpl.manualOrigins(row.getMovieId())
                .eq("id", id), false);
        if (link == null || !id.equals(link.getId()) || !row.getMovieId().equals(link.getMovieId())
                || !row.getProvider().equals(link.getProvider()) || !row.getOriginalUrl().equals(link.getUrl())
                || !java.util.Objects.equals(row.getTitle(), link.getName())
                || !java.util.Objects.equals(row.getCode(), ShareCodeUtils.sanitize(link.getCode()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "手工链接有变动，请重新选择版本");
        }
    }

    private boolean matchesSelection(SelectedDiscovery selected, ResourceDiscoveryResult row) {
        return row != null && selected.id().equals(row.getId()) && selected.movieId().equals(row.getMovieId())
                && selected.taskId().equals(row.getTaskId()) && selected.provider().equals(row.getProvider())
                && "DISK".equals(row.getResourceType()) && !hasText(row.getFailureReason())
                && ("GYING".equals(row.getSource()) || "PANSOU".equals(row.getSource())
                        || MANUAL_SOURCE.equals(row.getSource()) && "QUARK".equals(row.getProvider()));
    }

    private boolean isSelectedSearch(ResourceHubTask task, ResourceDiscoveryResult row) {
        if (task == null || !row.getTaskId().equals(task.getId()) || !row.getMovieId().equals(task.getMovieId())
                || !"RESOURCE_DISCOVERY".equals(task.getTaskType()) || !"SUCCEEDED".equals(task.getStatus())
                || !(row.getSource().equals(task.getSource())
                        || "AUTO".equals(task.getSource()) && !MANUAL_SOURCE.equals(row.getSource()))
                || row.getCreatedAt() == null || task.getStartedAt() == null || task.getFinishedAt() == null
                || row.getCreatedAt().isBefore(task.getStartedAt()) || row.getCreatedAt().isAfter(task.getFinishedAt())
                || !hasText(task.getPayload())) return false;
        try {
            JsonNode payload = PAUSE_REQUEST_MAPPER.readTree(task.getPayload());
            if (!payload.path("deferTransfer").booleanValue() || !task.getMovieId().equals(payload.path("movieId").textValue())
                    || !task.getSource().equals(payload.path("source").textValue()) || payload.path("telegramOnly").booleanValue()) {
                return false;
            }
            JsonNode providers = payload.path("providers");
            if (providers.isMissingNode()) return true;
            if (providers.isArray()) {
                for (JsonNode provider : providers) if (row.getProvider().equals(provider.textValue())) return true;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return false;
        }
        return false;
    }

    // Changing a password, query string or directory fragment does not turn a source into a new share.
    private String shareKey(String provider, String url, boolean own) {
        try {
            String host = switch (provider) {
                case "QUARK" -> "pan.quark.cn";
                case "XUNLEI" -> "pan.xunlei.com";
                case "BAIDU" -> "pan.baidu.com";
                default -> throw new IllegalArgumentException();
            };
            URI uri = URI.create(!own && "BAIDU".equals(provider) ? BaiduWebClient.normalizeShareUrl(url, null) : url);
            if (!host.equals(uri.getHost()) || uri.getRawUserInfo() != null || uri.getPort() != -1
                    || !("https".equals(uri.getScheme()) || !own && "http".equals(uri.getScheme()))
                    || !uri.getRawPath().matches("/s/[a-zA-Z0-9_-]+/?")
                    || own && (uri.getFragment() != null || uri.getRawPath().endsWith("/"))) throw new IllegalArgumentException();
            return uri.getRawPath().replaceFirst("/$", "");
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "网盘链接与所选版本不符，请核对转存记录");
        }
    }

    private ResourceLink requireSavedSelection(SelectedDiscovery selected, String original, String ownShare, ResourceHubPublishResult result) {
        if (result == null || !selected.id().equals(result.getDiscoveryResultId()) || result.getFailed() != 0
                || result.getDuplicate() != 0 || result.getSkipped() != 0 || result.getPublished() + result.getUpdated() != 1
                || result.getResourceIds() == null || result.getResourceIds().size() != 1 || !result.getErrors().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "自有分享已生成，入库结果未确认，请核对发现记录");
        }
        Long id = result.getResourceIds().get(0);
        ResourceDiscoveryResult saved = permanentDiscovery(discoveryResultService.getById(selected.id()));
        ResourceLink link = id == null ? null : permanentResource(resourceLinkService.getById(id));
        String hash = ResourceHubHashUtils.sha256(ownShare);
        if (link == null || !id.equals(link.getId()) || !selected.movieId().equals(link.getMovieId())
                || !matchesSelection(selected, saved) || !"SAVED".equals(saved.getStatus()) || !id.equals(saved.getResourceLinkId())
                || !ownShare.equals(saved.getShareUrl()) || !hash.equals(saved.getShareUrlHash()) || !original.equals(saved.getOriginalUrl())
                || !selected.provider().equals(link.getProvider()) || !original.equals(link.getSourceUrl())
                || !ownShare.equals(link.getUrl()) || !hash.equals(link.getUrlHash()) || !"DISK".equals(link.getType())
                || !"RESOURCE_HUB".equals(link.getSource()) || !"ACTIVE".equals(link.getStatus()) || link.getDeletedAt() != null
                || !"NORMAL".equals(link.getLinkStatus()) || !Boolean.TRUE.equals(link.getAutoCollected()) || link.getValidatedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "未核实所选版本的入库记录，请刷新资源列表");
        }
        return link;
    }

    private ResponseStatusException unconfirmedTransfer() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "所选版本未取得有效自有分享，请核对转存记录后再处理");
    }

    private Map<String, Object> retryShareAndPublishOne(Long discoveryResultId) {
        ResourceDiscoveryResult discovery = requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        if (discovery == null) {
            throw new IllegalArgumentException("Discovery result not found: " + discoveryResultId);
        }
        if (MANUAL_SOURCE.equals(discovery.getSource())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请回到本片手工链接，重新选择要转存的版本");
        }
        if (!resourceHubProperties.isDriveShareTransferEnabled(discovery.getProvider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该网盘尚未接入或转存已关闭");
        }
        MovieMetadata movie = movieService.getById(discovery.getMovieId());
        if (movie == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Movie not found: " + discovery.getMovieId());
        }
        if (!ResourceTitleMatcher.isRelevant(movie, discovery.getTitle(), null)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Resource title still does not match movie title");
        }
        if ("IGNORED".equalsIgnoreCase(discovery.getStatus())
                && "Resource title does not match movie title".equals(discovery.getFailureReason())) {
            discovery.setStatus("DISCOVERED");
            discovery.setFailureReason(null);
            discovery.setUpdatedAt(LocalDateTime.now());
            discoveryResultService.update(new UpdateWrapper<ResourceDiscoveryResult>()
                    .eq("id", discovery.getId())
                    .set("status", "DISCOVERED")
                    .set("failure_reason", null)
                    .set("updated_at", discovery.getUpdatedAt()));
        }
        boolean retryable = "DISCOVERED".equalsIgnoreCase(discovery.getStatus())
                || "FAILED".equalsIgnoreCase(discovery.getStatus());
        if (!retryable
                && discovery.getResourceLinkId() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Discovery result is not retryable: " + discovery.getStatus());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("discoveryResultId", discoveryResultId);
        if ("XUNLEI".equalsIgnoreCase(discovery.getProvider())) {
            XunleiTransferTask transfer = findOrCreateXunleiTransfer(discovery);
            if (!hasText(transfer.getShareUrl())) {
                prepareXunleiRetry(transfer);
                xunleiTransferTaskService.updateById(transfer);
                QuarkTransferRunResult transferResult = xunleiTransferRunnerService.submitOne(transfer.getId());
                result.put("transferTaskId", transfer.getId());
                result.put("transferProvider", "XUNLEI");
                result.put("transferSubmitted", transferResult.getSubmitted());
                result.put("transferFailed", transferResult.getFailed());
                result.put("transferErrors", transferResult.getErrors());
                transfer = xunleiTransferTaskService.getById(transfer.getId());
                if (transferResult.getFailed() > 0 || transfer == null || !hasText(transfer.getShareUrl())) {
                    String transferError = transferResult.getErrors().isEmpty()
                            ? "Xunlei transfer did not create an own share"
                            : transferResult.getErrors().get(0);
                    try {
                        if (recoverFailedDiscoveryWithPanSou(discovery, result)) {
                            return result;
                        }
                    } catch (Exception recoveryError) {
                        result.put("fallbackError", safeOperationErrorMessage(recoveryError.getMessage()));
                    }
                    throw operationFailed(discovery, transferError);
                }
            }
            return publishRetriedDiscovery(discovery, discoveryResultId, result);
        }
        if ("BAIDU".equalsIgnoreCase(discovery.getProvider())) {
            var attempt = submitDiscoveryTransfer(discovery);
            result.put("transferProvider", "BAIDU"); result.put("transferSubmitted", attempt.result().getSubmitted());
            result.put("transferFailed", attempt.result().getFailed()); result.put("transferErrors", attempt.result().getErrors());
            if (attempt.result().getFailed() > 0 || !attempt.hasOwnShare()) {
                throw operationFailed(discovery, "BAIDU_SHARE_NOT_READY");
            }
            return publishRetriedDiscovery(discovery, discoveryResultId, result);
        }
        if (!"QUARK".equalsIgnoreCase(discovery.getProvider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "网盘类型不支持");
        }
        QuarkTransferTask transfer = findOrCreateTransfer(discovery);
        if (!hasText(transfer.getShareUrl())) {
            QuarkTransferRunResult transferResult = quarkTransferRunnerService.submitOne(transfer.getId());
            result.put("transferTaskId", transfer.getId());
            result.put("transferSubmitted", transferResult.getSubmitted());
            result.put("transferFailed", transferResult.getFailed());
            result.put("transferErrors", transferResult.getErrors());
            transfer = quarkTransferTaskService.getById(transfer.getId());
            if (transferResult.getFailed() > 0 || transfer == null || !hasText(transfer.getShareUrl())) {
                String transferError = transferResult.getErrors().isEmpty()
                        ? "Quark transfer did not create an own share and PanSou rediscovery failed"
                        : transferResult.getErrors().get(0);
                try {
                    if (recoverFailedDiscoveryWithPanSou(discovery, result)) {
                        return result;
                    }
                } catch (Exception recoveryError) {
                    result.put("fallbackError", safeOperationErrorMessage(recoveryError.getMessage()));
                }
                throw operationFailed(discovery, transferError);
            }
        }
        ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(discoveryResultId);
        result.put("published", publishResult.getPublished());
        result.put("updated", publishResult.getUpdated());
        result.put("failed", publishResult.getFailed());
        result.put("skipped", publishResult.getSkipped());
        result.put("errors", publishResult.getErrors());
        if (publishResult.getFailed() > 0) {
            throw operationFailed(discovery, publishResult.getErrors().isEmpty()
                    ? "Discovery publish failed"
                    : publishResult.getErrors().get(0));
        }
        requirePublishedResource(discovery.getMovieId());
        ResourceDiscoveryResult refreshed = requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        if (refreshed != null && refreshed.getResourceLinkId() != null && gyingSourceWorkflowService != null) {
            ResourceLink link = permanentResource(resourceLinkService.getById(refreshed.getResourceLinkId()));
            result.put("gyingPublished", link != null && gyingSourceWorkflowService.publishResourceToGying(link));
        }
        return result;
    }

    private Map<String, Object> publishRetriedDiscovery(ResourceDiscoveryResult discovery,
            Long discoveryResultId, Map<String, Object> result) {
        ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(discoveryResultId);
        result.put("published", publishResult.getPublished());
        result.put("updated", publishResult.getUpdated());
        result.put("failed", publishResult.getFailed());
        result.put("skipped", publishResult.getSkipped());
        result.put("errors", publishResult.getErrors());
        if (publishResult.getFailed() > 0) {
            throw operationFailed(discovery, publishResult.getErrors().isEmpty()
                    ? "Discovery publish failed" : publishResult.getErrors().get(0));
        }
        requirePublishedResource(discovery.getMovieId());
        ResourceDiscoveryResult refreshed = requirePermanentDiscovery(discoveryResultService.getById(discoveryResultId));
        if (refreshed != null && refreshed.getResourceLinkId() != null && gyingSourceWorkflowService != null) {
            ResourceLink link = permanentResource(resourceLinkService.getById(refreshed.getResourceLinkId()));
            result.put("gyingPublished", link != null && gyingSourceWorkflowService.publishResourceToGying(link));
        }
        return result;
    }

    private XunleiTransferTask findOrCreateXunleiTransfer(ResourceDiscoveryResult discovery) {
        return findOrCreateXunleiTransfer(discovery, false);
    }

    private XunleiTransferTask findOrCreateXunleiTransfer(ResourceDiscoveryResult discovery, boolean selectedOnly) {
        requirePermanentDiscovery(discovery);
        XunleiTransferTask transfer = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
        if (selectedOnly && transfer != null) throw previousTransfer();
        if (transfer != null && !"CANCELED".equalsIgnoreCase(transfer.getStatus())) return transfer;
        if (!hasText(discovery.getOriginalUrl())) throw new ResponseStatusException(HttpStatus.CONFLICT, "Discovery result has no source URL to transfer");
        LocalDateTime now = LocalDateTime.now();
        transfer = new XunleiTransferTask();
        transfer.setDiscoveryResultId(discovery.getId());
        transfer.setMovieId(discovery.getMovieId());
        transfer.setOriginalUrl(discovery.getOriginalUrl());
        transfer.setOriginalUrlHash(firstText(discovery.getOriginalUrlHash(), ResourceHubHashUtils.sha256(discovery.getOriginalUrl())));
        transfer.setStatus("PENDING");
        transfer.setAttempts(0);
        transfer.setCreatedAt(now);
        transfer.setUpdatedAt(now);
        boolean saved = xunleiTransferTaskService.save(transfer);
        if (selectedOnly && (!saved || transfer.getId() == null)) throw unconfirmedTransfer();
        return transfer;
    }

    private boolean recoverFailedDiscoveryWithPanSou(
            ResourceDiscoveryResult failedDiscovery,
            Map<String, Object> result) {
        ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
        request.setMovieId(failedDiscovery.getMovieId());
        request.setSource("PANSOU");
        request.setRefresh(true);
        request.setMaxResults(resourceHubConfigService.getConfig().getTmdbDiscoveryMaxResults());
        ResourceHubTask task = resourceDiscoveryService.enqueue(request);
        ResourceDiscoveryRunResult discoveryRun = resourceDiscoveryService.runTask(task.getId());
        result.put("rediscoveryTaskId", task.getId());
        result.put("rediscovered", discoveryRun.getDiscovered());

        List<ResourceDiscoveryResult> rediscovered = discoveryResultService.list(
                new QueryWrapper<ResourceDiscoveryResult>()
                        .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                        .eq("task_id", task.getId())
                        .eq("status", "DISCOVERED")
                        .orderByDesc("confidence"));
        for (ResourceDiscoveryResult candidate : rediscovered) {
            if (BaiduTemporaryScope.isTemporaryDiscovery(candidate)) continue;
            if (!resourceHubProperties.isDriveShareTransferEnabled(candidate.getProvider())) continue;
            DiscoveryTransfer attempt = submitDiscoveryTransfer(candidate);
            if (attempt.result().getFailed() > 0 || !attempt.hasOwnShare()) continue;
            ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(candidate.getId());
            if (publishResult.getPublished() + publishResult.getUpdated() <= 0) {
                continue;
            }
            requirePublishedResource(candidate.getMovieId());
            failedDiscovery.setStatus("IGNORED");
            failedDiscovery.setFailureReason("Recovered by PanSou discovery " + candidate.getId());
            failedDiscovery.setUpdatedAt(LocalDateTime.now());
            discoveryResultService.updateById(failedDiscovery);
            result.put("replacementDiscoveryResultId", candidate.getId());
            result.put("published", publishResult.getPublished());
            result.put("updated", publishResult.getUpdated());
            result.put("failed", 0);
            result.put("errors", List.of());
            return true;
        }
        return false;
    }

    private ResponseStatusException previousTransfer() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "该版本已有转存记录，请在发现记录中核对进度");
    }

    private record DiscoveryTransfer(QuarkTransferRunResult result, String shareUrl) {
        boolean hasOwnShare() { return shareUrl != null && !shareUrl.isBlank(); }
    }

    private DiscoveryTransfer submitDiscoveryTransfer(ResourceDiscoveryResult discovery) {
        return submitDiscoveryTransfer(discovery, false);
    }

    private DiscoveryTransfer submitDiscoveryTransfer(ResourceDiscoveryResult discovery, boolean selectedOnly) {
        requirePermanentDiscovery(discovery);
        if (!resourceHubProperties.isDriveShareTransferEnabled(discovery.getProvider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该网盘尚未接入或转存已关闭");
        }
        if ("XUNLEI".equalsIgnoreCase(discovery.getProvider())) {
            XunleiTransferTask task = findOrCreateXunleiTransfer(discovery, selectedOnly);
            Long id = task.getId();
            String source = XunleiClient.normalizeShareUrl(discovery.getOriginalUrl(), discovery.getCode());
            QuarkTransferRunResult result = hasText(task.getShareUrl()) ? new QuarkTransferRunResult()
                    : xunleiTransferRunnerService.submitOne(id);
            task = xunleiTransferTaskService.getById(id);
            if (selectedOnly && (task == null || !id.equals(task.getId()) || !"SUCCEEDED".equals(task.getStatus())
                    || !discovery.getId().equals(task.getDiscoveryResultId()) || !discovery.getMovieId().equals(task.getMovieId())
                    || !source.equals(task.getOriginalUrl()) || !ResourceHubHashUtils.sha256(source).equals(task.getOriginalUrlHash())
                    || QqTransferMarker.isTemporary(task.getRequestPayload())
                    || !confirmedTransfer(result, id, task.getShareUrl(), task.getShareUrlHash()))) throw unconfirmedTransfer();
            return new DiscoveryTransfer(result, task == null ? null : task.getShareUrl());
        }
        if ("BAIDU".equalsIgnoreCase(discovery.getProvider())) {
            if (selectedOnly && baiduTransferTaskService != null && baiduTransferTaskService.count(
                    new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                            .and(q -> q.eq("discovery_result_id", discovery.getId()).or(w -> w
                                    .eq("movie_id", discovery.getMovieId())
                                    .eq("original_url_hash", discovery.getOriginalUrlHash())))) > 0) throw previousTransfer();
            if (baiduTransferRunnerService == null || baiduTransferTaskService == null
                    || !resourceDiscoveryService.ensureTransferTask(discovery.getId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "百度转存任务未准备");
            }
            var task = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                    .eq("movie_id", discovery.getMovieId())
                    .eq("original_url_hash", firstText(discovery.getOriginalUrlHash(), ResourceHubHashUtils.sha256(discovery.getOriginalUrl())))
                    .last("LIMIT 1"), false);
            if (!BaiduTemporaryScope.isPermanent(task)) throw new ResponseStatusException(HttpStatus.CONFLICT, "百度转存任务未准备");
            Long id = task.getId();
            if (selectedOnly && (id == null || !boundBaiduTask(task, discovery) || !"PENDING".equals(task.getStatus())
                    || !"NEW".equals(task.getPhase()) || task.getShareUrl() != null || !Integer.valueOf(0).equals(task.getAttempts()))) {
                throw previousTransfer();
            }
            var result = baiduTransferRunnerService.submitOne(id);
            task = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>()
                    .eq("scope_key", BaiduTemporaryScope.PERMANENT).eq("id", id), false);
            boolean shared = BaiduTemporaryScope.isPermanent(task) && "SUCCEEDED".equals(task.getStatus());
            if (selectedOnly && (!shared || !id.equals(task.getId()) || !boundBaiduTask(task, discovery)
                    || !"SHARED".equals(task.getPhase())
                    || !confirmedTransfer(result, id, task.getShareUrl(), task.getShareUrlHash()))) throw unconfirmedTransfer();
            return new DiscoveryTransfer(result, shared ? task.getShareUrl() : null);
        }
        if (!"QUARK".equalsIgnoreCase(discovery.getProvider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "网盘类型不支持");
        }
        QuarkTransferTask task = findOrCreateTransfer(discovery, selectedOnly);
        Long id = task.getId();
        QuarkTransferRunResult result = new QuarkTransferRunResult();
        if (!hasText(task.getShareUrl())) {
            result = selectedOnly ? quarkTransferRunnerService.submitSelected(id) : quarkTransferRunnerService.submitOne(id);
        }
        task = quarkTransferTaskService.getById(id);
        if (selectedOnly && (task == null || !id.equals(task.getId()) || !"SUBMITTED".equals(task.getStatus())
                || !discovery.getId().equals(task.getDiscoveryResultId()) || !discovery.getMovieId().equals(task.getMovieId())
                || !discovery.getOriginalUrl().equals(task.getOriginalUrl()) || !discovery.getOriginalUrlHash().equals(task.getOriginalUrlHash())
                || QqTransferMarker.isTemporary(task.getRequestPayload())
                || !confirmedTransfer(result, id, task.getShareUrl(), task.getShareUrlHash()))) throw unconfirmedTransfer();
        return new DiscoveryTransfer(result, task == null ? null : task.getShareUrl());
    }

    private boolean boundBaiduTask(BaiduTransferTask task, ResourceDiscoveryResult row) {
        return row.getId().equals(task.getDiscoveryResultId()) && row.getMovieId().equals(task.getMovieId())
                && row.getOriginalUrl().equals(task.getOriginalUrl()) && row.getOriginalUrlHash().equals(task.getOriginalUrlHash());
    }

    private boolean confirmedTransfer(QuarkTransferRunResult result, Long taskId, String url, String hash) {
        return result != null && taskId.equals(result.getTaskId()) && result.getSubmitted() == 1 && result.getFailed() == 0
                && result.getSkipped() == 0 && result.getErrors().isEmpty() && hasText(url) && ResourceHubHashUtils.sha256(url).equals(hash);
    }

    private Map<String, Object> reconcileDiscoveryStates(boolean dryRun, int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 5000);
        List<ResourceDiscoveryResult> discoveries = discoveryResultService.list(
                new QueryWrapper<ResourceDiscoveryResult>()
                        .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                        .and(q -> q.isNull("source").or().ne("source", "QQ_BOT_ORIGINAL_LINK"))
                        .in("status", List.of("IGNORED", "DISCOVERED"))
                        .orderByDesc("updated_at")
                        .last("LIMIT " + safeLimit));
        int titleRestored = 0;
        int taskConflictRestored = 0;
        int failedSynced = 0;
        int staleReasonCleared = 0;
        int unchanged = 0;
        LocalDateTime now = LocalDateTime.now();
        for (ResourceDiscoveryResult discovery : discoveries) {
            if (isOriginalLinkDiscovery(discovery) || BaiduTemporaryScope.isTemporaryDiscovery(discovery)) continue;
            boolean titleMismatch = "Resource title does not match movie title".equals(discovery.getFailureReason());
            boolean taskConflict = "Movie already has a Quark transfer task".equals(discovery.getFailureReason());
            if ("IGNORED".equalsIgnoreCase(discovery.getStatus()) && (titleMismatch || taskConflict)) {
                MovieMetadata movie = movieService.getById(discovery.getMovieId());
                if (movie != null && ResourceTitleMatcher.isRelevant(movie, discovery.getTitle(), null)) {
                    if (titleMismatch) {
                        titleRestored++;
                    } else {
                        taskConflictRestored++;
                    }
                    if (!dryRun) {
                        discovery.setStatus("DISCOVERED");
                        discovery.setFailureReason(null);
                        discovery.setUpdatedAt(now);
                        discoveryResultService.update(new UpdateWrapper<ResourceDiscoveryResult>()
                                .eq("id", discovery.getId())
                                .set("status", "DISCOVERED")
                                .set("failure_reason", null)
                                .set("updated_at", now));
                    }
                    continue;
                }
            }
            if ("DISCOVERED".equalsIgnoreCase(discovery.getStatus()) && "QUARK".equalsIgnoreCase(discovery.getProvider())) {
                QuarkTransferTask transfer = quarkTransferTaskService.getOne(
                        new QueryWrapper<QuarkTransferTask>()
                                .eq("discovery_result_id", discovery.getId())
                                .orderByDesc("updated_at")
                                .orderByDesc("id")
                                .last("LIMIT 1"),
                        false);
                if (transfer != null && "FAILED".equalsIgnoreCase(transfer.getStatus())) {
                    failedSynced++;
                    if (!dryRun) {
                        discovery.setStatus("FAILED");
                        discovery.setFailureReason(firstText(
                                transfer.getLastError(),
                                "Quark transfer failed"));
                        discovery.setUpdatedAt(now);
                        discoveryResultService.updateById(discovery);
                    }
                    continue;
                }
                if (titleMismatch || taskConflict) {
                    staleReasonCleared++;
                    if (!dryRun) {
                        discovery.setFailureReason(null);
                        discovery.setUpdatedAt(now);
                        discoveryResultService.update(new UpdateWrapper<ResourceDiscoveryResult>()
                                .eq("id", discovery.getId())
                                .set("failure_reason", null)
                                .set("updated_at", now));
                    }
                    continue;
                }
            }
            unchanged++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dryRun", dryRun);
        result.put("checked", discoveries.size());
        result.put("titleRestored", titleRestored);
        result.put("taskConflictRestored", taskConflictRestored);
        result.put("failedSynced", failedSynced);
        result.put("staleReasonCleared", staleReasonCleared);
        result.put("unchanged", unchanged);
        return result;
    }

    private Map<String, Object> runDiscoveryBatch(
            List<Long> discoveryResultIds,
            Function<Long, Map<String, Object>> action) {
        List<Long> ids = discoveryResultIds == null
                ? List.of()
                : discoveryResultIds.stream().filter(java.util.Objects::nonNull).distinct().limit(100).toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("Select at least one discovery result");
        }
        int succeeded = 0;
        int failed = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : ids) {
            try {
                Map<String, Object> item = new LinkedHashMap<>(action.apply(id));
                item.putIfAbsent("discoveryResultId", id);
                item.put("status", "SUCCEEDED");
                items.add(item);
                succeeded++;
            } catch (Exception error) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("discoveryResultId", id);
                item.put("status", "FAILED");
                item.put("error", safeText(error.getMessage()));
                items.add(item);
                failed++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("selected", ids.size());
        result.put("succeeded", succeeded);
        result.put("failed", failed);
        result.put("items", items);
        return result;
    }

    private void trimDiscoveryPipelineJobs() {
        if (discoveryPipelineJobs.size() <= 20) {
            return;
        }
        discoveryPipelineJobs.values().stream()
                .filter(job -> !"RUNNING".equals(job.status))
                .sorted((left, right) -> right.startedAt.compareTo(left.startedAt))
                .skip(20)
                .map(job -> job.jobId)
                .toList()
                .forEach(discoveryPipelineJobs::remove);
    }

    private static class DiscoveryPipelineJob {
        private final String jobId;
        private final Long taskId;
        private final LocalDateTime startedAt = LocalDateTime.now();
        private volatile LocalDateTime finishedAt;
        private volatile String status = "RUNNING";
        private final Map<String, Object> result = Collections.synchronizedMap(new LinkedHashMap<>());
        private final List<String> errors = Collections.synchronizedList(new ArrayList<>());

        private DiscoveryPipelineJob(String jobId, Long taskId) {
            this.jobId = jobId;
            this.taskId = taskId;
        }

        private Map<String, Object> toResponse() {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("jobId", jobId);
            response.put("taskId", taskId);
            response.put("status", status);
            response.put("startedAt", startedAt);
            response.put("finishedAt", finishedAt);
            synchronized (result) {
                response.put("result", new LinkedHashMap<>(result));
            }
            response.put("errors", new ArrayList<>(errors));
            return response;
        }
    }

    @PostMapping("/cleanup/duplicate-tmdb")
    public ApiResponse<Map<String, Object>> cleanupDuplicateTmdbMovies(
            @RequestParam(required = false) String movieId,
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "1") int page,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        if (!dryRun) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Bulk duplicate merging is disabled; candidates require review and complete reference migration");
        }
        return ApiResponse.ok(movieId == null ? duplicateScannerService.scan(page, limit)
                : duplicateScannerService.scan(page, limit, movieId));
    }

    @PostMapping("/duplicates/preview")
    public ApiResponse<Map<String, Object>> previewDuplicateMovies(
            @RequestBody com.gying.movie.service.impl.MovieDuplicateMergeService.PreviewRequest request,
            @RequestHeader(value = "Authorization", required = false) String token) {
        var admin = authHelper.requireAdmin(token);
        return ApiResponse.ok(duplicateMergeService.preview(request, admin.getId()));
    }

    @PostMapping("/duplicates/merge")
    public ApiResponse<Map<String, Object>> mergeReviewedDuplicateMovies(
            @RequestBody com.gying.movie.service.impl.MovieDuplicateMergeService.MergeRequest request,
            @RequestHeader(value = "Authorization", required = false) String token) {
        var admin = authHelper.requireAdmin(token);
        return ApiResponse.ok(duplicateMergeService.merge(request, admin.getId()));
    }

    @GetMapping("/duplicates/history")
    public ApiResponse<List<Map<String, Object>>> duplicateMergeHistory(
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = "Authorization", required = false) String token) {
        var admin = authHelper.requireAdmin(token);
        return ApiResponse.ok(duplicateMergeService.history(limit, admin.getId()));
    }

    @PostMapping("/cleanup/mismatched-resources")
    public ApiResponse<Map<String, Object>> cleanupMismatchedResources(
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestParam(defaultValue = "200") int limit,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        int safeLimit = Math.min(Math.max(limit, 1), 500);
        List<ResourceLink> resources = resourceLinkService.list(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("source", "RESOURCE_HUB")
                .eq("status", "ACTIVE")
                .isNull("deleted_at")
                .orderByAsc("created_at")
                .last("LIMIT " + safeLimit));
        int cleaned = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (ResourceLink resource : resources) {
            if (isTemporaryResource(resource)) continue;
            MovieMetadata movie = movieService.getById(resource.getMovieId());
            if (movie == null || ResourceTitleMatcher.isRelevant(movie, resource.getName(), null)) {
                continue;
            }
            ResourceDiscoveryResult discovery = permanentDiscovery(discoveryResultService.getOne(
                    new QueryWrapper<ResourceDiscoveryResult>()
                            .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                            .eq("resource_link_id", resource.getId())
                            .orderByDesc("updated_at")
                            .last("LIMIT 1"),
                    false));
            QuarkTransferTask transfer = discovery == null ? null : quarkTransferTaskService.getOne(
                    new QueryWrapper<QuarkTransferTask>()
                            .eq("discovery_result_id", discovery.getId())
                            .orderByDesc("updated_at")
                            .last("LIMIT 1"),
                    false);
            QqChannelPostLog post = qqChannelPostLogService.getOne(new QueryWrapper<QqChannelPostLog>()
                    .eq("resource_link_id", resource.getId())
                    .last("LIMIT 1"), false);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("resourceLinkId", resource.getId());
            item.put("movieId", resource.getMovieId());
            item.put("movieTitle", firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getId()));
            item.put("resourceName", resource.getName());
            item.put("discoveryResultId", discovery == null ? null : discovery.getId());
            item.put("transferTaskId", transfer == null ? null : transfer.getId());
            item.put("channelPostStatus", post == null ? null : post.getStatus());
            items.add(item);
            if (dryRun) {
                continue;
            }

            String reason = "Resource title does not match movie title";
            resource.setStatus("DELETED");
            resource.setLinkStatus("INVALID");
            resource.setLastCheckError(reason);
            resource.setDeletedAt(now);
            resource.setUpdatedAt(now);
            resourceLinkService.updateById(resource);
            if (discovery != null) {
                discovery.setStatus("IGNORED");
                discovery.setFailureReason(reason);
                discovery.setUpdatedAt(now);
                discoveryResultService.updateById(discovery);
            }
            if (transfer != null) {
                transfer.setStatus("CANCELED");
                transfer.setLastError(reason);
                transfer.setFinishedAt(now);
                transfer.setUpdatedAt(now);
                quarkTransferTaskService.updateById(transfer);
            }
            if (post != null && "PENDING".equalsIgnoreCase(post.getStatus())) {
                post.setStatus("FAILED");
                post.setErrorMessage(reason);
                qqChannelPostLogService.updateById(post);
            }
            refreshMovieResourceStatus(movie, now);
            cleaned++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dryRun", dryRun);
        result.put("candidates", items.size());
        result.put("cleaned", cleaned);
        result.put("items", items);
        return ApiResponse.ok(result);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String resolveChannelType(MovieMetadata movie) {
        String type = firstText(movie == null ? null : movie.getTmdbType(), movie == null ? null : movie.getCategory());
        if (!hasText(type)) {
            return "movie";
        }
        String normalized = type.trim().toLowerCase();
        return List.of("tv", "series", "show", "drama").contains(normalized) ? "tv" : "movie";
    }

    private String resolveChannelId(String channelType) {
        Map<String, Object> config = qqAutomationConfigService.getConfig();
        Object value = "tv".equals(channelType) ? config.get("channelTvId") : config.get("channelMovieId");
        String channelId = value == null ? null : String.valueOf(value).trim();
        if (!hasText(channelId)) {
            throw new IllegalStateException("QQ channel board is not configured for type " + channelType);
        }
        return channelId;
    }

    private void refreshMovieResourceStatus(MovieMetadata movie, LocalDateTime now) {
        if (movie == null) {
            return;
        }
        long activeResources = resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movie.getId())
                .eq("status", "ACTIVE")
                .eq("type", "DISK")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status").or().ne("link_status", "INVALID")));
        movie.setResourceStatus(activeResources > 0 ? "AVAILABLE" : "TRAILER");
        movie.setUpdatedAt(now);
        movieService.updateById(movie);
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (hasText(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private ResponseStatusException operationFailed(ResourceDiscoveryResult discovery, String message) {
        String safeMessage = safeOperationErrorMessage(message);
        if (discovery != null) {
            discovery.setFailureReason(safeMessage);
            discovery.setUpdatedAt(LocalDateTime.now());
            if (discovery.getId() != null) {
                discoveryResultService.updateById(discovery);
            }
        }
        log.info("resource_hub_retry_failed discovery_result_id={} reason={}",
                discovery == null ? null : discovery.getId(), safeMessage);
        return new ResponseStatusException(HttpStatus.CONFLICT, safeMessage);
    }

    private static void prepareXunleiRetry(XunleiTransferTask transfer) {
        if (transfer == null) {
            return;
        }
        boolean canResumeShare = "WAITING_SHARE".equalsIgnoreCase(transfer.getStatus())
                && transfer.getSavedPath() != null
                && !transfer.getSavedPath().isBlank();
        if (!canResumeShare) {
            transfer.setStatus("PENDING");
        }
        transfer.setAttempts(0);
        transfer.setLastError(null);
        transfer.setUpdatedAt(LocalDateTime.now());
    }

    private static String safeOperationErrorMessage(String value) {
        if (!hasTextValue(value)) {
            return "资源重试失败，请稍后重试";
        }
        String text = value.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("xunlei transfer is not configured")) {
            return "迅雷转存未配置，请检查迅雷授权后重试";
        }
        if (lower.contains("xunlei") && (lower.contains("authorization")
                || lower.contains("unauthorized") || lower.contains("expired"))) {
            return "迅雷授权已失效或不可用，请更新授权后重试";
        }
        if (lower.contains("share contains no video files")) {
            return "该迅雷分享中没有可转存的视频文件";
        }
        if (lower.contains("share api did not return a url")) {
            return "迅雷转存成功，但创建自有分享失败，请检查迅雷分享配置";
        }
        if (lower.contains("xunlei")) {
            if (lower.contains("share detail") || lower.contains("share page")) {
                return "读取迅雷分享失败，原始资源可能已失效";
            }
            if (lower.contains("timeout") || lower.contains("timed out")) {
                return "迅雷接口响应超时，请稍后重试";
            }
        }
        text = text.replaceAll(
                "(?i)(authorization|cookie|token|password|pwd|sign|signature|key)\\s*[=:]\\s*[^\\s,;]+",
                "$1=[已隐藏]");
        text = text.replaceAll("https?://\\S+", "[链接已隐藏]");
        return text.length() > 500 ? text.substring(0, 500) : text;
    }

    private static boolean hasTextValue(String value) {
        return value != null && !value.isBlank();
    }

    private String safeText(String value) {
        if (!hasText(value)) {
            return "Unknown error";
        }
        String text = value.trim();
        return text.length() > 1000 ? text.substring(0, 1000) : text;
    }

    private Map<String, Object> workerStatusMap() {
        return workerStatusMap(resourceHubConfigService.getConfig());
    }

    private Map<String, Object> workerStatusMap(ResourceHubConfigResponse config) {
        ResourceHubProperties.Worker worker = resourceHubProperties.getWorker();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", config.isEnabled() && config.isWorkerEnabled());
        result.put("running", resourceHubWorkerService.isRunning());
        result.put("fixedDelayMs", config.getWorkerFixedDelayMs());
        result.put("taskLimit", config.getWorkerTaskLimit());
        result.put("quarkLimit", config.getWorkerQuarkLimit());
        result.put("publishLimit", config.getWorkerPublishLimit());
        return result;
    }

    private Map<String, Object> collectionStats() {
        LocalDateTime since = LocalDateTime.now().minusHours(24);
        ResourceHubTask latestTmdbTask = taskService.getOne(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("source", "TMDB")
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 1"), false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tmdbMovies", movieService.count(new QueryWrapper<MovieMetadata>()
                .isNotNull("tmdb_id")
                .ne("status", "DELETED")
                .isNull("deleted_at")));
        result.put("tmdbSyncedLast24Hours", movieService.count(new QueryWrapper<MovieMetadata>()
                .isNotNull("tmdb_id")
                .ge("tmdb_last_sync_at", since)
                .ne("status", "DELETED")
                .isNull("deleted_at")));
        result.put("tmdbCreatedLast24Hours", movieService.count(new QueryWrapper<MovieMetadata>()
                .isNotNull("tmdb_id")
                .ge("created_at", since)
                .ne("status", "DELETED")
                .isNull("deleted_at")));
        result.put("tmdbTasksLast24Hours", taskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .ge("created_at", since)));
        result.put("tmdbSucceededLast24Hours", taskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("status", "SUCCEEDED")
                .ge("created_at", since)));
        result.put("tmdbFailedLast24Hours", taskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("status", "FAILED")
                .ge("created_at", since)));
        result.put("discoveriesLast24Hours", discoveryResultService.count(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .ge("created_at", since)));
        result.put("savedDiscoveriesLast24Hours", discoveryResultService.count(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .eq("status", "SAVED")
                .ge("updated_at", since)));
        result.put("resourcesSavedLast24Hours", resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("source", "RESOURCE_HUB")
                .eq("status", "ACTIVE")
                .isNull("deleted_at")
                .ge("created_at", since)));
        result.put("latestTmdbTaskAt", latestTmdbTask == null ? null : latestTmdbTask.getCreatedAt());
        result.put("latestTmdbTaskSource", latestTmdbTask == null ? null : latestTmdbTask.getKeyword());
        result.put("latestTmdbTaskStatus", latestTmdbTask == null ? null : latestTmdbTask.getStatus());
        result.put("nextTmdbRunAt", latestTmdbTask == null || latestTmdbTask.getCreatedAt() == null
                ? LocalDateTime.now()
                : latestTmdbTask.getCreatedAt().plusHours(
                        Math.max(resourceHubProperties.getTmdb().getAutoSyncIntervalHours(), 1)));
        return result;
    }
}
