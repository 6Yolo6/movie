package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.ArrayList;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.ResourceNamingUtils;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.entity.MovieMetadata;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class XunleiTransferRunnerServiceImpl implements IXunleiTransferRunnerService {
    private static final int MAX_TRANSFER_ATTEMPTS = 3;
    private static final ObjectMapper RESTORE_MAPPER = new ObjectMapper();
    private final ResourceHubProperties properties;
    private final XunleiClient client;
    private final IXunleiTransferTaskService taskService;
    private final IResourceDiscoveryResultService discoveryService;
    private final IResourceLinkService linkService;
    @Autowired(required = false)
    private IMovieMetadataService movieService;
    @Autowired
    private IResourceHubTaskService searchTasks;
    private final Set<Long> runningTaskIds = ConcurrentHashMap.newKeySet();

    public XunleiTransferRunnerServiceImpl(ResourceHubProperties properties, XunleiClient client,
            IXunleiTransferTaskService taskService, IResourceDiscoveryResultService discoveryService,
            IResourceLinkService linkService) {
        this.properties = properties; this.client = client; this.taskService = taskService;
        this.discoveryService = discoveryService; this.linkService = linkService;
    }

    @Override public QuarkTransferRunResult submitPending(int limit) {
        QuarkTransferRunResult result = new QuarkTransferRunResult();
        if (!properties.isDriveShareTransferEnabled("XUNLEI")) return result;
        if (!client.isConfigured()) return result;
        List<String> statuses = properties.getXunlei().isShareEnabled()
                ? List.of("PENDING", "FAILED", "WAITING_SHARE")
                : List.of("PENDING", "FAILED");
        List<XunleiTransferTask> tasks = taskService.list(new QueryWrapper<XunleiTransferTask>()
                .in("status", statuses)
                .notExists(ResourceHubWorkerServiceImpl.SELECTED_TRANSFER)
                // Filter BEFORE LIMIT: capped historical failures must never hide fresh tasks.
                .and(query -> query.ne("status", "FAILED")
                        .or(retry -> retry.isNull("attempts").or().lt("attempts", MAX_TRANSFER_ATTEMPTS)))
                // A failed share attempt moves to the back instead of monopolizing every cycle.
                .orderByAsc("updated_at", "id")
                .last("LIMIT " + Math.min(Math.max(limit, 1), 20)));
        if (tasks == null) return result;
        tasks.stream()
                .filter(task -> !hasReachedRetryLimit(task))
                .limit(Math.min(Math.max(limit, 1), 20))
                .forEach(task -> submitGuarded(task, result, false));
        return result;
    }

    @Override public QuarkTransferRunResult submitOne(Long taskId) {
        if (!properties.isDriveShareTransferEnabled("XUNLEI")) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "迅雷转存已关闭");
        }
        XunleiTransferTask task = taskService.getById(taskId);
        if (task == null) throw new IllegalArgumentException("Xunlei transfer task not found");
        QuarkTransferRunResult result = new QuarkTransferRunResult(); result.setTaskId(taskId);
        submitGuarded(task, result, true);
        return result;
    }

    private void submitGuarded(XunleiTransferTask task, QuarkTransferRunResult result, boolean manualRetry) {
        if (task.getId() == null || !runningTaskIds.add(task.getId())) {
            result.setSkipped(result.getSkipped() + 1);
            return;
        }
        try {
            submit(task, result, manualRetry);
        } finally {
            runningTaskIds.remove(task.getId());
        }
    }

    private void submit(XunleiTransferTask task, QuarkTransferRunResult result, boolean manualRetry) {
        try {
            if (!manualRetry && hasReachedRetryLimit(task)) {
                result.setSkipped(result.getSkipped() + 1);
                return;
            }
            if ("SUCCEEDED".equalsIgnoreCase(task.getStatus()) && task.getShareUrl() != null) {
                clearLastError(task.getId());
                updatePublishedLink(task);
                result.setSkipped(result.getSkipped() + 1);
                return;
            }
            if ("CANCELED".equalsIgnoreCase(task.getStatus())
                    || "RUNNING".equalsIgnoreCase(task.getStatus())) {
                result.setSkipped(result.getSkipped() + 1);
                return;
            }
            XunleiClient.RestoreResult pendingRestore = readPendingRestore(task.getResponsePayload());
            if (pendingRestore == null && "WAITING_SHARE".equalsIgnoreCase(task.getStatus()) && task.getSavedPath() != null) {
                List<XunleiClient.RestoreRecovery> recoveries = client.extractRestoreRecoveries(task.getResponsePayload());
                if (recoveries == null || recoveries.isEmpty()) {
                    List<String> legacyIds = client.extractRestoredFileIds(task.getResponsePayload());
                    if (!legacyIds.isEmpty()) recoveries = List.of(new XunleiClient.RestoreRecovery(null, legacyIds));
                }
                for (XunleiClient.RestoreRecovery recovery : recoveries) {
                    String parentId = recovery.parentId() == null ? task.getSavedPath() : recovery.parentId();
                    if (!recovery.fileIds().isEmpty()) {
                        client.moveFiles(recovery.fileIds(), parentId);
                    }
                }
                client.awaitContent(task.getSavedPath());
                client.ensureTransferImage(task.getSavedPath());
                String share = existingMovieFolderShare(task);
                if (share == null) share = client.createShare(task.getSavedPath());
                if (share == null) {
                    task.setLastError("Xunlei transfer succeeded but share API did not return a URL");
                    task.setUpdatedAt(LocalDateTime.now());
                    taskService.updateById(task);
                    result.setFailed(result.getFailed() + 1);
                    if (result.getErrors().size() < 10) {
                        result.getErrors().add(task.getLastError());
                    }
                    return;
                }
                task.setShareUrl(share); task.setShareUrlHash(ResourceHubHashUtils.sha256(share));
                task.setStatus("SUCCEEDED"); task.setLastError(null); task.setFinishedAt(LocalDateTime.now());
                task.setUpdatedAt(LocalDateTime.now()); taskService.updateById(task); clearLastError(task.getId()); updatePublishedLink(task);
                result.setSubmitted(result.getSubmitted() + 1); return;
            }
            task.setStatus("RUNNING"); task.setAttempts(task.getAttempts() == null ? 1 : task.getAttempts() + 1); task.setStartedAt(LocalDateTime.now()); task.setUpdatedAt(LocalDateTime.now()); taskService.updateById(task);
            String sourceUrl = task.getOriginalUrl();
            ResourceDiscoveryResult discovery = task.getDiscoveryResultId() == null
                    ? null : discoveryService.getById(task.getDiscoveryResultId());
            if (discovery != null) {
                sourceUrl = XunleiClient.normalizeShareUrl(sourceUrl, discovery.getCode());
                if (!sourceUrl.equals(task.getOriginalUrl())) {
                    task.setOriginalUrl(sourceUrl);
                    task.setOriginalUrlHash(ResourceHubHashUtils.sha256(sourceUrl));
                }
            }
            MovieMetadata targetMovie = task.getMovieId() == null || movieService == null ? null : movieService.getById(task.getMovieId());
            XunleiClient.RestoreResult restore = pendingRestore != null ? pendingRestore
                    : targetMovie != null && ("mv".equals(targetMovie.getCategory()) || "movie".equals(targetMovie.getCategory()))
                    ? client.restoreMovie(sourceUrl, transferPath(task, discovery), targetMovie, discovery == null ? null : discovery.getTitle())
                    : client.restore(sourceUrl, transferPath(task, discovery));
            List<XunleiClient.RestoreRecovery> recoveries = pendingRestore == null ? new ArrayList<>()
                    : readRecoveries(task.getResponsePayload());
            persistRestoreProgress(task, restore, recoveries);
            List<XunleiClient.RestorePlacement> placements = restore.placements().isEmpty()
                    ? List.of(new XunleiClient.RestorePlacement(restore.taskId(), restore.parentId(), restore.restoredFileId(),
                            restore.response(), restore.restoredFileId(), restore.expectedNames(), restore.startedAt(), restore.reused(), List.of()))
                    : restore.placements();
            boolean failed = false;
            for (XunleiClient.RestorePlacement placement : placements) {
                XunleiClient.RestoreStatus status = placement.reused()
                        ? new XunleiClient.RestoreStatus(true, "REUSED", null)
                        : client.await(placement.taskId());
                if (!status.success()) {
                    task.setStatus("WAITING_SHARE"); task.setLastError("Xunlei restore " + status.status());
                    failed = true;
                    break;
                }
                if (!placement.reused()) {
                    List<String> restoredIds = new java.util.ArrayList<>();
                    recoveries.stream().filter(r -> placement.parentId().equals(r.parentId()))
                            .flatMap(r -> r.fileIds().stream()).distinct().forEach(restoredIds::add);
                    client.extractRestoredFileIds(placement.response()).stream()
                            .filter(id -> !restoredIds.contains(id)).forEach(restoredIds::add);
                    client.extractRestoredFileIds(status.response()).stream()
                            .filter(id -> !restoredIds.contains(id)).forEach(restoredIds::add);
                    if (restoredIds.isEmpty()) {
                        XunleiClient.RestoredSelection selected = client.awaitRestoredFiles(
                                placement.restoredFileId(), placement.expectedNames(), placement.startedAt(), placement.parentId());
                        restoredIds.addAll(selected.fileIds());
                    }
                    if (!restoredIds.isEmpty()) {
                        recoveries.removeIf(r -> placement.parentId().equals(r.parentId()));
                        recoveries.add(new XunleiClient.RestoreRecovery(placement.parentId(), List.copyOf(restoredIds)));
                        persistRestoreProgress(task, restore, recoveries);
                        client.moveFiles(restoredIds, placement.parentId());
                    }
                }
                client.awaitExpectedContent(placement.parentId(), placement.expectedNames());
            }
            if (failed) {
                result.setFailed(result.getFailed() + 1);
            } else {
                task.setStatus("WAITING_SHARE");
                // Keep the full plan until sharing succeeds; retries verify every group again.
                task.setUpdatedAt(LocalDateTime.now()); taskService.updateById(task);
                client.awaitContent(restore.parentId());
                client.ensureTransferImage(restore.parentId());
                String share = existingMovieFolderShare(task);
                if (share == null) share = client.createShare(restore.parentId());
                if (share != null) { task.setShareUrl(share); task.setShareUrlHash(ResourceHubHashUtils.sha256(share)); task.setStatus("SUCCEEDED"); task.setLastError(null); updatePublishedLink(task); result.setSubmitted(result.getSubmitted() + 1); } else { task.setLastError("Xunlei restore succeeded but share API did not return a URL"); result.setFailed(result.getFailed() + 1); if (result.getErrors().size() < 10) result.getErrors().add(task.getLastError()); }
            }
            task.setFinishedAt(LocalDateTime.now()); task.setUpdatedAt(LocalDateTime.now()); taskService.updateById(task);
            if ("SUCCEEDED".equalsIgnoreCase(task.getStatus())) clearLastError(task.getId());
        } catch (Exception e) { if (!("WAITING_SHARE".equalsIgnoreCase(task.getStatus()) && task.getSavedPath() != null)) task.setStatus("FAILED"); task.setLastError(e.getMessage()); task.setFinishedAt(LocalDateTime.now()); task.setUpdatedAt(LocalDateTime.now()); taskService.updateById(task); result.setFailed(result.getFailed() + 1); if (result.getErrors().size() < 10) result.getErrors().add(e.getMessage()); }
    }

    private boolean hasReachedRetryLimit(XunleiTransferTask task) {
        return task != null
                && "FAILED".equalsIgnoreCase(task.getStatus())
                && task.getAttempts() != null
                && task.getAttempts() >= MAX_TRANSFER_ATTEMPTS;
    }

    private XunleiClient.RestoreResult readPendingRestore(String payload) throws Exception {
        if (payload == null || payload.isBlank()) return null;
        com.fasterxml.jackson.databind.JsonNode value;
        try { value = RESTORE_MAPPER.readTree(payload).path("pending_restore"); }
        catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { return null; }
        return value.isMissingNode() ? null : RESTORE_MAPPER.treeToValue(value, XunleiClient.RestoreResult.class);
    }

    private List<XunleiClient.RestoreRecovery> readRecoveries(String payload) throws Exception {
        List<XunleiClient.RestoreRecovery> result = new ArrayList<>();
        if (payload == null || payload.isBlank()) return result;
        com.fasterxml.jackson.databind.JsonNode value;
        try { value = RESTORE_MAPPER.readTree(payload).path("restore_recoveries"); }
        catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { return result; }
        for (var item : value) {
            List<String> ids = new ArrayList<>(); item.path("file_ids").forEach(id -> ids.add(id.asText()));
            result.add(new XunleiClient.RestoreRecovery(item.path("parent_id").asText(), ids));
        }
        return result;
    }

    private void persistRestoreProgress(XunleiTransferTask task, XunleiClient.RestoreResult restore,
            List<XunleiClient.RestoreRecovery> recoveries) throws Exception {
        task.setResponsePayload(RESTORE_MAPPER.writeValueAsString(Map.of("pending_restore", restore,
                "restore_recoveries", recoveries.stream().map(r -> Map.of(
                        "parent_id", r.parentId(), "file_ids", r.fileIds())).toList())));
        task.setStatus("WAITING_SHARE"); task.setSavedPath(restore.parentId()); task.setUpdatedAt(LocalDateTime.now());
        if (!taskService.updateById(task)) throw new IllegalStateException("Xunlei restore progress was not persisted");
    }

    private void clearLastError(Long taskId) {
        if (taskId != null) taskService.update(new UpdateWrapper<XunleiTransferTask>()
                .eq("id", taskId)
                .set("last_error", null));
    }

    private String existingMovieFolderShare(XunleiTransferTask task) {
        if (task == null || task.getMovieId() == null || task.getSavedPath() == null) {
            return null;
        }
        XunleiTransferTask existing = taskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("movie_id", task.getMovieId())
                .eq("saved_path", task.getSavedPath())
                .eq("status", "SUCCEEDED")
                .isNotNull("share_url")
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
        return existing == null ? null : existing.getShareUrl();
    }

    private void updatePublishedLink(XunleiTransferTask task) {
        if (task.getDiscoveryResultId() == null || task.getShareUrl() == null) return;
        ResourceDiscoveryResult discovery = discoveryService.getById(task.getDiscoveryResultId()); if (discovery == null) return;
        String finalCode = XunleiClient.extractShareCode(task.getShareUrl());
        discovery.setShareUrl(task.getShareUrl()); discovery.setShareUrlHash(task.getShareUrlHash());
        discovery.setCode(finalCode); discovery.setStatus("DISCOVERED"); discovery.setFailureReason(null); discovery.setUpdatedAt(LocalDateTime.now());
        if (discovery.getResourceLinkId() != null) { ResourceLink link = linkService.getById(discovery.getResourceLinkId()); if (link != null) { link.setUrl(task.getShareUrl()); link.setUrlHash(task.getShareUrlHash()); link.setCode(finalCode); link.setProvider("XUNLEI"); link.setStatus("ACTIVE"); link.setLinkStatus("NORMAL"); link.setValidatedAt(LocalDateTime.now()); link.setUpdatedAt(LocalDateTime.now()); linkService.updateById(link); linkService.update(new UpdateWrapper<ResourceLink>().eq("id", link.getId()).set("last_check_error", null)); discovery.setStatus("SAVED"); } }
        discoveryService.updateById(discovery);
        discoveryService.update(new UpdateWrapper<ResourceDiscoveryResult>()
                .eq("id", discovery.getId())
                .set("failure_reason", null));
    }

    static String transferPath(ResourceHubProperties properties, XunleiTransferTask task) {
        String base = properties.getXunlei().getSavePath() == null
                ? "/影视剧资源分享(先转存后再查看)/GYing Resource Hub"
                : properties.getXunlei().getSavePath().replaceAll("/+$", "");
        String movieId = task == null || task.getMovieId() == null || task.getMovieId().isBlank()
                ? "unknown" : task.getMovieId().trim();
        return base + "/" + movieId.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String transferPath(XunleiTransferTask task, ResourceDiscoveryResult discovery) {
        String temporaryPath = task == null ? null : QqTransferMarker.targetPath(task.getRequestPayload());
        if (QqTransferMarker.isTemporary(task == null ? null : task.getRequestPayload())
                && temporaryPath != null && !temporaryPath.isBlank()) {
            return temporaryPath;
        }
        String title = null;
        if (movieService != null && task != null && task.getMovieId() != null) {
            MovieMetadata movie = movieService.getById(task.getMovieId());
            if (movie != null) {
                title = ResourceNamingUtils.resourceName(movie, discovery);
            }
        }
        if (!hasText(title) && discovery != null) {
            title = discovery.getTitle();
        }
        return ResourceDiscoveryServiceImpl.selectionFolder(transferPath(properties, task, title),
                discovery, searchTasks, RESTORE_MAPPER);
    }

    static String transferPath(ResourceHubProperties properties, XunleiTransferTask task, String title) {
        String base = properties.getXunlei().getSavePath() == null
                ? "/影视剧资源分享(先转存后再查看)/GYing Resource Hub"
                : properties.getXunlei().getSavePath().replaceAll("/+$", "");
        String movieId = task == null || task.getMovieId() == null || task.getMovieId().isBlank()
                ? "unknown" : task.getMovieId().trim();
        String safeId = movieId.replaceAll("[\\\\/:*?\"<>|]", "_");
        String safeTitle = hasText(title) ? title.trim().replaceAll("[\\\\/:*?\"<>|]", "_") : safeId;
        return base + "/" + safeTitle + "（" + safeId + "）";
    }

    private static String firstText(String... values) {
        for (String value : values) {
            if (hasText(value)) return value.trim();
        }
        return null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
