package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.dto.ResourceHubWorkerResult;
import com.gying.movie.dto.MetadataCrawlRange;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.dto.TmdbSyncResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IGyingMetadataSyncService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceHubConfigService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceHubWorkerService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.ITmdbMetadataSyncService;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.utils.BaiduTemporaryScope;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

@Service
public class ResourceHubWorkerServiceImpl implements IResourceHubWorkerService {

    private static final int MAX_TASK_LIMIT = 20;
    private static final ObjectMapper CHECKPOINT_MAPPER = new ObjectMapper();
    // The unqualified discovery_result_id is the enclosing provider task, shared by all three drive queues.
    static final String SELECTED_TRANSFER = """
            SELECT 1 FROM resource_discovery_result d JOIN resource_hub_task origin ON origin.id = d.task_id
            WHERE d.id = discovery_result_id AND origin.task_type = 'RESOURCE_DISCOVERY'
              AND origin.source IN ('AUTO', 'GYING', 'PANSOU', 'ADMIN_MANUAL')
              AND JSON_EXTRACT(origin.payload, '$.deferTransfer') = TRUE
            """;
    private static final int MAX_QUARK_LIMIT = 20;
    private static final int MAX_PUBLISH_LIMIT = 100;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ResourceHubProperties resourceHubProperties;
    private final IResourceHubTaskService taskService;
    private final ITmdbMetadataSyncService tmdbMetadataSyncService;
    private final IGyingMetadataSyncService gyingMetadataSyncService;
    @Autowired(required = false)
    private TvmazeMetadataSyncService tvmazeMetadataSyncService;
    private final IResourceDiscoveryService resourceDiscoveryService;
    private final IQuarkTransferRunnerService quarkTransferRunnerService;
    private final IXunleiTransferRunnerService xunleiTransferRunnerService;
    private final IResourceHubPublishService resourceHubPublishService;
    private final IResourceHubConfigService resourceHubConfigService;
    private final GyingSourceWorkflowService gyingSourceWorkflowService;
    private final IResourceLinkService resourceLinkService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IXunleiTransferTaskService xunleiTransferTaskService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final XunleiClient xunleiClient;
    @Autowired(required = false)
    private com.gying.movie.service.IMovieMetadataService movieService;
    @Autowired(required = false)
    private com.gying.movie.service.IBaiduTransferTaskService baiduTransferTaskService;
    @Autowired(required = false)
    private com.gying.movie.service.IBaiduTransferRunnerService baiduTransferRunnerService;

    @Autowired
    public ResourceHubWorkerServiceImpl(
            ResourceHubProperties resourceHubProperties,
            IResourceHubTaskService taskService,
            ITmdbMetadataSyncService tmdbMetadataSyncService,
            IGyingMetadataSyncService gyingMetadataSyncService,
            IResourceDiscoveryService resourceDiscoveryService,
            IQuarkTransferRunnerService quarkTransferRunnerService,
            IXunleiTransferRunnerService xunleiTransferRunnerService,
            IResourceHubPublishService resourceHubPublishService,
            IResourceHubConfigService resourceHubConfigService,
            GyingSourceWorkflowService gyingSourceWorkflowService,
            IResourceLinkService resourceLinkService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            IResourceDiscoveryResultService discoveryResultService,
            XunleiClient xunleiClient) {
        this.resourceHubProperties = resourceHubProperties;
        this.taskService = taskService;
        this.tmdbMetadataSyncService = tmdbMetadataSyncService;
        this.gyingMetadataSyncService = gyingMetadataSyncService;
        this.resourceDiscoveryService = resourceDiscoveryService;
        this.quarkTransferRunnerService = quarkTransferRunnerService;
        this.xunleiTransferRunnerService = xunleiTransferRunnerService;
        this.resourceHubPublishService = resourceHubPublishService;
        this.resourceHubConfigService = resourceHubConfigService;
        this.gyingSourceWorkflowService = gyingSourceWorkflowService;
        this.resourceLinkService = resourceLinkService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.xunleiTransferTaskService = xunleiTransferTaskService;
        this.discoveryResultService = discoveryResultService;
        this.xunleiClient = xunleiClient;
    }

    @Override
    public ResourceHubWorkerResult runOnce() {
        return runOnce(false);
    }

    @Override
    public ResourceHubWorkerResult runOnce(boolean force) {
        resourceHubConfigService.refreshProperties();
        ResourceHubWorkerResult result = baseResult(force);
        if (!resourceHubProperties.isEnabled()) {
            return skip(result, "Resource Hub is disabled");
        }
        if (!force && !resourceHubProperties.getWorker().isEnabled()) {
            return skip(result, "Resource Hub worker is disabled");
        }
        if (!running.compareAndSet(false, true)) {
            return skip(result, "Resource Hub worker is already running");
        }
        result.setStartedAt(LocalDateTime.now());
        try {
            try {
                enqueueTmdbAutoSyncTasks(result);
            } catch (Exception error) {
                addError(result, "TMDB auto sync: " + error.getClass().getSimpleName());
            }
            try {
                enqueueGyingAutoSyncTasks(result);
            } catch (Exception error) {
                addError(result, "GYING auto sync: " + error.getClass().getSimpleName());
            }
            if (tvmazeMetadataSyncService != null) {
                try {
                    if (tvmazeMetadataSyncService.enqueueAutomatic() != null)
                        result.setMetadataSyncTasksCreated(result.getMetadataSyncTasksCreated() + 1);
                } catch (Exception error) { addError(result, "TVmaze updates: " + error.getClass().getSimpleName()); }
            }
            runDueTasks(result);
            // Scheduled collection is metadata/P2P only. Never drain legacy cloud queues.
            // Weekly GYING charts use their own bounded, individually scheduled workflow.
        } finally {
            result.setFinishedAt(LocalDateTime.now());
            running.set(false);
        }
        return result;
    }

    private void reconcileDiscoveredTransferTasks(ResourceHubWorkerResult result) {
        try {
            resourceDiscoveryService.reconcileDiscoveredTransferTasks(
                    resourceHubProperties.getWorker().getTaskLimit());
        } catch (Exception e) {
            addError(result, "discovery reconciliation: " + e.getMessage());
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void enqueueTmdbAutoSyncTasks(ResourceHubWorkerResult result) {
        ResourceHubProperties.Tmdb tmdb = resourceHubProperties.getTmdb();
        if (!tmdb.isAutoSyncEnabled() || !hasText(tmdb.getApiKey())) {
            return;
        }
        List<String> sources = autoSyncSources(tmdb.getAutoSyncSources());
        if (tmdb.isAutoSyncUpdatesOnly()) {
            enqueueUpdates("TMDB", sources, tmdb.getAutoSyncIntervalHours(), result); return;
        }
        if (sources.isEmpty() || hasActiveMetadataSyncTask(sources)) {
            return;
        }
        ResourceHubTask latestTask = latestMetadataSyncTask(sources);
        LocalDateTime since = LocalDateTime.now().minusHours(Math.max(tmdb.getAutoSyncIntervalHours(), 1));
        if (latestTask != null && latestTask.getCreatedAt() != null && !latestTask.getCreatedAt().isBefore(since)) {
            return;
        }
        String previousSource = latestTask == null ? null : latestTask.getKeyword();
        for (int checked = 0; checked < sources.size(); checked++) {
            String source = nextAutoSyncSource(sources, previousSource);
            try {
                if (tmdbMetadataSyncService.enqueueAutomatic(source) != null) {
                    result.setMetadataSyncTasksCreated(result.getMetadataSyncTasksCreated() + 1);
                    return;
                }
            } catch (Exception e) {
                addError(result, "tmdb auto sync " + source + ": " + e.getMessage());
                return;
            }
            previousSource = source;
        }
    }

    public ResourceHubWorkerServiceImpl(ResourceHubProperties p, IResourceHubTaskService t,
            ITmdbMetadataSyncService tm, IGyingMetadataSyncService gm, IResourceDiscoveryService d,
            IQuarkTransferRunnerService q, IResourceHubPublishService pub, IResourceHubConfigService c) {
        this(p, t, tm, gm, d, q, null, pub, c, null, null, null, null, null, null);
    }

    public ResourceHubWorkerServiceImpl(ResourceHubProperties p, IResourceHubTaskService t,
            ITmdbMetadataSyncService tm, IGyingMetadataSyncService gm, IResourceDiscoveryService d,
            IQuarkTransferRunnerService q, IXunleiTransferRunnerService xl,
            IResourceHubPublishService pub, IResourceHubConfigService c) {
        this(p, t, tm, gm, d, q, xl, pub, c, null, null, null, null, null, null);
    }

    @Override
    public Map<String, Object> retryDiscoveredTransfers(boolean force) {
        if (!force) {
            return skippedRetry(new LinkedHashMap<>(), "Automatic legacy transfers disabled; use weekly charts");
        }
        resourceHubConfigService.refreshProperties();
        ResourceHubProperties.Worker worker = resourceHubProperties.getWorker();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", resourceHubProperties.isEnabled() && (force || worker.isEnabled()));
        if (!resourceHubProperties.isEnabled()) return skippedRetry(result, "Resource Hub is disabled");
        if (!force && !worker.isEnabled()) return skippedRetry(result, "Resource Hub worker is disabled");
        if (!worker.isDiscoveredRetryEnabled()) return skippedRetry(result, "Discovered transfer retry is disabled");
        if (discoveryResultService == null) return skippedRetry(result, "Discovery service is unavailable");
        if (!running.compareAndSet(false, true)) return skippedRetry(result, "Resource Hub worker is already running");
        try {
            int limit = clamp(worker.getDiscoveredRetryLimit(), 1, 100);
            if (resourceDiscoveryService != null) {
                try {
                    resourceDiscoveryService.reconcileDiscoveredTransferTasks(limit);
                } catch (Exception error) {
                    result.put("reconcileError", trim(error.getMessage(), 500));
                }
            }
            List<String> runnableProviders = java.util.Arrays.stream(com.gying.movie.config.CloudDriveProvider.values())
                    .map(Enum::name).filter(resourceHubProperties::isDriveTransferEnabled).toList();
            if (runnableProviders.isEmpty()) return skippedRetry(result, "所有网盘转存均已关闭");
            List<ResourceDiscoveryResult> rawDiscoveries = discoveryResultService.list(ResourceDiscoveryServiceImpl.automaticDiscoveries()
                    .in("provider", runnableProviders)
                    .orderByAsc("updated_at").last("LIMIT " + limit));
            Map<Long, ResourceDiscoveryResult> uniqueDiscoveries = new LinkedHashMap<>();
            if (rawDiscoveries != null) {
                for (ResourceDiscoveryResult discovery : rawDiscoveries) {
                    if (discovery != null && !BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                            && !excludedFromBatchRetry(discovery) && discovery.getId() != null) {
                        uniqueDiscoveries.putIfAbsent(discovery.getId(), discovery);
                    }
                }
            }
            List<ResourceDiscoveryResult> discoveries = new ArrayList<>(uniqueDiscoveries.values());
            boolean hasXunlei = discoveries.stream().anyMatch(d -> "XUNLEI".equalsIgnoreCase(d.getProvider()));
            if (hasXunlei && (xunleiClient == null || !xunleiClient.hasUsableAuthorization())) {
                result.put("status", "SKIPPED");
                result.put("reason", "Xunlei authorization is expired or unavailable");
                result.put("checked", discoveries.size());
                return result;
            }
            int succeeded = 0, failed = 0, skipped = 0;
            List<Map<String, Object>> items = new ArrayList<>();
            for (ResourceDiscoveryResult discovery : discoveries) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("discoveryResultId", discovery.getId());
                try {
                    String provider = discovery.getProvider() == null ? "" : discovery.getProvider().toUpperCase();
                    if (!resourceHubProperties.isDriveTransferEnabled(provider)) {
                        skipped++; item.put("status", "SKIPPED"); item.put("reason", "该网盘转存已关闭");
                        items.add(item); continue;
                    }
                    boolean hasShare;
                    if ("XUNLEI".equals(provider)) {
                        if (xunleiTransferTaskService == null || xunleiTransferRunnerService == null) throw new IllegalStateException("Xunlei transfer service unavailable");
                        XunleiTransferTask task = findXunleiTransferTask(discovery);
                        if (task == null) { skipped++; item.put("status", "SKIPPED"); item.put("reason", "No Xunlei transfer task"); items.add(item); continue; }
                        resetFailedXunleiTask(task);
                        xunleiTransferRunnerService.submitOne(task.getId());
                        task = xunleiTransferTaskService.getById(task.getId());
                        hasShare = task != null && hasText(task.getShareUrl());
                    } else if ("BAIDU".equals(provider)) {
                        if (baiduTransferTaskService == null || baiduTransferRunnerService == null) {
                            throw new IllegalStateException("Baidu transfer service unavailable");
                        }
                        var task = findBaiduTransferTask(discovery);
                        if (task == null) {
                            skipped++; item.put("status", "SKIPPED"); item.put("reason", "No Baidu transfer task");
                            items.add(item); continue;
                        }
                        if (java.util.Set.of("UNKNOWN", "ACTION_REQUIRED", "REVIEW_REQUIRED", "CANCELED").contains(task.getStatus())) {
                            skipped++; item.put("status", "SKIPPED"); item.put("reason", "Baidu task requires review or account recovery");
                            items.add(item); continue;
                        }
                        if (!resourceHubProperties.isDriveShareEnabled("BAIDU") || !resourceHubProperties.isDriveShareTransferEnabled("BAIDU")) {
                            skipped++; item.put("status", "SKIPPED"); item.put("reason", "Baidu file collection or sharing disabled");
                            items.add(item); continue;
                        }
                        if (hasText(task.getResponsePayload())) {
                            var plan = CHECKPOINT_MAPPER.readValue(task.getResponsePayload(), com.gying.movie.client.BaiduWebClient.TransferPlan.class);
                            if (!com.gying.movie.client.BaiduWebClient.matchesFilePolicy(plan, resourceHubProperties.isDriveVideoEnabled("BAIDU"),
                                    resourceHubProperties.isDriveTorrentEnabled("BAIDU"))) {
                                skipped++; item.put("status", "SKIPPED"); item.put("reason", "Baidu task does not match current file policy");
                                items.add(item); continue;
                            }
                        }
                        QuarkTransferRunResult checked = baiduTransferRunnerService.submitOne(task.getId());
                        task = baiduTransferTaskService.getOne(new QueryWrapper<com.gying.movie.entity.BaiduTransferTask>()
                                .eq("scope_key", BaiduTemporaryScope.PERMANENT).eq("id", task.getId()), false);
                        hasShare = checked.getFailed() == 0 && BaiduTemporaryScope.isPermanent(task)
                                && "SUCCEEDED".equals(task.getStatus()) && hasText(task.getShareUrl());
                    } else if ("QUARK".equals(provider)) {
                        var movie = movieService == null ? null : movieService.getById(discovery.getMovieId());
                        if (!DriveTransferPolicy.allowed(movie, provider)) {
                            skipped++; item.put("status", "SKIPPED");
                            item.put("reason", DriveTransferPolicy.userMessage(movie, provider));
                            items.add(item); continue;
                        }
                        if (quarkTransferTaskService == null) throw new IllegalStateException("Quark transfer service unavailable");
                        QuarkTransferTask task = findQuarkTransferTask(discovery);
                        if (task == null) { skipped++; item.put("status", "SKIPPED"); item.put("reason", "No Quark transfer task"); items.add(item); continue; }
                        resetFailedQuarkTask(task);
                        quarkTransferRunnerService.submitOne(task.getId());
                        task = quarkTransferTaskService.getById(task.getId());
                        hasShare = task != null && hasText(task.getShareUrl());
                    }
                    else {
                        skipped++; item.put("status", "SKIPPED"); item.put("reason", "Unsupported transfer provider");
                        items.add(item); continue;
                    }
                    if (!hasShare) throw new IllegalStateException("Transfer did not create an own share");
                    ResourceHubPublishResult published = resourceHubPublishService.publishDiscovery(discovery.getId());
                    int saved = published.getPublished() + published.getUpdated();
                    if (saved <= 0 || published.getFailed() > 0) throw new IllegalStateException(
                            published.getErrors().isEmpty() ? "Discovery publish failed" : published.getErrors().get(0));
                    if (gyingSourceWorkflowService != null && resourceLinkService != null) {
                        for (Long resourceId : published.getResourceIds()) {
                            ResourceLink link = resourceLinkService.getById(resourceId);
                            if (link != null && !BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(link.getSource())) {
                                gyingSourceWorkflowService.publishResourceToGying(link);
                            }
                        }
                    }
                    item.put("status", "SUCCEEDED"); item.put("published", saved); succeeded++;
                } catch (Exception error) {
                    item.put("status", "FAILED"); item.put("error", trim(error.getMessage(), 500)); failed++;
                }
                items.add(item);
                sleep(worker.getDiscoveredRetryDelayMs());
            }
            result.put("status", "COMPLETED"); result.put("checked", discoveries.size());
            result.put("succeeded", succeeded); result.put("failed", failed); result.put("skipped", skipped); result.put("items", items);
            return result;
        } finally { running.set(false); }
    }

    private Map<String, Object> skippedRetry(Map<String, Object> result, String reason) {
        result.put("status", "SKIPPED"); result.put("reason", reason); return result;
    }

    private com.gying.movie.entity.BaiduTransferTask findBaiduTransferTask(ResourceDiscoveryResult discovery) {
        if (BaiduTemporaryScope.isTemporaryDiscovery(discovery)) return null;
        String hash = hasText(discovery.getOriginalUrlHash()) ? discovery.getOriginalUrlHash()
                : ResourceHubHashUtils.sha256(discovery.getOriginalUrl());
        var task = baiduTransferTaskService.getOne(new QueryWrapper<com.gying.movie.entity.BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                .eq("discovery_result_id", discovery.getId()).orderByDesc("updated_at").last("LIMIT 1"), false);
        if (BaiduTemporaryScope.isPermanent(task)) return task;
        if (!hasText(discovery.getMovieId()) || !hasText(hash)) return null;
        task = baiduTransferTaskService.getOne(new QueryWrapper<com.gying.movie.entity.BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                .eq("movie_id", discovery.getMovieId()).eq("original_url_hash", hash)
                .notExists(SELECTED_TRANSFER)
                .orderByDesc("updated_at").last("LIMIT 1"), false);
        return BaiduTemporaryScope.isPermanent(task) ? task : null;
    }

    private XunleiTransferTask findXunleiTransferTask(ResourceDiscoveryResult discovery) {
        String urlHash = hasText(discovery.getOriginalUrlHash())
                ? discovery.getOriginalUrlHash() : ResourceHubHashUtils.sha256(discovery.getOriginalUrl());
        QueryWrapper<XunleiTransferTask> query = new QueryWrapper<XunleiTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .orderByDesc("updated_at")
                .last("LIMIT 1");
        XunleiTransferTask task = xunleiTransferTaskService.getOne(query, false);
        if (task != null || !hasText(discovery.getMovieId()) || !hasText(urlHash)) return task;
        return xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("movie_id", discovery.getMovieId())
                .eq("original_url_hash", urlHash)
                .notExists(SELECTED_TRANSFER)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private QuarkTransferTask findQuarkTransferTask(ResourceDiscoveryResult discovery) {
        String urlHash = hasText(discovery.getOriginalUrlHash())
                ? discovery.getOriginalUrlHash() : ResourceHubHashUtils.sha256(discovery.getOriginalUrl());
        QueryWrapper<QuarkTransferTask> query = new QueryWrapper<QuarkTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .orderByDesc("updated_at")
                .last("LIMIT 1");
        QuarkTransferTask task = quarkTransferTaskService.getOne(query, false);
        if (task != null || !hasText(discovery.getMovieId()) || !hasText(urlHash)) return task;
        return quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", discovery.getMovieId())
                .eq("original_url_hash", urlHash)
                .notExists(SELECTED_TRANSFER)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private void resetFailedQuarkTask(QuarkTransferTask task) {
        if ("FAILED".equalsIgnoreCase(task.getStatus())) {
            task.setStatus("PENDING"); task.setAttempts(0); task.setLastError(null); task.setUpdatedAt(LocalDateTime.now()); quarkTransferTaskService.updateById(task);
        }
    }

    private void resetFailedXunleiTask(XunleiTransferTask task) {
        if ("FAILED".equalsIgnoreCase(task.getStatus())) {
            task.setStatus("PENDING"); task.setAttempts(0); task.setLastError(null); task.setUpdatedAt(LocalDateTime.now()); xunleiTransferTaskService.updateById(task);
        }
    }

    private void sleep(long ms) {
        if (ms <= 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
    }

    private boolean hasActiveMetadataSyncTask(List<String> sources) {
        return taskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("source", "TMDB")
                .in("keyword", sources)
                .in("status", List.of("PENDING", "RUNNING"))) > 0;
    }

    private void enqueueGyingAutoSyncTasks(ResourceHubWorkerResult result) {
        ResourceHubProperties.Gying gying = resourceHubProperties.getGying();
        if (!gying.isAutoSyncEnabled()) {
            return;
        }
        List<String> sources = gyingAutoSyncSources(gying.getAutoSyncSources()).stream()
                .filter(source -> !gying.isAutoSyncSourcePaused(source)).toList();
        if (gying.isAutoSyncUpdatesOnly()) {
            enqueueUpdates("GYING", sources, gying.getAutoSyncIntervalHours(), result); return;
        }
        if (sources.isEmpty() || hasActiveGyingMetadataSyncTask(sources)) {
            return;
        }
        ResourceHubTask latestTask = latestGyingMetadataSyncTask(sources);
        // The interval configured in the admin page applies to all selected GYING
        // sources, including CSCORE_* sources.  Source rotation already limits
        // each individual catalog to one run per selected-source cycle; do not
        // silently replace the user's configured interval with a hard-coded 72h.
        int intervalHours = Math.max(gying.getAutoSyncIntervalHours(), 1);
        LocalDateTime since = LocalDateTime.now().minusHours(intervalHours);
        if (latestTask != null && latestTask.getCreatedAt() != null && !latestTask.getCreatedAt().isBefore(since)) {
            return;
        }
        String source = nextAutoSyncSource(sources, latestTask == null ? null : latestTask.getKeyword());
        try {
            gyingMetadataSyncService.enqueueAutomatic(source);
            result.setMetadataSyncTasksCreated(result.getMetadataSyncTasksCreated() + 1);
        } catch (Exception error) {
            addError(result, "gying auto sync " + source + ": " + error.getMessage());
        }
    }

    private void enqueueUpdates(String provider, List<String> sources, int configuredHours, ResourceHubWorkerResult result) {
        if (sources.isEmpty()) return;
        var active = updatesQuery(provider).in("status", List.of("PENDING", "RUNNING"));
        if (taskService.count(active) > 0) return;
        ResourceHubTask latest = taskService.getOne(updatesQuery(provider).select("id", "created_at").orderByDesc("created_at")
                .orderByDesc("id").last("LIMIT 1"), false);
        LocalDateTime since = LocalDateTime.now().minusHours(Math.max(configuredHours, 24));
        if (latest != null && latest.getCreatedAt() != null && !latest.getCreatedAt().isBefore(since)) return;
        try {
            ResourceHubTask task = "TMDB".equals(provider) ? tmdbMetadataSyncService.enqueueUpdates(sources)
                    : gyingMetadataSyncService.enqueueUpdates(sources);
            if (task != null) result.setMetadataSyncTasksCreated(result.getMetadataSyncTasksCreated() + 1);
        } catch (Exception error) {
            addError(result, provider + " updates: " + error.getClass().getSimpleName());
        }
    }

    private QueryWrapper<ResourceHubTask> updatesQuery(String provider) {
        return new QueryWrapper<ResourceHubTask>().eq("task_type", "METADATA_SYNC").eq("source", provider)
                .eq("keyword", MetadataUpdatesCheckpoint.MODE)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload), payload, '{}'), '$.crawl.mode')) = 'UPDATES'");
    }

    private boolean hasActiveGyingMetadataSyncTask(List<String> sources) {
        return taskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("source", "GYING")
                .in("keyword", sources)
                .in("status", List.of("PENDING", "RUNNING"))) > 0;
    }

    private ResourceHubTask latestGyingMetadataSyncTask(List<String> sources) {
        return taskService.getOne(new QueryWrapper<ResourceHubTask>()
                .select("id", "keyword", "created_at")
                .eq("task_type", "METADATA_SYNC")
                .eq("source", "GYING")
                .in("keyword", sources)
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 1"), false);
    }

    private ResourceHubTask latestMetadataSyncTask(List<String> sources) {
        return taskService.getOne(new QueryWrapper<ResourceHubTask>()
                .select("id", "keyword", "created_at")
                .eq("task_type", "METADATA_SYNC")
                .eq("source", "TMDB")
                .in("keyword", sources)
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 1"), false);
    }

    static String nextAutoSyncSource(List<String> sources, String latestSource) {
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("At least one TMDB source is required");
        }
        if (latestSource == null || latestSource.isBlank()) {
            return sources.get(0);
        }
        int currentIndex = sources.indexOf(latestSource.trim().toUpperCase());
        return sources.get(currentIndex < 0 ? 0 : (currentIndex + 1) % sources.size());
    }

    private List<String> autoSyncSources(String raw) {
        if (!hasText(raw)) {
            return List.of("TRENDING_MOVIE_DAY", "TRENDING_TV_DAY", "POPULAR_MOVIE", "POPULAR_TV");
        }
        return List.of(raw.split(",")).stream()
                .map(String::trim)
                .filter(this::hasText)
                .map(String::toUpperCase)
                .distinct()
                .toList();
    }

    private List<String> gyingAutoSyncSources(String raw) {
        if (!hasText(raw)) {
            return List.of("HITS_MOVIE", "HITS_TV", "HITS_ANIME", "CSCORE_MOVIE", "CSCORE_TV", "CSCORE_ANIME");
        }
        List<String> supported = MetadataCrawlRange.sources("GYING");
        return List.of(raw.split(",")).stream()
                .map(String::trim)
                .filter(this::hasText)
                .map(String::toUpperCase)
                .filter(supported::contains)
                .distinct()
                .toList();
    }

    private void runDueTasks(ResourceHubWorkerResult result) {
        var query = new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "METADATA_SYNC")
                .eq("status", "PENDING")
                .le("scheduled_at", LocalDateTime.now());
        // Keep disabled/mismatched automatic checkpoints queued; filter before the bounded LIMIT.
        filterAutomaticModes(query, "TMDB", resourceHubProperties.getTmdb().isAutoSyncEnabled(),
                resourceHubProperties.getTmdb().isAutoSyncUpdatesOnly(), !autoSyncSources(resourceHubProperties.getTmdb().getAutoSyncSources()).isEmpty());
        filterAutomaticModes(query, "GYING", resourceHubProperties.getGying().isAutoSyncEnabled(),
                resourceHubProperties.getGying().isAutoSyncUpdatesOnly(), gyingAutoSyncSources(resourceHubProperties.getGying().getAutoSyncSources()).stream()
                        .anyMatch(source -> !resourceHubProperties.getGying().isAutoSyncSourcePaused(source)));
        filterAutomaticModes(query, "TVMAZE", tvmazeMetadataSyncService != null && resourceHubProperties.getTvmaze().isAutoSyncEnabled(), true, true);
        List<String> paused = MetadataCrawlRange.sources("GYING").stream()
                .filter(resourceHubProperties.getGying()::isAutoSyncSourcePaused).toList();
        if (!paused.isEmpty()) {
            // Filter before LIMIT so a paused queue head cannot starve runnable metadata work.
            query.and(allowed -> allowed.ne("source", "GYING").or().notIn("keyword", paused).or()
                    .apply("COALESCE(JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload), payload, '{}'), '$.crawl.mode')), '') <> 'RANGE'"));
        }
        List<ResourceHubTask> tasks = taskService.list(query.orderByDesc("priority")
                .orderByAsc("scheduled_at")
                .orderByAsc("created_at")
                .last("LIMIT " + result.getTaskLimit()));
        for (ResourceHubTask task : tasks) {
            runTask(task, result);
        }
    }

    private void filterAutomaticModes(QueryWrapper<ResourceHubTask> query, String provider,
            boolean enabled, boolean updatesOnly, boolean hasSources) {
        String mode = "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload), payload, '{}'), '$.crawl.mode')), '')";
        String condition = !enabled ? mode + " NOT IN ('RANGE', 'UPDATES')"
                : updatesOnly ? mode + " <> 'RANGE'" : mode + " <> 'UPDATES'";
        query.and(allowed -> allowed.ne("source", provider).or().apply(condition));
        if (updatesOnly && !hasSources)
            query.and(allowed -> allowed.ne("source", provider).or().apply(mode + " <> 'UPDATES'"));
    }

    private void runTask(ResourceHubTask task, ResourceHubWorkerResult result) {
        // A pause may arrive after the bounded runnable query; keep its queued checkpoint untouched.
        if (pausedAutomaticTask(task)) return;
        ResourceHubWorkerResult.TaskResult taskResult = new ResourceHubWorkerResult.TaskResult();
        taskResult.setTaskId(task.getId());
        taskResult.setTaskType(task.getTaskType());
        result.getTasks().add(taskResult);
        result.setTasksProcessed(result.getTasksProcessed() + 1);
        try {
            if ("METADATA_SYNC".equalsIgnoreCase(task.getTaskType())) {
                TmdbSyncResult syncResult = "TVMAZE".equalsIgnoreCase(task.getSource())
                        ? tvmazeMetadataSyncService.runTask(task.getId())
                        : "GYING".equalsIgnoreCase(task.getSource()) ? gyingMetadataSyncService.runTask(task.getId())
                        : tmdbMetadataSyncService.runTask(task.getId());
                taskResult.setStatus(syncResult.getStatus());
                if ("SUCCEEDED".equalsIgnoreCase(syncResult.getStatus())) {
                    result.setTasksSucceeded(result.getTasksSucceeded() + 1);
                } else {
                    result.setTasksFailed(result.getTasksFailed() + 1);
                    taskResult.setError(firstError(syncResult.getErrors()));
                }
                return;
            }
            if ("RESOURCE_DISCOVERY".equalsIgnoreCase(task.getTaskType())) {
                ResourceDiscoveryRunResult discoveryResult = resourceDiscoveryService.runTask(task.getId());
                taskResult.setStatus(discoveryResult.getStatus());
                if ("SUCCEEDED".equalsIgnoreCase(discoveryResult.getStatus())) {
                    result.setTasksSucceeded(result.getTasksSucceeded() + 1);
                } else {
                    result.setTasksFailed(result.getTasksFailed() + 1);
                    taskResult.setError(firstError(discoveryResult.getErrors()));
                }
                return;
            }
            failUnknownTask(task, taskResult);
            result.setTasksFailed(result.getTasksFailed() + 1);
            addError(result, taskResult.getError());
        } catch (Exception e) {
            failTask(task, e.getMessage());
            taskResult.setStatus("FAILED");
            taskResult.setError(trim(e.getMessage(), 500));
            result.setTasksFailed(result.getTasksFailed() + 1);
            addError(result, "task " + task.getId() + ": " + e.getMessage());
        }
    }

    private boolean pausedAutomaticTask(ResourceHubTask task) {
        try {
            String mode = task.getPayload() == null ? "" : CHECKPOINT_MAPPER.readTree(task.getPayload())
                    .path("crawl").path("mode").asText();
            if (!Set.of("RANGE", "UPDATES").contains(mode)) return false;
            if ("TVMAZE".equalsIgnoreCase(task.getSource())) return tvmazeMetadataSyncService == null
                    || !resourceHubProperties.getTvmaze().isAutoSyncEnabled();
            if ("TMDB".equalsIgnoreCase(task.getSource())) {
                var config = resourceHubProperties.getTmdb();
                return !config.isAutoSyncEnabled() || "UPDATES".equals(mode) != config.isAutoSyncUpdatesOnly();
            }
            if ("GYING".equalsIgnoreCase(task.getSource())) {
                var config = resourceHubProperties.getGying();
                return !config.isAutoSyncEnabled() || "UPDATES".equals(mode) != config.isAutoSyncUpdatesOnly()
                        || ("RANGE".equals(mode) && config.isAutoSyncSourcePaused(task.getKeyword()))
                        || ("UPDATES".equals(mode) && gyingAutoSyncSources(config.getAutoSyncSources()).stream()
                                .noneMatch(source -> !config.isAutoSyncSourcePaused(source)));
            }
            return false;
        } catch (Exception invalid) {
            // Invalid payloads still follow the existing task failure handling.
            return false;
        }
    }

    private void runQuarkTransfers(ResourceHubWorkerResult result) {
        try {
            QuarkTransferRunResult quarkResult = quarkTransferRunnerService.submitPending(result.getQuarkLimit());
            result.setQuarkTransfers(quarkResult);
            for (String error : quarkResult.getErrors()) {
                addError(result, error);
            }
        } catch (Exception e) {
            QuarkTransferRunResult failed = new QuarkTransferRunResult();
            failed.setFailed(1);
            addError(failed, e.getMessage());
            result.setQuarkTransfers(failed);
            addError(result, "quark transfers: " + e.getMessage());
        }
    }

    private void runXunleiTransfers(ResourceHubWorkerResult result) {
        try {
            if (xunleiTransferRunnerService == null) return;
            QuarkTransferRunResult xunlei = xunleiTransferRunnerService.submitPending(resourceHubProperties.getWorker().getXunleiLimit());
            for (String error : xunlei.getErrors()) addError(result, "xunlei transfers: " + error);
        } catch (Exception e) { addError(result, "xunlei transfers: " + e.getMessage()); }
    }

    private void publishResources(ResourceHubWorkerResult result) {
        try {
            ResourceHubPublishResult publishResult = resourceHubPublishService.publishPending(result.getPublishLimit());
            result.setPublishedResources(publishResult);
            for (String error : publishResult.getErrors()) {
                addError(result, error);
            }
            publishToGying(publishResult);
        } catch (Exception e) {
            ResourceHubPublishResult failed = new ResourceHubPublishResult();
            failed.setFailed(1);
            addError(failed, e.getMessage());
            result.setPublishedResources(failed);
            addError(result, "publish resources: " + e.getMessage());
        }
    }

    private void publishToGying(ResourceHubPublishResult publishResult) {
        if (gyingSourceWorkflowService == null || resourceLinkService == null
                || publishResult == null || publishResult.getResourceIds() == null) {
            return;
        }
        for (Long resourceId : publishResult.getResourceIds()) {
            try {
                ResourceLink link = resourceLinkService.getById(resourceId);
                if (link != null && BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(link.getSource())) continue;
                if (link != null && com.gying.movie.utils.SeasonSearchUtils.collectionSeasons(link.getName()).size() > 1) {
                    try {
                        gyingSourceWorkflowService.ensureRemainingSeasons(link.getMovieId(), 5);
                    } catch (Exception ignored) {
                        // Metadata enrichment is best-effort; the usable local share remains successful.
                    }
                }
                if (link != null && !BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(link.getSource())) {
                    gyingSourceWorkflowService.publishResourceToGying(link);
                }
            } catch (Exception ignored) {
                // Local publication remains successful; next worker cycle can retry GYING.
            }
        }
    }

    private void retryPendingGyingPublications(ResourceHubWorkerResult result) {
        if (gyingSourceWorkflowService == null || resourceLinkService == null) {
            return;
        }
        List<ResourceLink> links = resourceLinkService.list(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("source", "RESOURCE_HUB")
                .eq("type", "DISK")
                .eq("status", "ACTIVE")
                .eq("audit_status", 1)
                .in("provider", List.of("QUARK", "XUNLEI"))
                .isNull("deleted_at")
                .orderByAsc("updated_at")
                .last("LIMIT " + result.getPublishLimit()));
        for (ResourceLink link : links) {
            try {
                if (link != null && !BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(link.getSource())) {
                    gyingSourceWorkflowService.publishResourceToGying(link);
                }
            } catch (Exception e) {
                addError(result, "GYING publish resource " + link.getId() + ": " + e.getMessage());
            }
        }
    }

    private void failUnknownTask(ResourceHubTask task, ResourceHubWorkerResult.TaskResult taskResult) {
        String message = "Unsupported Resource Hub task type: " + task.getTaskType();
        failTask(task, message);
        taskResult.setStatus("FAILED");
        taskResult.setError(message);
    }

    private void failTask(ResourceHubTask task, String message) {
        // UPDATES owns its state with CAS; a worker exception cannot overwrite a cancellation.
        try {
            if (task.getPayload() != null && "UPDATES".equals(CHECKPOINT_MAPPER.readTree(task.getPayload())
                    .path("crawl").path("mode").asText())) return;
        } catch (Exception invalid) { /* Existing invalid-task handling remains below. */ }
        LocalDateTime now = LocalDateTime.now();
        task.setStatus("FAILED");
        task.setAttempts(task.getAttempts() == null ? 1 : task.getAttempts() + 1);
        task.setLastError(trim(message, 1000));
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        taskService.updateById(task);
    }

    private ResourceHubWorkerResult baseResult(boolean force) {
        ResourceHubWorkerResult result = new ResourceHubWorkerResult();
        ResourceHubProperties.Worker worker = resourceHubProperties.getWorker();
        result.setEnabled(resourceHubProperties.isEnabled() && (force || worker.isEnabled()));
        result.setTaskLimit(clamp(worker.getTaskLimit(), 1, MAX_TASK_LIMIT));
        result.setQuarkLimit(clamp(worker.getQuarkLimit(), 1, MAX_QUARK_LIMIT));
        result.setPublishLimit(clamp(worker.getPublishLimit(), 1, MAX_PUBLISH_LIMIT));
        return result;
    }

    private ResourceHubWorkerResult skip(ResourceHubWorkerResult result, String reason) {
        result.setSkipped(true);
        result.setReason(reason);
        result.setStartedAt(LocalDateTime.now());
        result.setFinishedAt(result.getStartedAt());
        return result;
    }

    private String firstError(List<String> errors) {
        return errors == null || errors.isEmpty() ? null : trim(errors.get(0), 500);
    }

    private void addError(ResourceHubWorkerResult result, String message) {
        if (result.getErrors().size() < 10 && message != null && !message.isBlank()) {
            result.getErrors().add(trim(message, 500));
        }
    }

    private void addError(QuarkTransferRunResult result, String message) {
        if (result.getErrors().size() < 10 && message != null && !message.isBlank()) {
            result.getErrors().add(trim(message, 500));
        }
    }

    private void addError(ResourceHubPublishResult result, String message) {
        if (result.getErrors().size() < 10 && message != null && !message.isBlank()) {
            result.getErrors().add(trim(message, 500));
        }
    }

    private int clamp(int value, int min, int max) {
        return Math.min(Math.max(value, min), max);
    }

    private boolean excludedFromBatchRetry(ResourceDiscoveryResult discovery) {
        if (ResourceDiscoveryServiceImpl.isOriginalLinkSource(discovery.getSource())
                || "QQ_BOT".equalsIgnoreCase(discovery.getSource())
                || ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(discovery.getSource())) return true;
        ResourceHubTask origin = discovery.getTaskId() == null ? null : taskService.getById(discovery.getTaskId());
        return ResourceDiscoveryServiceImpl.excludesAutomaticTransfer(origin, CHECKPOINT_MAPPER);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String trim(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }
}
