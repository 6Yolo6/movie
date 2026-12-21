package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.entity.QqTransferCleanupJob;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IQqTransferCleanupJobService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.QqTransferMarker;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class QqTransferCleanupService {
    private static final Logger log = LoggerFactory.getLogger(QqTransferCleanupService.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RETENTION = "cleanupRetentionMinutes";
    private final Clock clock;

    private final QqTransferCleanupSettings settings;
    private final IQqTransferCleanupJobService jobService;
    private final IQuarkTransferTaskService quarkTaskService;
    private final IXunleiTransferTaskService xunleiTaskService;
    private final IResourceDiscoveryResultService discoveryService;
    private final IResourceLinkService resourceLinkService;
    private final QuarkAutoSaveClient quarkClient;
    private final XunleiClient xunleiClient;
    private QuarkShareClient quarkShareClient;

    @Autowired
    public void configureQuarkAccountCleanup(QuarkShareClient client) {
        this.quarkShareClient = client;
    }

    @Autowired
    public QqTransferCleanupService(
            QqTransferCleanupSettings settings,
            IQqTransferCleanupJobService jobService,
            IQuarkTransferTaskService quarkTaskService,
            IXunleiTransferTaskService xunleiTaskService,
            IResourceDiscoveryResultService discoveryService,
            IResourceLinkService resourceLinkService,
            QuarkAutoSaveClient quarkClient,
            XunleiClient xunleiClient) {
        this(settings, jobService, quarkTaskService, xunleiTaskService, discoveryService,
                resourceLinkService, quarkClient, xunleiClient, Clock.systemDefaultZone());
    }

    QqTransferCleanupService(QqTransferCleanupSettings settings, IQqTransferCleanupJobService jobService,
            IQuarkTransferTaskService quarkTaskService, IXunleiTransferTaskService xunleiTaskService,
            IResourceDiscoveryResultService discoveryService, IResourceLinkService resourceLinkService,
            QuarkAutoSaveClient quarkClient, XunleiClient xunleiClient, Clock clock) {
        this.clock = clock;
        this.settings = settings;
        this.jobService = jobService;
        this.quarkTaskService = quarkTaskService;
        this.xunleiTaskService = xunleiTaskService;
        this.discoveryService = discoveryService;
        this.resourceLinkService = resourceLinkService;
        this.quarkClient = quarkClient;
        this.xunleiClient = xunleiClient;
    }

    public void prepareTemporaryTask(QuarkTransferTask task) {
        if (task == null || task.getId() == null) return;
        // The retention belongs to this new task. Configuration changes cannot retime an old directory.
        if (QqTransferMarker.isTemporary(task.getRequestPayload())) return;
        try {
            ObjectNode marker = (ObjectNode) JSON.readTree(QqTransferMarker.quarkPayload(settings.quarkTarget(task.getId())));
            marker.put(RETENTION, settings.delayMinutes());
            task.setRequestPayload(JSON.writeValueAsString(marker));
        } catch (Exception invalid) {
            throw new IllegalStateException("Failed to mark QQ Quark transfer as temporary");
        }
        task.setUpdatedAt(LocalDateTime.now(clock));
        if (!quarkTaskService.updateById(task)) {
            throw new IllegalStateException("Failed to mark QQ Quark transfer as temporary");
        }
    }

    public void prepareTemporaryTask(XunleiTransferTask task) {
        if (task == null || task.getId() == null) return;
        task.setRequestPayload(QqTransferMarker.payload(settings.xunleiTarget(task.getId())));
        task.setUpdatedAt(LocalDateTime.now(clock));
        if (!xunleiTaskService.updateById(task)) {
            throw new IllegalStateException("Failed to mark QQ Xunlei transfer as temporary");
        }
    }

    public void scheduleForDiscovery(Long discoveryId, Long resourceLinkId) {
        if (!settings.enabled() || discoveryId == null || resourceLinkId == null) return;
        XunleiTransferTask xunlei = xunleiTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("discovery_result_id", discoveryId)
                .like("request_payload", "QQ_BOT")
                .orderByDesc("updated_at").last("LIMIT 1"), false);
        String xunleiTarget = xunlei == null ? null : QqTransferMarker.targetPath(xunlei.getRequestPayload());
        if (xunlei != null && "SUCCEEDED".equalsIgnoreCase(xunlei.getStatus())
                && QqTransferMarker.isTemporary(xunlei.getRequestPayload())
                && settings.isUnderXunleiRoot(xunleiTarget)) {
            schedule("XUNLEI", xunlei.getId(), discoveryId, xunlei.getMovieId(),
                    xunlei.getSavedPath(), xunleiTarget, resourceLinkId, settings.delayMinutes());
            return;
        }
        QuarkTransferTask quark = quarkTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("discovery_result_id", discoveryId)
                .like("request_payload", "QQ_BOT")
                .orderByDesc("updated_at").last("LIMIT 1"), false);
        String quarkTarget = quark == null ? null : QqTransferMarker.targetPath(quark.getRequestPayload());
        if (quark != null && ("SUBMITTED".equalsIgnoreCase(quark.getStatus())
                || "SUCCEEDED".equalsIgnoreCase(quark.getStatus())) && quark.getShareUrl() != null
                && QqTransferMarker.isTemporary(quark.getRequestPayload())
                && settings.isUnderQuarkRoot(quarkTarget)) {
            schedule("QUARK", quark.getId(), discoveryId, quark.getMovieId(),
                    quark.getSavedPath(), quarkTarget, resourceLinkId, quarkRetentionMinutes(quark));
        }
    }

    private void schedule(String provider, Long transferTaskId, Long discoveryId, String movieId,
            String savedPath, String targetPath, Long resourceLinkId, int retentionMinutes) {
        if (savedPath == null || savedPath.isBlank() || targetPath == null || targetPath.isBlank()) return;
        boolean safeTarget = "QUARK".equalsIgnoreCase(provider)
                ? settings.isUnderQuarkRoot(targetPath) && targetPath.equals(savedPath)
                        && targetPath.equals(settings.quarkTarget(transferTaskId))
                : "XUNLEI".equalsIgnoreCase(provider) && settings.isUnderXunleiRoot(targetPath);
        if (!safeTarget) return;
        QqTransferCleanupJob existing = jobService.getOne(new QueryWrapper<QqTransferCleanupJob>()
                .eq("provider", provider).eq("transfer_task_id", transferTaskId).last("LIMIT 1"), false);
        // Repeated QQ polls must neither extend the first confirmation deadline nor revive historical states.
        if (existing != null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        QqTransferCleanupJob job = new QqTransferCleanupJob();
        job.setProvider(provider);
        job.setTransferTaskId(transferTaskId);
        job.setDiscoveryResultId(discoveryId);
        job.setMovieId(movieId);
        job.setSavedPath(savedPath);
        job.setTargetPath(targetPath);
        job.setResourceLinkId(resourceLinkId);
        job.setStatus("PENDING");
        job.setAttempts(0);
        job.setLastError(null);
        job.setDeleteAfter(now.plusMinutes(retentionMinutes));
        job.setUpdatedAt(now);
        job.setFinishedAt(null);
        job.setCreatedAt(now);
        if (!jobService.save(job)) throw new IllegalStateException("QQ cleanup schedule could not be persisted");
    }

    private int quarkRetentionMinutes(QuarkTransferTask task) {
        try {
            var marker = JSON.readTree(task.getRequestPayload());
            // Historical tasks were created with ten minutes; never silently shorten their retention.
            if (!marker.has(RETENTION)) return 10;
            var value = marker.path(RETENTION);
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > 10080)
                throw new IllegalStateException("QQ cleanup retention marker is invalid");
            return value.intValue();
        } catch (IllegalStateException invalid) { throw invalid; }
        catch (Exception invalid) { throw new IllegalStateException("QQ cleanup retention marker is invalid"); }
    }

    /** Only an already persisted, live, task-bound schedule may be advertised to the user. */
    public LocalDateTime scheduledExpiresAtForDiscovery(Long discoveryId, Long resourceLinkId) {
        if (!settings.enabled() || discoveryId == null || resourceLinkId == null) return null;
        var job = jobService.getOne(new QueryWrapper<QqTransferCleanupJob>().eq("provider", "QUARK")
                .eq("discovery_result_id", discoveryId).eq("resource_link_id", resourceLinkId)
                .orderByDesc("id").last("LIMIT 1"), false);
        if (job == null || !"QUARK".equals(job.getProvider()) || job.getDeleteAfter() == null
                || !job.getDeleteAfter().isAfter(LocalDateTime.now(clock))
                || !Set.of("PENDING", "FAILED").contains(job.getStatus())
                || !discoveryId.equals(job.getDiscoveryResultId()) || !resourceLinkId.equals(job.getResourceLinkId())) return null;
        var task = quarkTaskService.getById(job.getTransferTaskId());
        var link = resourceLinkService.getById(resourceLinkId);
        var discovery = discoveryService.getById(discoveryId);
        if (task == null || task.getId() == null || !discoveryId.equals(task.getDiscoveryResultId())
                || !QqTransferMarker.isTemporary(task.getRequestPayload()) || task.getShareUrl() == null
                || !("SUBMITTED".equals(task.getStatus()) || "SUCCEEDED".equals(task.getStatus()))
                || !Objects.equals(job.getTargetPath(), settings.quarkTarget(task.getId()))
                || !Objects.equals(job.getSavedPath(), task.getSavedPath()) || !Objects.equals(job.getSavedPath(), job.getTargetPath())
                || !Objects.equals(job.getTargetPath(), QqTransferMarker.targetPath(task.getRequestPayload()))
                || link == null || !"QUARK".equals(link.getProvider()) || !Objects.equals(task.getShareUrl(), link.getUrl())
                || !Objects.equals(task.getMovieId(), link.getMovieId()) || discovery == null
                || !resourceLinkId.equals(discovery.getResourceLinkId()) || !Objects.equals(task.getShareUrl(), discovery.getShareUrl())) return null;
        try {
            if (quarkRetentionMinutes(task) != 1) return null;
            QqTransferMarker.quarkExecutionAccountId(task.getRequestPayload());
        }
        catch (IllegalStateException unsafe) { return null; }
        return job.getDeleteAfter();
    }

    /** Expiry never rewrites the old task; callers may allocate a separate temporary selection. */
    public boolean isQuarkTaskExpiredOrCleaned(Long transferTaskId) {
        if (transferTaskId == null) return false;
        var job = jobService.getOne(new QueryWrapper<QqTransferCleanupJob>().eq("provider", "QUARK")
                .eq("transfer_task_id", transferTaskId).last("LIMIT 1"), false);
        return job != null && "QUARK".equals(job.getProvider()) && transferTaskId.equals(job.getTransferTaskId())
                && ("SUCCEEDED".equals(job.getStatus()) || Set.of("PENDING", "FAILED").contains(job.getStatus())
                    && job.getDeleteAfter() != null && !job.getDeleteAfter().isAfter(LocalDateTime.now(clock)));
    }

    @Scheduled(fixedDelayString = "${qq-bot.transfer-cleanup-check-ms:30000}")
    public void cleanupDueTransfers() {
        if (!settings.enabled()) return;
        List<QqTransferCleanupJob> jobs = jobService.list(new QueryWrapper<QqTransferCleanupJob>()
                .in("status", List.of("PENDING", "FAILED", "REMOTE_DELETED"))
                .le("delete_after", LocalDateTime.now(clock))
                .lt("attempts", MAX_ATTEMPTS)
                .orderByAsc("delete_after")
                .last("LIMIT 20"));
        for (QqTransferCleanupJob job : jobs) {
            cleanup(job);
        }
    }

    private void cleanup(QqTransferCleanupJob job) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (job == null || job.getDeleteAfter() == null || job.getDeleteAfter().isAfter(now)
                || !Set.of("PENDING", "FAILED", "REMOTE_DELETED").contains(job.getStatus())) return;
        boolean remoteDeleted = "REMOTE_DELETED".equals(job.getStatus());
        boolean remoteAttempted = false;
        job.setStatus(remoteDeleted ? "REMOTE_DELETED" : "RUNNING");
        job.setAttempts(job.getAttempts() == null ? 1 : job.getAttempts() + 1);
        job.setUpdatedAt(now);
        try {
            if (!jobService.updateById(job)) {
                throw new IllegalStateException("Cleanup refused: running state could not be persisted");
            }
            if (remoteDeleted) {
                // Retry local invalidation only; never repeat a remote delete after confirmed success.
            } else if ("QUARK".equalsIgnoreCase(job.getProvider())) {
                QuarkTransferTask task = quarkTaskService.getById(job.getTransferTaskId());
                requireTemporary(task == null ? null : task.getRequestPayload(), job.getTargetPath(), true);
                if (!job.getTargetPath().equals(job.getSavedPath()) || task == null
                        || !job.getSavedPath().equals(task.getSavedPath()) || task.getId() == null
                        || !job.getSavedPath().equals(settings.quarkTarget(task.getId()))) {
                    throw new IllegalStateException("Cleanup refused: saved path does not match temporary task and job");
                }
                String accountId = QqTransferMarker.quarkExecutionAccountId(task.getRequestPayload());
                if (accountId == null) {
                    beginDelete(job);
                    remoteAttempted = true;
                    quarkClient.deletePath(job.getSavedPath());
                } else {
                    if (quarkShareClient == null) throw new IllegalStateException("QQ Quark account-bound cleanup is unavailable");
                    beginDelete(job);
                    remoteAttempted = true;
                    quarkShareClient.trashPath(job.getSavedPath(), accountId);
                }
            } else if ("XUNLEI".equalsIgnoreCase(job.getProvider())) {
                XunleiTransferTask task = xunleiTaskService.getById(job.getTransferTaskId());
                requireTemporary(task == null ? null : task.getRequestPayload(), job.getTargetPath(), false);
                beginDelete(job);
                remoteAttempted = true;
                xunleiClient.trashFile(job.getSavedPath());
            } else {
                throw new IllegalStateException("Unsupported QQ cleanup provider");
            }
            remoteDeleted = true;
            job.setStatus("REMOTE_DELETED");
            if (!jobService.updateById(job)) throw new IllegalStateException("Cleanup completion could not be persisted");
            invalidateTemporaryResource(job);
            job.setStatus("SUCCEEDED");
            job.setLastError(null);
            job.setFinishedAt(LocalDateTime.now(clock));
        } catch (Exception error) {
            job.setStatus(remoteDeleted ? "REMOTE_DELETED" : remoteAttempted ? "UNKNOWN" : "FAILED");
            job.setLastError(trim(error.getMessage(), 1000));
            log.warn("QQ temporary transfer cleanup failed for job {}", job.getId());
        }
        job.setUpdatedAt(LocalDateTime.now(clock));
        jobService.updateById(job);
    }

    private void beginDelete(QqTransferCleanupJob job) {
        // Persist intent first. A timeout or restart cannot silently repeat this cloud mutation.
        job.setStatus("DELETE_SUBMITTING");
        if (!jobService.updateById(job)) throw new IllegalStateException("Cleanup intent could not be persisted");
    }

    private void requireTemporary(String marker, String targetPath, boolean quark) {
        if (!QqTransferMarker.isTemporary(marker)) {
            throw new IllegalStateException("Cleanup refused: transfer is not marked as QQ temporary");
        }
        String markedPath = QqTransferMarker.targetPath(marker);
        if (markedPath == null || !markedPath.equals(targetPath)) {
            throw new IllegalStateException("Cleanup refused: temporary target path does not match marker");
        }
        boolean safe = quark ? settings.isUnderQuarkRoot(targetPath) : settings.isUnderXunleiRoot(targetPath);
        if (!safe) {
            throw new IllegalStateException("Cleanup refused: target path is outside QQ temporary root");
        }
    }

    private void invalidateTemporaryResource(QqTransferCleanupJob job) {
        LocalDateTime now = LocalDateTime.now(clock);
        String shareUrl, originalUrl, movieId;
        Long discoveryId;
        if ("QUARK".equals(job.getProvider())) {
            var task = quarkTaskService.getById(job.getTransferTaskId());
            if (task == null || !QqTransferMarker.isTemporary(task.getRequestPayload())
                    || !Objects.equals(task.getSavedPath(), job.getSavedPath())
                    || !Objects.equals(QqTransferMarker.targetPath(task.getRequestPayload()), job.getTargetPath())) return;
            shareUrl = task.getShareUrl(); originalUrl = task.getOriginalUrl(); movieId = task.getMovieId(); discoveryId = task.getDiscoveryResultId();
        } else if ("XUNLEI".equals(job.getProvider())) {
            var task = xunleiTaskService.getById(job.getTransferTaskId());
            if (task == null || !QqTransferMarker.isTemporary(task.getRequestPayload())
                    || !Objects.equals(task.getSavedPath(), job.getSavedPath())
                    || !Objects.equals(QqTransferMarker.targetPath(task.getRequestPayload()), job.getTargetPath())) return;
            shareUrl = task.getShareUrl(); originalUrl = task.getOriginalUrl(); movieId = task.getMovieId(); discoveryId = task.getDiscoveryResultId();
        } else return;
        if (shareUrl == null || shareUrl.isBlank() || originalUrl == null || !Objects.equals(job.getMovieId(), movieId)
                || !Objects.equals(job.getDiscoveryResultId(), discoveryId)) return;
        var link = resourceLinkService.getById(job.getResourceLinkId());
        var discovery = discoveryService.getById(job.getDiscoveryResultId());
        if (link == null || discovery == null || !job.getResourceLinkId().equals(discovery.getResourceLinkId())
                || !job.getProvider().equals(link.getProvider()) || !job.getProvider().equals(discovery.getProvider())
                || !movieId.equals(link.getMovieId()) || !movieId.equals(discovery.getMovieId())
                || !shareUrl.equals(link.getUrl()) || !shareUrl.equals(discovery.getShareUrl())
                || !originalUrl.equals(discovery.getOriginalUrl()) || !originalUrl.equals(link.getSourceUrl())
                || !"RESOURCE_HUB".equals(link.getSource())) return;
        String hash = ResourceHubHashUtils.sha256(shareUrl);
        // Compare the current binding and origin in the write itself; a later permanent rebind survives cleanup.
        boolean invalidated = resourceLinkService.update(new UpdateWrapper<ResourceLink>()
                .eq("id", link.getId()).eq("movie_id", movieId).eq("provider", job.getProvider())
                .eq("url", shareUrl).eq("url_hash", hash).eq("source", "RESOURCE_HUB").eq("source_url", originalUrl)
                .eq(link.getSourceRef() != null, "source_ref", link.getSourceRef()).isNull(link.getSourceRef() == null, "source_ref")
                .eq(link.getUpdatedAt() != null, "updated_at", link.getUpdatedAt()).isNull(link.getUpdatedAt() == null, "updated_at")
                .set("status", "DELETED").set("link_status", "INVALID").set("deleted_at", now).set("validated_at", now)
                .set("last_check_error", "QQ 群临时转存已按计划清理").set("updated_at", now));
        if (!invalidated) return;
        discoveryService.update(new UpdateWrapper<ResourceDiscoveryResult>().eq("id", discoveryId)
                .eq("resource_link_id", job.getResourceLinkId()).eq("provider", job.getProvider()).eq("movie_id", movieId)
                .eq("share_url", shareUrl).eq("share_url_hash", hash).eq("original_url", originalUrl)
                .eq(discovery.getUpdatedAt() != null, "updated_at", discovery.getUpdatedAt()).isNull(discovery.getUpdatedAt() == null, "updated_at")
                .set("status", "IGNORED").set("failure_reason", "QQ 群临时转存已按计划清理").set("updated_at", now));
    }

    private String trim(String value, int maxLength) {
        if (value == null || value.isBlank()) return "未知错误";
        String text = value.trim();
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
