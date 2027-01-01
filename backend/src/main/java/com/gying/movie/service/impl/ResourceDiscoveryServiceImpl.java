package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.service.IBaiduTransferTaskService;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.SeasonSearchUtils;
import com.gying.movie.utils.ResourceTitleMatcher;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ResourceDiscoveryServiceImpl implements IResourceDiscoveryService {

    private static final int DEFAULT_MAX_RESULTS = 10;
    private static final int MAX_RESULTS_LIMIT = 50;
    public static final String MANUAL_SOURCE = "ADMIN_MANUAL";
    static final String ORIGINAL_LINK_SOURCE = "QQ_BOT_ORIGINAL_LINK";

    @Autowired
    private GuangyaProperties guangyaSettings = new GuangyaProperties();
    private final ResourceHubProperties resourceHubProperties;
    private final PanSouClient panSouClient;
    private final GyingSourceWorkflowService gyingSourceWorkflowService;
    private final IMovieMetadataService movieService;
    private final IResourceHubTaskService taskService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IResourceLinkService resourceLinkService;
    private final IXunleiTransferTaskService xunleiTransferTaskService;
    private final ObjectMapper objectMapper;
    @Autowired(required = false)
    private IBaiduTransferTaskService baiduTransferTaskService;
    private final ExecutorService discoveryExecutor = createDiscoveryExecutor();

    private static ExecutorService createDiscoveryExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                5, 8, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                runnable -> {
                    Thread thread = new Thread(runnable, "resource-discovery-io-" + counter.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    @PreDestroy
    public void shutdownDiscoveryExecutor() {
        discoveryExecutor.shutdownNow();
    }

    @Autowired
    public ResourceDiscoveryServiceImpl(
            ResourceHubProperties resourceHubProperties,
            PanSouClient panSouClient,
            GyingSourceWorkflowService gyingSourceWorkflowService,
            IMovieMetadataService movieService,
            IResourceHubTaskService taskService,
            IResourceDiscoveryResultService discoveryResultService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IResourceLinkService resourceLinkService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            ObjectMapper objectMapper) {
        this.resourceHubProperties = resourceHubProperties;
        this.panSouClient = panSouClient;
        this.gyingSourceWorkflowService = gyingSourceWorkflowService;
        this.movieService = movieService;
        this.taskService = taskService;
        this.discoveryResultService = discoveryResultService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.resourceLinkService = resourceLinkService;
        this.xunleiTransferTaskService = xunleiTransferTaskService;
        this.objectMapper = objectMapper;
    }

    public ResourceDiscoveryServiceImpl(ResourceHubProperties p, PanSouClient ps, GyingSourceWorkflowService gs,
            IMovieMetadataService ms, IResourceHubTaskService ts, IResourceDiscoveryResultService ds,
            IQuarkTransferTaskService qs, IResourceLinkService ls, ObjectMapper om) {
        this(p, ps, gs, ms, ts, ds, qs, ls, null, om);
    }

    @Override
    public ResourceHubTask enqueue(ResourceDiscoveryRequest request) {
        ensureEnabled();
        DiscoveryPayload payload = normalizePayload(request);
        MovieMetadata movie = movieService.getById(payload.movieId());
        if (movie == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        }

        ResourceHubTask task = new ResourceHubTask();
        task.setTaskType("RESOURCE_DISCOVERY");
        task.setMovieId(payload.movieId());
        task.setSource(payload.source());
        task.setKeyword(payload.keyword());
        task.setPriority(5);
        task.setPayload(writePayload(payload));
        return taskService.enqueue(task);
    }

    @Override
    public ResourceDiscoveryRunResult runTask(Long taskId) {
        ensureEnabled();
        ResourceHubTask task = taskService.getById(taskId);
        if (task == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Resource Hub task not found");
        }
        if (!"RESOURCE_DISCOVERY".equalsIgnoreCase(task.getTaskType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Task is not a resource discovery task");
        }

        DiscoveryPayload payload = readPayload(task);
        MovieMetadata movie = movieService.getById(payload.movieId());
        if (movie == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        }

        ResourceDiscoveryRunResult result = new ResourceDiscoveryRunResult();
        result.setTaskId(task.getId());
        result.setMovieId(movie.getId());
        result.setSource(payload.source());
        result.setKeyword(payload.keyword());

        markRunning(task);
        try {
            DiscoveryFetch fetched = discover(payload, movie);
            List<DiscoveredResource> resources = fetched.resources();
            LocalDateTime now = LocalDateTime.now();
            for (DiscoveredResource resource : resources) {
                try {
                    if (!requestsProvider(payload, resource.getProvider())
                            || (!isInteractiveDiscovery(payload) && !DriveTransferPolicy.allowed(movie, resource.getProvider()))
                            || !isDiscoveryProviderEnabled(payload, resource.getProvider())
                            || "GUANGYA".equalsIgnoreCase(resource.getProvider())
                                    && !com.gying.movie.utils.GuangyaShareLinks.valid(resource.getUrl())) {
                        continue;
                    }
                    if (!ResourceTitleMatcher.isRelevant(movie, resource.getTitle(), payload.keyword())
                            || (payload.deferTransfer() && !isInteractiveDiscovery(payload)
                                    && !ResourceTitleMatcher.isRelevant(movie, resource.getTitle(), null))) {
                        result.setRejected(result.getRejected() + 1);
                        continue;
                    }
                    String urlHash = ResourceHubHashUtils.sha256(resource.getUrl());
                    // Local manual sources are checked by the account client only on explicit selection.
                    LinkCheckResult sourceCheck = isInteractiveDiscovery(payload) || MANUAL_SOURCE.equals(payload.source())
                            ? new LinkCheckResult(resource.getUrl(), false, false, "Link inspection deferred")
                            : checkSourceLink(resource);
                    // PanSou's Xunlei checker can report "bad" for links that the
                    // official Xunlei transfer API can still open and save. Treat
                    // that check as advisory and let the transfer runner perform
                    // the authoritative validation. Quark keeps the early reject.
                    if (!"XUNLEI".equalsIgnoreCase(resource.getProvider())
                            && sourceCheck.checked() && !sourceCheck.valid()) {
                        ResourceDiscoveryResult ignored = saveDiscovery(
                                task, movie, resource, urlHash, "IGNORED", now, isOriginalLinkDiscovery(payload));
                        ignored.setFailureReason("Source validation detected invalid link: "
                                + trim(sourceCheck.message(), 900));
                        discoveryResultService.updateById(ignored);
                        continue;
                    }
                    if (!isInteractiveDiscovery(payload) && (payload.deferTransfer()
                            ? resourceLinkService.count(savedSelection(movie.getId(), urlHash, resource.getUrl())) > 0
                            : isDuplicate(movie.getId(), urlHash, resource.getUrl()))) {
                        saveDiscovery(task, movie, resource, urlHash, "DUPLICATE", now, isOriginalLinkDiscovery(payload));
                        result.setDuplicate(result.getDuplicate() + 1);
                        continue;
                    }
                    ResourceDiscoveryResult discovery = saveDiscovery(task, movie, resource, urlHash, "DISCOVERED", now, isOriginalLinkDiscovery(payload));
                    result.setDiscovered(result.getDiscovered() + 1);
                    if (!isOriginalLinkDiscovery(payload) && !payload.deferTransfer() && createTransferTask(movie, discovery, resource, urlHash, now)) {
                        result.setTransferTasksCreated(result.getTransferTasksCreated() + 1);
                    }
                } catch (Exception itemError) {
                    result.setFailed(result.getFailed() + 1);
                    addError(result, itemError.getMessage());
                }
            }
            boolean completeDiscovery = !payload.deferTransfer() && !isInteractiveDiscovery(payload)
                    && DriveTransferPolicy.allowed(movie, "QUARK") && payload.providers().isEmpty() && fetched.complete() && resourceHubProperties.isDriveShareCollectionEnabled("QUARK")
                    && resourceHubProperties.isDriveShareCollectionEnabled("XUNLEI");
            if (completeDiscovery && result.getDiscovered() + result.getDuplicate() == 0 && result.getFailed() == 0) {
                refreshResourceStatus(movie, now);
            }
            String status = result.getFailed() > 0 && result.getDiscovered() + result.getDuplicate() == 0
                    ? "FAILED"
                    : "SUCCEEDED";
            String error = "FAILED".equals(status)
                    ? "Resource discovery failed"
                    : result.getDiscovered() + result.getDuplicate() == 0
                            ? (completeDiscovery ? "No resources discovered; marked as trailer"
                                    : "Discovery incomplete; existing resource status retained") : null;
            finishTask(task, status, error);
            result.setStatus(task.getStatus());
            return result;
        } catch (Exception e) {
            finishTask(task, "FAILED", e.getMessage());
            result.setStatus("FAILED");
            addError(result, e.getMessage());
            return result;
        }
    }

    /**
     * Creates (or reuses) the transfer task for one discovery result. The
     * normal discovery run deliberately de-duplicates pending tasks by
     * movie/provider, which is useful for background processing but can leave
     * a later user-selected candidate without a task. QQ selection calls this
     * method so only the chosen URL is scheduled.
     */
    @Override
    public boolean ensureTransferTask(Long discoveryResultId) {
        if (discoveryResultId == null) {
            return false;
        }
        ResourceDiscoveryResult discovery = discoveryResultService.getById(discoveryResultId);
        String normalizedProvider = discovery == null || !hasText(discovery.getProvider())
                ? ""
                : discovery.getProvider().trim().toUpperCase();
        if (discovery == null || BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                || isInteractiveDiscovery(discovery)
                || !hasText(discovery.getMovieId())
                || !hasText(discovery.getOriginalUrl())
                || !resourceHubProperties.isDriveShareTransferEnabled(normalizedProvider)) {
            return false;
        }
        String provider = normalizedProvider;
        if (!DriveTransferPolicy.allowed(movieService.getById(discovery.getMovieId()), provider)) return false;
        String urlHash = firstText(discovery.getOriginalUrlHash(),
                ResourceHubHashUtils.sha256(discovery.getOriginalUrl()));
        LocalDateTime now = LocalDateTime.now();
        if ("XUNLEI".equals(provider)) {
            if (xunleiTransferTaskService == null) {
                return false;
            }
            XunleiTransferTask task = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                    .eq("discovery_result_id", discoveryResultId)
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (task != null) {
                return true;
            }
            task = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                    .eq("movie_id", discovery.getMovieId())
                    .eq("original_url_hash", urlHash)
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (task != null) {
                return true;
            }
            task = new XunleiTransferTask();
            task.setDiscoveryResultId(discoveryResultId);
            task.setMovieId(discovery.getMovieId());
            task.setOriginalUrl(discovery.getOriginalUrl());
            task.setOriginalUrlHash(urlHash);
            task.setStatus("PENDING");
            task.setAttempts(0);
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            return xunleiTransferTaskService.save(task);
        }
        if ("BAIDU".equals(provider)) {
            if (baiduTransferTaskService == null) return false;
            BaiduTransferTask existing = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                    .eq("movie_id", discovery.getMovieId()).eq("original_url_hash", urlHash).last("LIMIT 1"), false);
            if (existing != null) return BaiduTemporaryScope.isPermanent(existing);
            return saveBaiduTask(discovery, urlHash, now);
        }
        if (!"QUARK".equals(provider)) return false;
        QuarkTransferTask task = quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("discovery_result_id", discoveryResultId)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
        if (task != null) {
            return true;
        }
        task = quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", discovery.getMovieId())
                .eq("original_url_hash", urlHash)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
        if (task != null) {
            return true;
        }
        task = new QuarkTransferTask();
        task.setDiscoveryResultId(discoveryResultId);
        task.setMovieId(discovery.getMovieId());
        task.setOriginalUrl(discovery.getOriginalUrl());
        task.setOriginalUrlHash(urlHash);
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        return quarkTransferTaskService.save(task);
    }

    // Exclude manual and interactive searches before LIMIT so they cannot crowd out the legacy queue.
    static QueryWrapper<ResourceDiscoveryResult> automaticDiscoveries() {
        return new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .and(q -> q.isNull("source").or().ne("source", ORIGINAL_LINK_SOURCE).ne("source", "QQ_BOT").ne("source", MANUAL_SOURCE))
                .notExists("""
                        SELECT 1 FROM resource_hub_task origin WHERE origin.id = resource_discovery_result.task_id
                        AND (origin.source IN ('QQ_BOT', 'QQ_BOT_ORIGINAL_LINK')
                             OR JSON_EXTRACT(origin.payload, '$.deferTransfer') = TRUE)
                        """)
                .eq("status", "DISCOVERED").isNull("resource_link_id");
    }

    static boolean excludesAutomaticTransfer(ResourceHubTask origin, ObjectMapper mapper) {
        if (origin == null) return false;
        if (isOriginalLinkSource(origin.getSource()) || "QQ_BOT".equalsIgnoreCase(origin.getSource())) return true;
        if (origin.getPayload() == null || origin.getPayload().isBlank()) return false;
        try {
            return mapper.readTree(origin.getPayload()).path("deferTransfer").booleanValue();
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidTask) {
            return true;
        }
    }

    // Sharing a whole folder must not also expose an earlier candidate with an identical film/quality label.
    static String selectionFolder(String base, ResourceDiscoveryResult row, IResourceHubTaskService tasks, ObjectMapper mapper) {
        if (row == null || row.getTaskId() == null || row.getId() == null || tasks == null) return base;
        ResourceHubTask search = tasks.getById(row.getTaskId());
        if (search == null || !"RESOURCE_DISCOVERY".equals(search.getTaskType())
                || "QQ_BOT".equals(search.getSource()) || isOriginalLinkSource(search.getSource())) return base;
        return excludesAutomaticTransfer(search, mapper) ? base + "-" + row.getId() : base;
    }

    @Override
    public int reconcileDiscoveredTransferTasks(int limit) {
        if (!resourceHubProperties.isEnabled()) {
            return 0;
        }
        int effectiveLimit = Math.min(Math.max(limit, 1), 200);
        List<ResourceDiscoveryResult> candidates = discoveryResultService.list(automaticDiscoveries()
                .in("provider", List.of("QUARK", "XUNLEI", "BAIDU"))
                .orderByAsc("created_at")
                .orderByAsc("id")
                .last("LIMIT 1000"));
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }
        int created = 0;
        Set<String> scheduledMovies = new LinkedHashSet<>();
        for (ResourceDiscoveryResult discovery : candidates) {
            if (discovery == null || BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                    || discovery.getId() == null || !hasText(discovery.getMovieId())
                    || !hasText(discovery.getOriginalUrl())) {
                continue;
            }
            ResourceHubTask originTask = discovery.getTaskId() == null ? null : taskService.getById(discovery.getTaskId());
            if (isOriginalLinkSource(discovery.getSource()) || "QQ_BOT".equalsIgnoreCase(discovery.getSource())
                    || excludesAutomaticTransfer(originTask, objectMapper)) {
                continue;
            }
            String provider = hasText(discovery.getProvider()) ? discovery.getProvider().trim().toUpperCase() : "";
            if (!Set.of("QUARK", "XUNLEI", "BAIDU").contains(provider)
                    || !DriveTransferPolicy.allowed(movieService.getById(discovery.getMovieId()), provider)) {
                continue;
            }
            String movieProvider = discovery.getMovieId() + "|" + provider;
            if (scheduledMovies.contains(movieProvider)
                    || hasTransferTask(discovery, provider)
                    || ("QUARK".equals(provider)
                            && hasMovieProviderResource(discovery.getMovieId(), provider))
                    || hasMovieTransferTask(discovery.getMovieId(), provider)) {
                continue;
            }
            if (ensureTransferTask(discovery.getId())) {
                scheduledMovies.add(movieProvider);
                created++;
                if (created >= effectiveLimit) {
                    break;
                }
            }
        }
        return created;
    }

    private boolean hasTransferTask(ResourceDiscoveryResult discovery, String provider) {
        String urlHash = firstText(discovery.getOriginalUrlHash(),
                ResourceHubHashUtils.sha256(discovery.getOriginalUrl()));
        if ("XUNLEI".equals(provider)) {
            return xunleiTransferTaskService != null && xunleiTransferTaskService.count(
                    new QueryWrapper<XunleiTransferTask>()
                            .and(query -> query.eq("discovery_result_id", discovery.getId())
                                    .or(nested -> nested.eq("movie_id", discovery.getMovieId())
                                            .eq("original_url_hash", urlHash)))) > 0;
        }
        if ("BAIDU".equals(provider)) {
            return baiduTransferTaskService != null && baiduTransferTaskService.count(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                    .eq("movie_id", discovery.getMovieId()).eq("original_url_hash", urlHash)) > 0;
        }
        if (!"QUARK".equals(provider)) return false;
        return quarkTransferTaskService.count(new QueryWrapper<QuarkTransferTask>()
                .and(query -> query.eq("discovery_result_id", discovery.getId())
                        .or(nested -> nested.eq("movie_id", discovery.getMovieId())
                                .eq("original_url_hash", urlHash)))) > 0;
    }

    private boolean hasMovieProviderResource(String movieId, String provider) {
        return resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("provider", provider)
                .eq("type", "DISK")
                .eq("status", "ACTIVE")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status").or().ne("link_status", "INVALID"))) > 0;
    }

    public static QueryWrapper<ResourceLink> manualOrigins(String movieId) {
        return new QueryWrapper<ResourceLink>().eq("movie_id", movieId).eq("source", MANUAL_SOURCE)
                .eq("type", "DISK").eq("provider", "QUARK").eq("link_status", "NORMAL")
                .eq("status", "ACTIVE").isNull("deleted_at").eq("audit_status", 1)
                .apply("COALESCE(report_count, 0) = 0 AND COALESCE(last_check_error, '') = ''")
                .apply("REGEXP_LIKE(url, '^https://pan[.]quark[.]cn/s/[a-zA-Z0-9_-]+([?][^[:space:]#]*)?$', 'c')");
    }

    private DiscoveredResource manualCandidate(ResourceLink link) {
        DiscoveredResource candidate = new DiscoveredResource();
        candidate.setSource(MANUAL_SOURCE);
        candidate.setSourceRef(link.getId().toString());
        candidate.setProvider(link.getProvider());
        candidate.setTitle(link.getName());
        candidate.setUrl(link.getUrl());
        candidate.setCode(link.getCode());
        return candidate;
    }

    private DiscoveryFetch discover(DiscoveryPayload payload, MovieMetadata movie) {
        String source = payload.source().toUpperCase();
        if (MANUAL_SOURCE.equals(source)) {
            if (!payload.deferTransfer() || !movie.getId().equals(payload.movieId())
                    || !"ACTIVE".equals(movie.getStatus()) || movie.getDeletedAt() != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请重新选择影片后查看手工链接");
            }
            var origins = resourceLinkService.list(manualOrigins(movie.getId())
                    .orderByDesc("updated_at", "id").last("LIMIT " + payload.maxResults()));
            return new DiscoveryFetch(origins.stream().filter(link -> movie.getId().equals(link.getMovieId()))
                    .map(this::manualCandidate).toList(), false);
        }
        if (payload.telegramOnly()) {
            if (!resourceHubProperties.getPansou().isTelegramFallbackEnabled()) return new DiscoveryFetch(List.of(), false);
            Set<String> providers = new LinkedHashSet<>();
            for (String provider : List.of("QUARK", "XUNLEI", "BAIDU")) {
                if (requestsProvider(payload, provider) && isDiscoveryProviderEnabled(payload, provider)) providers.add(provider);
            }
            return new DiscoveryFetch(providers.isEmpty() ? List.of()
                    : panSouClient.searchTelegram(resolveKeyword(payload, movie), providers, payload.maxResults()), false);
        }
        if ("GYING".equals(source)) {
            return new DiscoveryFetch(scoped(gyingSourceWorkflowService.discoverResources(movie, payload.maxResults()), payload, movie), true);
        }
        if ("AUTO".equals(source) || "QQ_BOT".equals(source) || "PANSOU".equals(source)
                || isOriginalLinkDiscovery(payload)) {
            boolean interactive = isInteractiveDiscovery(payload);
            boolean runGying = !"PANSOU".equals(source) && !payload.skipGying()
                    && resourceHubProperties.getGying().isDiscoveryEnabled();
            String keyword = resolveKeyword(payload, movie);
            List<DiscoveredResource> gying = List.of();
            List<DiscoveredResource> quark = List.of();
            List<DiscoveredResource> xunlei = List.of();
            List<DiscoveredResource> baidu = List.of();
            List<DiscoveredResource> guangya = List.of();
            RuntimeException failure = null;
            if (interactive) {
                boolean runQuark = requestsProvider(payload, "QUARK") && isDiscoveryProviderEnabled(payload, "QUARK");
                boolean runXunlei = requestsProvider(payload, "XUNLEI") && isDiscoveryProviderEnabled(payload, "XUNLEI");
                boolean runBaidu = requestsProvider(payload, "BAIDU") && isDiscoveryProviderEnabled(payload, "BAIDU");
                boolean runGuangya = guangyaSettings.isEnabled() && requestsProvider(payload, "GUANGYA");
                int enabledCount = (runGying ? 1 : 0) + (runQuark ? 1 : 0) + (runXunlei ? 1 : 0)
                        + (runBaidu ? 1 : 0) + (runGuangya ? 1 : 0);
                boolean parallel = enabledCount > 1;
                CompletableFuture<ProviderOutcome> gyingFuture = runGying
                        ? runProvider(parallel, () -> gyingSourceWorkflowService.discoverOriginalResources(movie, payload.maxResults()))
                        : null;
                CompletableFuture<ProviderOutcome> quarkFuture = runQuark
                        ? runProvider(parallel, () -> panSouClient.searchQuark(keyword, payload.maxResults()))
                        : null;
                CompletableFuture<ProviderOutcome> xunleiFuture = runXunlei
                        ? runProvider(parallel, () -> panSouClient.searchClouds(keyword, Set.of("XUNLEI"), payload.maxResults()))
                        : null;
                CompletableFuture<ProviderOutcome> baiduFuture = runBaidu
                        ? runProvider(parallel, () -> panSouClient.searchClouds(keyword, Set.of("BAIDU"), payload.maxResults()))
                        : null;
                CompletableFuture<ProviderOutcome> guangyaFuture = runGuangya
                        ? runProvider(parallel, () -> panSouClient.searchClouds(keyword, Set.of("GUANGYA"), payload.maxResults()))
                        : null;
                ProviderOutcome gyingOutcome = awaitProvider(gyingFuture);
                ProviderOutcome quarkOutcome = awaitProvider(quarkFuture);
                ProviderOutcome xunleiOutcome = awaitProvider(xunleiFuture);
                ProviderOutcome baiduOutcome = awaitProvider(baiduFuture);
                ProviderOutcome guangyaOutcome = awaitProvider(guangyaFuture);
                gying = scoped(gyingOutcome.items(), payload, movie);
                quark = quarkOutcome.items();
                xunlei = xunleiOutcome.items();
                baidu = baiduOutcome.items();
                guangya = guangyaOutcome.items();
                boolean available = !gying.isEmpty() || quarkOutcome.succeeded() || xunleiOutcome.succeeded()
                        || baiduOutcome.succeeded() || guangyaOutcome.succeeded();
                for (ProviderOutcome outcome : List.of(gyingOutcome, quarkOutcome, xunleiOutcome, baiduOutcome, guangyaOutcome)) {
                    if (outcome.error() != null) failure = outcome.error();
                }
                if (!available && failure != null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "资源来源暂时不可用，请稍后重试");
                }
                List<DiscoveredResource> fallback = mergeProviderResults(
                        mergeProviderResults(quark, xunlei, payload.maxResults()), baidu, payload.maxResults());
                fallback = mergeProviderResults(fallback, guangya, payload.maxResults());
                return new DiscoveryFetch(preferOriginalSourceResults(gying, fallback, payload.maxResults()), failure == null);
            }
            if (runGying) {
                try {
                    gying = gyingSourceWorkflowService.discoverResources(movie, payload.maxResults());
                } catch (RuntimeException error) {
                    failure = error;
                }
            }
            gying = scoped(gying, payload, movie);
            boolean available = !gying.isEmpty();
            boolean runQuark = requestsProvider(payload, "QUARK")
                    && DriveTransferPolicy.allowed(movie, "QUARK")
                    && isDiscoveryProviderEnabled(payload, "QUARK") && !hasProvider(gying, "QUARK");
            boolean runXunlei = requestsProvider(payload, "XUNLEI")
                    && isDiscoveryProviderEnabled(payload, "XUNLEI") && !hasProvider(gying, "XUNLEI");
            boolean runBaidu = requestsProvider(payload, "BAIDU")
                    && isDiscoveryProviderEnabled(payload, "BAIDU") && !hasProvider(gying, "BAIDU");
            int enabledCount = (runQuark ? 1 : 0) + (runXunlei ? 1 : 0) + (runBaidu ? 1 : 0);
            boolean parallel = enabledCount > 1;
            CompletableFuture<ProviderOutcome> quarkFuture = runQuark
                    ? runProvider(parallel, () -> panSouClient.searchQuark(keyword, payload.maxResults()))
                    : null;
            CompletableFuture<ProviderOutcome> xunleiFuture = runXunlei
                    ? runProvider(parallel, () -> panSouClient.searchClouds(keyword, Set.of("XUNLEI"), payload.maxResults()))
                    : null;
            CompletableFuture<ProviderOutcome> baiduFuture = runBaidu
                    ? runProvider(parallel, () -> panSouClient.searchClouds(keyword, Set.of("BAIDU"), payload.maxResults()))
                    : null;
            ProviderOutcome quarkOutcome = awaitProvider(quarkFuture);
            ProviderOutcome xunleiOutcome = awaitProvider(xunleiFuture);
            ProviderOutcome baiduOutcome = awaitProvider(baiduFuture);
            quark = quarkOutcome.items();
            xunlei = xunleiOutcome.items();
            baidu = baiduOutcome.items();
            available = available || quarkOutcome.succeeded() || xunleiOutcome.succeeded() || baiduOutcome.succeeded();
            for (ProviderOutcome outcome : List.of(quarkOutcome, xunleiOutcome, baiduOutcome)) {
                if (outcome.error() != null) failure = outcome.error();
            }
            if (!available && failure != null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "资源来源暂时不可用，请稍后重试");
            }
            // Keep good results even when another provider's supplemental query fails.
            List<DiscoveredResource> fallback = mergeProviderResults(
                    mergeProviderResults(quark, xunlei, payload.maxResults()), baidu, payload.maxResults());
            return new DiscoveryFetch(mergeProviderResults(gying, fallback, payload.maxResults()), failure == null);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported discovery source");
    }

    private CompletableFuture<ProviderOutcome> runProvider(boolean parallel, Supplier<List<DiscoveredResource>> supplier) {
        Supplier<ProviderOutcome> task = () -> {
            try {
                List<DiscoveredResource> result = supplier.get();
                return new ProviderOutcome(result == null ? List.of() : result, true, null);
            } catch (RuntimeException error) {
                return new ProviderOutcome(List.of(), false, error);
            }
        };
        return parallel ? CompletableFuture.supplyAsync(task, discoveryExecutor) : CompletableFuture.completedFuture(task.get());
    }

    private ProviderOutcome awaitProvider(CompletableFuture<ProviderOutcome> future) {
        if (future == null) return ProviderOutcome.SKIPPED;
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ProviderOutcome(List.of(), false, new IllegalStateException("Discovery provider interrupted", interrupted));
        } catch (Exception error) {
            Throwable cause = error.getCause();
            RuntimeException runtime = cause instanceof RuntimeException re ? re : new IllegalStateException("Discovery provider failed", error);
            return new ProviderOutcome(List.of(), false, runtime);
        }
    }

    private record ProviderOutcome(List<DiscoveredResource> items, boolean succeeded, RuntimeException error) {
        private static final ProviderOutcome SKIPPED = new ProviderOutcome(List.of(), false, null);
    }

    private List<DiscoveredResource> preferOriginalSourceResults(
            List<DiscoveredResource> gying, List<DiscoveredResource> fallback, int maxResults) {
        Map<String, DiscoveredResource> merged = new LinkedHashMap<>();
        int fallbackReserve = fallback == null || fallback.isEmpty() ? 0 : Math.min(3, Math.max(maxResults - 1, 0));
        int preferredLimit = maxResults - fallbackReserve;
        for (int index = 0; gying != null && index < gying.size() && merged.size() < preferredLimit; index++) {
            addProviderResult(merged, gying, index, preferredLimit);
        }
        for (int index = 0; fallback != null && index < fallback.size() && merged.size() < maxResults; index++) {
            addProviderResult(merged, fallback, index, maxResults);
        }
        for (int index = 0; gying != null && index < gying.size() && merged.size() < maxResults; index++) {
            addProviderResult(merged, gying, index, maxResults);
        }
        return List.copyOf(merged.values());
    }

    private List<DiscoveredResource> mergeProviderResults(
            List<DiscoveredResource> quark,
            List<DiscoveredResource> xunlei,
            int maxResults) {
        Map<String, DiscoveredResource> merged = new LinkedHashMap<>();
        int rounds = Math.max(quark == null ? 0 : quark.size(), xunlei == null ? 0 : xunlei.size());
        for (int index = 0; index < rounds && merged.size() < maxResults; index++) {
            addProviderResult(merged, quark, index, maxResults);
            addProviderResult(merged, xunlei, index, maxResults);
        }
        return merged.values().stream().limit(maxResults).toList();
    }

    private boolean hasProvider(List<DiscoveredResource> resources, String provider) {
        return resources != null && resources.stream().anyMatch(resource -> resource != null
                && provider.equalsIgnoreCase(resource.getProvider()));
    }

    private void addProviderResult(
            Map<String, DiscoveredResource> merged,
            List<DiscoveredResource> resources,
            int index,
            int maxResults) {
        if (resources == null || index >= resources.size() || merged.size() >= maxResults) {
            return;
        }
        DiscoveredResource item = resources.get(index);
        if (item != null && hasText(item.getUrl())) {
            merged.putIfAbsent(item.getUrl(), item);
        }
    }

    private LinkCheckResult checkSourceLink(DiscoveredResource resource) {
        String url = resource == null ? null : resource.getUrl();
        try {
            if (resource != null && "BAIDU".equalsIgnoreCase(resource.getProvider())) {
                // Validate the fixed host locally; the selected file tree is checked by the account client.
                BaiduWebClient.normalizeShareUrl(url, resource.getCode());
                return new LinkCheckResult(url, false, false, "Baidu transfer performs authoritative validation");
            }
            return panSouClient.checkLink(resource);
        } catch (Exception ignored) {
            return new LinkCheckResult(url, false, false, "Source link validation unavailable");
        }
    }

    private ResourceDiscoveryResult saveDiscovery(
            ResourceHubTask task,
            MovieMetadata movie,
            DiscoveredResource resource,
            String urlHash,
            String status,
            LocalDateTime now,
            boolean originalLinksOnly) {
        ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        discovery.setTaskId(task.getId());
        discovery.setMovieId(movie.getId());
        discovery.setSource(originalLinksOnly ? ORIGINAL_LINK_SOURCE
                : trim(firstText(resource.getSource(), task.getSource(), "PANSOU"), 30));
        discovery.setSourceRef(trim(originalLinksOnly
                ? "ORIGINAL:" + firstText(resource.getSource(), "PANSOU").toUpperCase(java.util.Locale.ROOT)
                        + ":" + (resource.getSourceRef() == null ? "" : resource.getSourceRef())
                : resource.getSourceRef(), 100));
        discovery.setTitle(trim(firstText(resource.getTitle(), movie.getTitleCn(), movie.getTitleEn()), 255));
        discovery.setProvider(trim(firstText(resource.getProvider(), "QUARK"), 30).toUpperCase());
        discovery.setResourceType("DISK");
        discovery.setOriginalUrl(resource.getUrl());
        discovery.setOriginalUrlHash(urlHash);
        discovery.setCode(com.gying.movie.utils.ShareCodeUtils.sanitize(resource.getCode()));
        discovery.setConfidence(BigDecimal.valueOf(80));
        discovery.setStatus(status);
        discovery.setCreatedAt(now);
        discovery.setUpdatedAt(now);
        discoveryResultService.save(discovery);
        return discovery;
    }

    private boolean createTransferTask(
            MovieMetadata movie,
            ResourceDiscoveryResult discovery,
            DiscoveredResource resource,
            String urlHash,
            LocalDateTime now) {
        if (BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                || isInteractiveDiscovery(discovery)
                || !DriveTransferPolicy.allowed(movie, resource.getProvider())
                || !resourceHubProperties.isDriveShareTransferEnabled(resource.getProvider())
                || hasMovieTransferTask(discovery.getMovieId(), resource.getProvider())) {
            return false;
        }
        if ("XUNLEI".equalsIgnoreCase(resource.getProvider())) {
            XunleiTransferTask transfer = new XunleiTransferTask();
            transfer.setDiscoveryResultId(discovery.getId()); transfer.setMovieId(discovery.getMovieId());
            transfer.setOriginalUrl(resource.getUrl()); transfer.setOriginalUrlHash(urlHash); transfer.setStatus("PENDING");
            transfer.setAttempts(0); transfer.setCreatedAt(now); transfer.setUpdatedAt(now); xunleiTransferTaskService.save(transfer); return true;
        }
        if ("BAIDU".equalsIgnoreCase(resource.getProvider())) {
            return baiduTransferTaskService != null && saveBaiduTask(discovery, urlHash, now);
        }
        if (!"QUARK".equalsIgnoreCase(resource.getProvider())) return false;
        QuarkTransferTask transfer = new QuarkTransferTask();
        transfer.setDiscoveryResultId(discovery.getId());
        transfer.setMovieId(discovery.getMovieId());
        transfer.setOriginalUrl(resource.getUrl());
        transfer.setOriginalUrlHash(urlHash);
        transfer.setStatus("PENDING");
        transfer.setAttempts(0);
        transfer.setCreatedAt(now);
        transfer.setUpdatedAt(now);
        quarkTransferTaskService.save(transfer);
        return true;
    }

    private boolean hasMovieTransferTask(String movieId, String provider) {
        if ("XUNLEI".equalsIgnoreCase(provider) && xunleiTransferTaskService != null) return xunleiTransferTaskService.count(new QueryWrapper<XunleiTransferTask>()
                .eq("movie_id", movieId).in("status", List.of("PENDING", "RUNNING", "SUBMITTED", "WAITING_SHARE"))) > 0;
        if ("BAIDU".equalsIgnoreCase(provider)) return baiduTransferTaskService != null
                && baiduTransferTaskService.count(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT).eq("movie_id", movieId)
                    .in("status", List.of("PENDING", "RUNNING", "WAITING_TRANSFER", "WAITING_SHARE", "ACTION_REQUIRED", "REVIEW_REQUIRED"))) > 0;
        if (!"QUARK".equalsIgnoreCase(provider)) return false;
        return quarkTransferTaskService.count(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", movieId)
                .in("status", List.of("PENDING", "RUNNING", "SUBMITTED"))) > 0;
    }


    private boolean saveBaiduTask(ResourceDiscoveryResult discovery, String urlHash, LocalDateTime now) {
        if (BaiduTemporaryScope.isTemporaryDiscovery(discovery) || isInteractiveDiscovery(discovery)) return false;
        BaiduWebClient.normalizeShareUrl(discovery.getOriginalUrl(), discovery.getCode());
        var transfer = new BaiduTransferTask();
        transfer.setScopeKey(BaiduTemporaryScope.PERMANENT);
        transfer.setMovieId(discovery.getMovieId()); transfer.setDiscoveryResultId(discovery.getId());
        transfer.setOriginalUrl(discovery.getOriginalUrl()); transfer.setOriginalUrlHash(urlHash);
        transfer.setStatus("PENDING"); transfer.setPhase("NEW"); transfer.setAttempts(0);
        transfer.setCreatedAt(now); transfer.setUpdatedAt(now);
        try { return baiduTransferTaskService.save(transfer); }
        catch (org.springframework.dao.DuplicateKeyException raced) {
            return baiduTransferTaskService.count(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                    .eq("movie_id", discovery.getMovieId()).eq("original_url_hash", urlHash)) > 0;
        }
    }

    /** Previous searches are not saves. A usable local share of the same source is. */
    public static QueryWrapper<ResourceLink> savedSelection(String movieId, String sourceHash, String sourceUrl) {
        return new QueryWrapper<ResourceLink>()
                .eq("movie_id", movieId)
                .and(q -> q.eq("url_hash", sourceHash)
                        .or().apply("BINARY url = BINARY {0}", sourceUrl)
                        .or().apply("BINARY source_url = BINARY {0}", sourceUrl))
                .exists("SELECT 1 " + SocialPublishingService.VERIFIED_RESOURCES + " AND rl.id = resource_link.id");
    }

    private boolean isDuplicate(String movieId, String urlHash, String url) {
        long existingLinks = resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url_hash", urlHash)
                .isNull("deleted_at")
                .eq("status", "ACTIVE"));
        if (existingLinks > 0) {
            return true;
        }
        return resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url", url)
                .isNull("deleted_at")
                .eq("status", "ACTIVE")) > 0;
    }

    private void markResourceStatus(MovieMetadata movie, String resourceStatus, LocalDateTime now) {
        if (movie == null || !hasText(resourceStatus) || resourceStatus.equalsIgnoreCase(movie.getResourceStatus())) {
            return;
        }
        movie.setResourceStatus(resourceStatus);
        movie.setUpdatedAt(now);
        movieService.updateById(movie);
    }

    private void refreshResourceStatus(MovieMetadata movie, LocalDateTime now) {
        long activeResources = resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movie.getId())
                .eq("status", "ACTIVE")
                .eq("type", "DISK")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status").or().ne("link_status", "INVALID")));
        markResourceStatus(movie, activeResources > 0 ? "AVAILABLE" : "TRAILER", now);
    }

    private DiscoveryPayload normalizePayload(ResourceDiscoveryRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "movieId or movieTitle is required");
        }
        String movieId = resolveMovieId(request);
        String source = hasText(request.getSource()) ? request.getSource().trim().toUpperCase() : "AUTO";
        if (MANUAL_SOURCE.equals(source)) {
            if (!Boolean.TRUE.equals(request.getDeferTransfer()) || !movieId.equals(request.getMovieId())
                    || hasText(request.getKeyword())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请按影片编号查看手工链接并单独选择版本");
            }
        } else if (!Set.of("AUTO", "QQ_BOT", "GYING", "PANSOU", ORIGINAL_LINK_SOURCE).contains(source)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported discovery source");
        }
        int maxResults = Math.min(Math.max(request.getMaxResults() == null
                ? DEFAULT_MAX_RESULTS
                : request.getMaxResults(), 1), (isOriginalLinkSource(source) || "QQ_BOT".equals(source)) ? 300 : MAX_RESULTS_LIMIT);
        String keyword = hasText(request.getKeyword()) ? request.getKeyword().trim() : null;
        return new DiscoveryPayload(
                movieId,
                keyword,
                source,
                maxResults,
                isOriginalLinkSource(source) || "QQ_BOT".equals(source) || Boolean.TRUE.equals(request.getDeferTransfer()),
                normalizeProviders(request.getProviders(), isOriginalLinkSource(source) || "QQ_BOT".equals(source)),
                Boolean.TRUE.equals(request.getSkipGying()),
                (isOriginalLinkSource(source) || "QQ_BOT".equals(source)) && Boolean.TRUE.equals(request.getTelegramOnly()));
    }

    private List<String> normalizeProviders(List<String> values, boolean interactive) {
        if (values == null) return List.of();
        if (values.isEmpty() || values.size() > (interactive ? 4 : 3) || values.stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid provider scope");
        }
        List<String> normalized = values.stream().map(value -> value.trim().toUpperCase(java.util.Locale.ROOT)).distinct().toList();
        if (normalized.stream().anyMatch(value -> !(interactive ? Set.of("QUARK", "XUNLEI", "BAIDU", "GUANGYA") : Set.of("QUARK", "XUNLEI", "BAIDU")).contains(value))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported provider scope");
        }
        return normalized;
    }

    private boolean isDiscoveryProviderEnabled(DiscoveryPayload payload, String provider) {
        if ("GUANGYA".equalsIgnoreCase(provider)) return guangyaSettings.isEnabled() && isInteractiveDiscovery(payload);
        return isInteractiveDiscovery(payload) ? resourceHubProperties.isDriveDiscoveryEnabled(provider)
                : resourceHubProperties.isDriveShareCollectionEnabled(provider);
    }

    private boolean requestsProvider(DiscoveryPayload payload, String provider) {
        return payload.providers().isEmpty() || payload.providers().contains(
                provider == null ? "" : provider.trim().toUpperCase(java.util.Locale.ROOT));
    }

    private List<DiscoveredResource> scoped(List<DiscoveredResource> resources, DiscoveryPayload payload, MovieMetadata movie) {
        return resources == null ? List.of() : resources.stream().filter(
                resource -> resource != null && requestsProvider(payload, resource.getProvider())
                        && (isInteractiveDiscovery(payload) || DriveTransferPolicy.allowed(movie, resource.getProvider()))).toList();
    }

    static boolean isOriginalLinkSource(String source) {
        return ORIGINAL_LINK_SOURCE.equalsIgnoreCase(source == null ? "" : source.trim());
    }

    private boolean isInteractiveDiscovery(DiscoveryPayload payload) {
        return payload != null && (isOriginalLinkSource(payload.source()) || "QQ_BOT".equalsIgnoreCase(payload.source()));
    }

    private boolean isOriginalLinkDiscovery(DiscoveryPayload payload) {
        return payload != null && isOriginalLinkSource(payload.source());
    }

    private boolean isInteractiveDiscovery(ResourceDiscoveryResult discovery) {
        if (discovery == null) return false;
        if (isOriginalLinkSource(discovery.getSource()) || "QQ_BOT".equalsIgnoreCase(discovery.getSource())) return true;
        ResourceHubTask origin = discovery.getTaskId() == null ? null : taskService.getById(discovery.getTaskId());
        return origin != null && (isOriginalLinkSource(origin.getSource()) || "QQ_BOT".equalsIgnoreCase(origin.getSource()));
    }

    private String resolveMovieId(ResourceDiscoveryRequest request) {
        if (hasText(request.getMovieId())) {
            String movieId = request.getMovieId().trim();
            if (movieService.getById(movieId) != null) {
                return movieId;
            }
            MovieMetadata byText = findMovieByText(movieId);
            if (byText != null) {
                return byText.getId();
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found: " + movieId);
        }

        String text = firstText(request.getMovieTitle(), request.getKeyword());
        if (!hasText(text)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "movieId or movieTitle is required");
        }
        MovieMetadata movie = findMovieByText(text);
        if (movie == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found: " + text);
        }
        return movie.getId();
    }

    private MovieMetadata findMovieByText(String value) {
        String text = value == null ? null : value.trim();
        if (!hasText(text)) {
            return null;
        }
        MovieMetadata exact = movieService.getOne(new QueryWrapper<MovieMetadata>()
                .eq("status", "ACTIVE")
                .and(w -> w.eq("id", text)
                        .or().eq("title_cn", text)
                        .or().eq("title_en", text)
                        .or().eq("series_name", text))
                .orderByDesc("popularity")
                .orderByAsc("season")
                .last("LIMIT 1"), false);
        if (exact != null) {
            return exact;
        }
        return movieService.getOne(new QueryWrapper<MovieMetadata>()
                .eq("status", "ACTIVE")
                .and(w -> w.like("title_cn", text)
                        .or().like("title_en", text)
                        .or().like("series_name", text)
                        .or().like("aliases", text))
                .orderByDesc("popularity")
                .orderByAsc("season")
                .last("LIMIT 1"), false);
    }

    private DiscoveryPayload readPayload(ResourceHubTask task) {
        if (!hasText(task.getPayload())) {
            return new DiscoveryPayload(
                    task.getMovieId(),
                    task.getKeyword(),
                    task.getSource(),
                    DEFAULT_MAX_RESULTS,
                    isOriginalLinkSource(task.getSource()) || "QQ_BOT".equalsIgnoreCase(task.getSource()), List.of(), false, false);
        }
        try {
            Map<String, Object> payload = objectMapper.readValue(task.getPayload(),
                    new TypeReference<Map<String, Object>>() {
                    });
            String movieId = (String) payload.get("movieId");
            String movieTitle = (String) payload.get("movieTitle");
            String keyword = (String) payload.get("keyword");
            String source = (String) payload.get("source");
            int maxResults = payload.get("maxResults") instanceof Number number
                    ? number.intValue()
                    : DEFAULT_MAX_RESULTS;
            ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
            request.setMovieId(movieId);
            request.setMovieTitle(movieTitle);
            request.setKeyword(keyword);
            request.setSource(isOriginalLinkSource(task.getSource()) ? ORIGINAL_LINK_SOURCE
                    : "QQ_BOT".equalsIgnoreCase(task.getSource()) ? "QQ_BOT" : source);
            request.setMaxResults(maxResults);
            request.setDeferTransfer(Boolean.TRUE.equals(payload.get("deferTransfer")));
            request.setSkipGying(Boolean.TRUE.equals(payload.get("skipGying")));
            request.setTelegramOnly(Boolean.TRUE.equals(payload.get("telegramOnly")));
            if (payload.containsKey("providers")) {
                if (!(payload.get("providers") instanceof List<?> values)
                        || values.stream().anyMatch(value -> !(value instanceof String))) {
                    throw new IllegalArgumentException("Invalid provider scope");
                }
                request.setProviders(values.stream().map(String.class::cast).toList());
            }
            return normalizePayload(request);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid discovery task payload");
        }
    }

    private String writePayload(DiscoveryPayload payload) {
        try {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("movieId", payload.movieId());
            value.put("keyword", payload.keyword());
            value.put("source", payload.source());
            value.put("maxResults", payload.maxResults());
            value.put("deferTransfer", payload.deferTransfer());
            if (!payload.providers().isEmpty()) value.put("providers", payload.providers());
            if (payload.skipGying()) value.put("skipGying", true);
            if (payload.telegramOnly()) value.put("telegramOnly", true);
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize task payload", e);
        }
    }

    private String resolveKeyword(DiscoveryPayload payload, MovieMetadata movie) {
        if (hasText(payload.keyword())) {
            return payload.keyword();
        }
        Set<String> candidates = new LinkedHashSet<>();
        addCandidate(candidates, movie.getTitleCn());
        addCandidate(candidates, movie.getTitleEn());
        addCandidate(candidates, movie.getSeriesName());
        String title = candidates.stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Movie has no searchable title"));
        if (movie.getSeason() != null && movie.getSeason() > 0) {
            return SeasonSearchUtils.seasonQualifiedTitle(title, movie.getSeason());
        }
        return movie.getYear() == null ? title : title + " " + movie.getYear();
    }

    private void addCandidate(Set<String> candidates, String value) {
        if (hasText(value)) {
            candidates.add(value.trim());
        }
    }

    private void markRunning(ResourceHubTask task) {
        LocalDateTime now = LocalDateTime.now();
        task.setStatus("RUNNING");
        task.setAttempts(task.getAttempts() == null ? 1 : task.getAttempts() + 1);
        task.setStartedAt(now);
        task.setFinishedAt(null);
        task.setLastError(null);
        task.setUpdatedAt(now);
        taskService.updateById(task);
    }

    private void finishTask(ResourceHubTask task, String status, String error) {
        task.setStatus(status);
        task.setLastError(trim(error, 1000));
        task.setFinishedAt(LocalDateTime.now());
        task.setUpdatedAt(LocalDateTime.now());
        taskService.updateById(task);
    }

    private void ensureEnabled() {
        if (!resourceHubProperties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Resource Hub is disabled");
        }
    }

    private void addError(ResourceDiscoveryRunResult result, String message) {
        if (result.getErrors().size() < 10 && hasText(message)) {
            result.getErrors().add(trim(message, 500));
        }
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

    private String trim(String value, int maxLength) {
        if (!hasText(value)) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record DiscoveryFetch(List<DiscoveredResource> resources, boolean complete) { }

    private record DiscoveryPayload(
            String movieId,
            String keyword,
            String source,
            int maxResults,
            boolean deferTransfer, List<String> providers, boolean skipGying, boolean telegramOnly) {
    }
}
