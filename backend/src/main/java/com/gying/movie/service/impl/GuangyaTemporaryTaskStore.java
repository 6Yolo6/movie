package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Allocation uses the movie row lock; every later mutation is protected by payload revision CAS. */
@Service
public class GuangyaTemporaryTaskStore {
    public static final String TYPE = "GUANGYA_QQ_TRANSFER";
    static final String MATERIAL = "GUANGYA_MATERIAL_TRANSFER";
    private final IResourceHubTaskService tasks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public GuangyaTemporaryTaskStore(IResourceHubTaskService tasks, JdbcTemplate jdbc,
            TransactionTemplate transactions, ObjectMapper json) {
        this(tasks, jdbc, transactions, json, Clock.systemDefaultZone());
    }
    GuangyaTemporaryTaskStore(IResourceHubTaskService tasks, JdbcTemplate jdbc,
            TransactionTemplate transactions, ObjectMapper json, Clock clock) {
        this.tasks = tasks; this.jdbc = jdbc; this.transactions = transactions; this.json = json; this.clock = clock;
    }
    public record Claimed(ResourceHubTask task, GuangyaTemporaryTaskState state, String owner) { }

    public ResourceHubTask findOrCreate(ResourceDiscoveryResult source, String userKey, String url,
            String code, String shareId, String parentId, String resourceName) {
        return allocate(source.getMovieId(), source.getId(), userKey, url, code, shareId, parentId, resourceName, null);
    }

    ResourceHubTask material(String userKey, String url, String code, String shareId, String parentId, String digest) {
        return allocate(null, null, userKey, url, code, shareId, parentId, "学习资料", digest);
    }

    private ResourceHubTask allocate(String movieId, Long discoveryId, String userKey, String url,
            String code, String shareId, String parentId, String resourceName, String digest) {
        boolean material = digest != null;
        String type = material ? MATERIAL : TYPE;
        String hash = ResourceHubHashUtils.sha256(url + "\n" + Objects.toString(code, ""));
        String scope = material ? "material:" + digest : movieId;
        String request = ResourceHubHashUtils.sha256(Objects.toString(userKey, "") + "\n" + scope + "\n" + hash);
        ResourceHubTask result = transactions.execute(tx -> {
            if (material) {
                // Serialize allocation across tabs and workers, even before the first task exists.
                jdbc.queryForObject("SELECT id FROM sys_config WHERE config_key=? FOR UPDATE", Long.class,
                        MaterialGrantService.key(shareId));
            } else {
                List<String> movie = jdbc.queryForList("SELECT id FROM movie_metadata WHERE id=? AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE",
                        String.class, movieId);
                if (movie.size() != 1) throw new IllegalStateException("GUANGYA_MOVIE_UNAVAILABLE");
            }
            ResourceHubTask existing = tasks.getOne(new QueryWrapper<ResourceHubTask>()
                    .eq("task_type", type).eq(!material, "movie_id", movieId).isNull(material, "movie_id")
                    .apply("JSON_UNQUOTE(JSON_EXTRACT(payload, '$.requestHash')) = {0}", request)
                    .orderByDesc("id").last("LIMIT 1 FOR UPDATE"), false);
            if (existing != null) {
                GuangyaTemporaryTaskState state = read(existing);
                if (!request.equals(state.getRequestHash()) || !hash.equals(state.getSourceUrlHash())
                        || !url.equals(state.getSourceUrl()) || !Objects.equals(code, state.getSourceCode())
                        || !Objects.equals(movieId, state.getMovieId()) || !Objects.equals(digest, state.getMaterialDigest())) throw new IllegalStateException("GUANGYA_SCOPE_CHANGED");
                boolean cleaned = "SUCCEEDED".equals(existing.getStatus()) && "CLEANED".equals(state.getPhase());
                boolean neverSentBudget = "FAILED".equals(existing.getStatus()) && "BUDGET_REJECTED".equals(state.getPhase())
                        && !state.isDirectoryIntent() && !state.isTransferIntent() && !state.isShareIntent() && state.getDirectoryId() == null;
                if (!cleaned && !neverSentBudget) return existing;
            }
            LocalDateTime now = LocalDateTime.now(clock);
            GuangyaTemporaryTaskState state = new GuangyaTemporaryTaskState();
            state.setMovieId(movieId); state.setSourceDiscoveryId(discoveryId); state.setMaterialDigest(digest); state.setSourceUrl(url);
            state.setSourceUrlHash(hash); state.setSourceCode(code); state.setSourceShareId(shareId); state.setRequestHash(request);
            state.setScopeKey(UUID.randomUUID().toString()); state.setParentId(parentId); state.setResourceName(resourceName);
            ResourceHubTask task = new ResourceHubTask();
            task.setTaskType(type); task.setMovieId(movieId); task.setSource("GUANGYA"); task.setStatus("PENDING");
            task.setPriority(0); task.setAttempts(0); task.setMaxAttempts(3); task.setScheduledAt(now); task.setCreatedAt(now); task.setUpdatedAt(now);
            task.setPayload(write(state));
            if (!tasks.save(task) || task.getId() == null || task.getId() <= 0) throw new IllegalStateException("GUANGYA_TASK_NOT_PERSISTED");
            state.setDirectoryName("GYing-QQ-Guangya-" + task.getId() + "-" + state.getScopeKey());
            state.setShareTitle(resourceName + " [" + state.getScopeKey() + "]");
            persist(task, state, "PENDING", null);
            return task;
        });
        if (result == null) throw new IllegalStateException("GUANGYA_TASK_NOT_PERSISTED");
        return result;
    }

    public GuangyaTemporaryTaskState read(ResourceHubTask task) {
        if (task == null || !(TYPE.equals(task.getTaskType()) || MATERIAL.equals(task.getTaskType())) || task.getId() == null || task.getPayload() == null)
            throw new IllegalStateException("GUANGYA_TASK_INVALID");
        try {
            GuangyaTemporaryTaskState state = json.readValue(task.getPayload(), GuangyaTemporaryTaskState.class);
            if (MATERIAL.equals(task.getTaskType())) {
                if (state.getMovieId() != null || state.getSourceDiscoveryId() != null || state.getMaterialDigest() == null
                        || !state.getMaterialDigest().matches("[a-f0-9]{40}")
                        || !com.gying.movie.client.GuangyaWebClient.shareId(state.getSourceUrl()).equals(state.getSourceShareId()))
                    throw new IllegalStateException("GUANGYA_TASK_INVALID");
            } else if (state.getSourceDiscoveryId() == null || state.getMaterialDigest() != null) {
                throw new IllegalStateException("GUANGYA_TASK_INVALID");
            }
            if (state.getVersion() != 1 || state.getRevision() < 0 || state.getScopeKey() == null
                    || !state.getScopeKey().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    || !Objects.equals(task.getMovieId(), state.getMovieId())
                    || state.getSourceUrl() == null || state.getSourceUrlHash() == null || state.getRequestHash() == null
                    || state.getParentId() == null || state.getPhase() == null) throw new IllegalStateException("GUANGYA_TASK_INVALID");
            return state;
        } catch (Exception ignored) { throw new IllegalStateException("GUANGYA_TASK_INVALID"); }
    }

    public Claimed claim(Long taskId) {
        ResourceHubTask task = taskId == null ? null : tasks.getById(taskId);
        if (task == null || !(TYPE.equals(task.getTaskType()) || MATERIAL.equals(task.getTaskType())) || !List.of("PENDING", "RUNNING").contains(task.getStatus())) return null;
        GuangyaTemporaryTaskState state = read(task);
        long now = clock.millis();
        if (state.getLeaseOwner() != null && state.getLeaseUntil() > now) return null;
        String owner = UUID.randomUUID().toString(); state.setLeaseOwner(owner); state.setLeaseUntil(now + 120_000);
        if (task.getStartedAt() == null) task.setStartedAt(LocalDateTime.now(clock));
        try { persist(task, state, "RUNNING", null); return new Claimed(task, state, owner); }
        catch (IllegalStateException conflict) { return null; }
    }

    public void save(Claimed claim) {
        if (!claim.owner().equals(claim.state().getLeaseOwner()) || claim.state().getLeaseUntil() <= clock.millis())
            throw new IllegalStateException("GUANGYA_LEASE_LOST");
        claim.state().setLeaseUntil(clock.millis() + 120_000);
        persist(claim.task(), claim.state(), "CLEANED".equals(claim.state().getPhase()) ? "SUCCEEDED"
                : List.of("REJECTED", "BUDGET_REJECTED").contains(claim.state().getPhase()) && !claim.state().isDirectoryIntent() ? "FAILED" : "RUNNING", claim.state().getFailureCode());
    }
    public void release(Claimed claim) {
        if (claim == null || !claim.owner().equals(claim.state().getLeaseOwner())) return;
        claim.state().setLeaseOwner(null); claim.state().setLeaseUntil(0);
        try { persist(claim.task(), claim.state(), claim.task().getStatus(), claim.state().getFailureCode()); }
        catch (IllegalStateException ignored) { }
    }
    public ResourceHubTask get(Long id) { return id == null ? null : tasks.getById(id); }
    public List<ResourceHubTask> runnable() {
        return tasks.list(new QueryWrapper<ResourceHubTask>().in("task_type", TYPE, MATERIAL)
                .in("status", List.of("PENDING", "RUNNING"))
                        .le("scheduled_at", LocalDateTime.now(clock))
                .apply("COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.leaseUntil')) AS UNSIGNED), 0) <= {0}", clock.millis())
                .apply("COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.phase')), '') NOT IN ('REVIEW_REQUIRED', 'CLEANED', 'REJECTED', 'BUDGET_REJECTED')")
                .apply("(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.phase')) <> 'SHARED' OR CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.deleteAfter')) AS UNSIGNED) <= {0})", clock.millis())
                .apply("(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.phase')) <> 'ORPHAN' OR CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.orphanDeleteAfter')) AS UNSIGNED) <= {0})", clock.millis())
                                .orderByAsc("CASE WHEN CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.deleteAfter')) AS UNSIGNED) > 0 AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.deleteAfter')) AS UNSIGNED) <= " + clock.millis()
                        + " OR CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.orphanDeleteAfter')) AS UNSIGNED) > 0 AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.orphanDeleteAfter')) AS UNSIGNED) <= " + clock.millis() + " THEN 0 ELSE 1 END")
                .orderByAsc("scheduled_at").orderByAsc("id").last("LIMIT 10"));
    }

    private void persist(ResourceHubTask task, GuangyaTemporaryTaskState state, String status, String failure) {
        long revision = state.getRevision(); state.setRevision(revision + 1);
        String payload = write(state); LocalDateTime now = LocalDateTime.now(clock);
        long due = "SHARED".equals(state.getPhase()) && state.getDeleteAfter() > 0 ? state.getDeleteAfter()
                : "ORPHAN".equals(state.getPhase()) && state.getOrphanDeleteAfter() > 0 ? state.getOrphanDeleteAfter() : clock.millis() + 10_000;
        // A past immutable cleanup deadline must not pin failed scopes to the front forever.
        if (due <= clock.millis()) due = clock.millis() + 10_000;
        LocalDateTime nextPoll = "RUNNING".equals(status) ? LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(due), clock.getZone()) : now;
        UpdateWrapper<ResourceHubTask> update = new UpdateWrapper<ResourceHubTask>()
                .eq("id", task.getId()).eq("task_type", task.getTaskType())
                .eq(task.getMovieId() != null, "movie_id", task.getMovieId()).isNull(task.getMovieId() == null, "movie_id").eq("status", task.getStatus())
                .apply("CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.revision')) AS UNSIGNED) = {0}", revision)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(payload, '$.scopeKey')) = {0}", state.getScopeKey())
                .set("payload", payload).set("status", status).set("last_error", failure).set("updated_at", now).set("scheduled_at", nextPoll)
                .set(task.getStartedAt() != null, "started_at", task.getStartedAt())
                .set("SUCCEEDED".equals(status), "finished_at", now);
        if (!tasks.update(update)) { state.setRevision(revision); throw new IllegalStateException("GUANGYA_PROGRESS_NOT_PERSISTED"); }
        task.setPayload(payload); task.setStatus(status); task.setUpdatedAt(now); task.setLastError(failure); task.setScheduledAt(nextPoll);
        if ("SUCCEEDED".equals(status)) task.setFinishedAt(now);
    }
    private String write(GuangyaTemporaryTaskState state) {
        try { return json.writeValueAsString(state); }
        catch (Exception ignored) { throw new IllegalStateException("GUANGYA_PAYLOAD_INVALID"); }
    }
}
