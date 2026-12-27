package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.MaterialFiles;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IResourceHubTaskService;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** A lease covers remote calls. A revision check fences a worker whose lease was reclaimed. */
@Service
class MaterialTaskStore {
    static final String TYPE = "QQ_MATERIAL_TRANSFER";
    static final long RETENTION_MS = 60_000;
    private static final long LEASE_MS = 300_000;
    private final IResourceHubTaskService tasks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    MaterialTaskStore(IResourceHubTaskService tasks, JdbcTemplate jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    enum Phase { PLANNING, TRANSFERRING, SHARING, SHARED, TRASHING, CLEANED, REJECTED, REVIEW }

    static class State {
        public long revision;
        public long leaseUntil;
        public Phase phase = Phase.PLANNING;
        public String title;
        public String source;
        public String account;
        public String destination;
        public String shareTaskId;
        public String quarkShareId;
        public String shareUrl;
        public boolean shareAttempted;
        public long recoverUntil;
        public long confirmedAt;
        public long cleanupAt;
        public long trashStartedAt;
        public List<MaterialFiles.Entry> quarkFiles;
        public QuarkShareClient.MaterialFolder quarkFolder;
        public BaiduWebClient.TransferPlan baiduPlan;
        public BaiduWebClient.DestinationEvidence baiduFolder;
    }

    record Claim(ResourceHubTask task, State state) {}

    ResourceHubTask findOpen(String requestHash, boolean locked) {
        return tasks.getOne(new QueryWrapper<ResourceHubTask>().eq("task_type", TYPE).isNull("movie_id")
                .eq("keyword", requestHash).and(q -> q.eq("status", "RUNNING").or()
                        .eq("status", "FAILED").apply("JSON_UNQUOTE(JSON_EXTRACT(payload, '$.phase')) IN ('TRANSFERRING','SHARING','SHARED','TRASHING','REVIEW')"))
                .orderByDesc("id").last(locked ? "LIMIT 1 FOR UPDATE" : "LIMIT 1"), false);
    }

    Claim acquire(String requestHash, String provider, String title, String source) {
        return transactions.execute(tx -> {
            // Serialize the first insert on the existing cleanup setting, never while calling a drive.
            jdbc.queryForObject("SELECT id FROM sys_config WHERE config_key=? FOR UPDATE", Long.class,
                    QqTransferCleanupSettings.KEY_ENABLED);
            ResourceHubTask existing = findOpen(requestHash, true);
            if (existing != null) return claim(existing);
            var state = new State();
            state.title = title;
            state.source = source;
            state.leaseUntil = System.currentTimeMillis() + LEASE_MS;
            LocalDateTime now = LocalDateTime.now();
            var task = new ResourceHubTask();
            task.setTaskType(TYPE);
            task.setKeyword(requestHash);
            task.setSource(provider);
            task.setStatus("RUNNING");
            task.setPriority(0);
            task.setAttempts(1);
            task.setMaxAttempts(1);
            task.setCreatedAt(now);
            task.setStartedAt(now);
            task.setUpdatedAt(now);
            task.setScheduledAt(local(state.leaseUntil));
            task.setPayload(encode(state));
            if (!tasks.save(task) || task.getId() == null) throw new IllegalStateException("MATERIAL_TASK_NOT_SAVED");
            return new Claim(task, state);
        });
    }

    private QueryWrapper<ResourceHubTask> active() {
        return new QueryWrapper<ResourceHubTask>().eq("task_type", TYPE).isNull("movie_id").eq("status", "RUNNING");
    }

    List<ResourceHubTask> due() {
        return tasks.list(active().le("scheduled_at", LocalDateTime.now()).orderByAsc("scheduled_at", "id").last("LIMIT 10"));
    }

    Claim claim(ResourceHubTask task) {
        if (!"RUNNING".equals(task.getStatus()) && !"FAILED".equals(task.getStatus())) return null;
        State state;
        try { state = json.readValue(task.getPayload(), State.class); }
        catch (Exception invalid) { throw new IllegalStateException("MATERIAL_TASK_INVALID"); }
        long now = System.currentTimeMillis();
        if ("FAILED".equals(task.getStatus()) && !recoverable(state.phase)) return null;
        if ("RUNNING".equals(task.getStatus()) && state.leaseUntil > now) return null;
        if (!Set.of("BAIDU", "QUARK").contains(task.getSource()) || state.phase == null || state.revision < 0
                || state.phase == Phase.SHARED && state.confirmedAt <= 0
                || state.confirmedAt > 0 && state.cleanupAt != state.confirmedAt + RETENTION_MS) {
            throw new IllegalStateException("MATERIAL_TASK_INVALID");
        }
        var claim = new Claim(task, state);
        long lease = now + LEASE_MS;
        if (state.phase == Phase.SHARED && state.cleanupAt > now) lease = Math.min(lease, state.cleanupAt);
        persist(claim, "RUNNING", null, lease, true);
        return claim;
    }

    private boolean recoverable(Phase phase) {
        return phase == Phase.TRANSFERRING || phase == Phase.SHARING || phase == Phase.SHARED || phase == Phase.TRASHING;
    }

    void checkpoint(Claim claim) {
        persist(claim, "RUNNING", null, System.currentTimeMillis() + LEASE_MS, true);
    }

    void release(Claim claim, String error) {
        State state = claim.state();
        String status = switch (state.phase) {
            case CLEANED -> "SUCCEEDED";
            case REJECTED, REVIEW -> "FAILED";
            default -> "RUNNING";
        };
        long now = System.currentTimeMillis();
        long next = state.phase == Phase.SHARED ? Math.max(state.cleanupAt, now + 1_000) : now + 10_000;
        persist(claim, status, error, next, false);
    }

    private void persist(Claim claim, String status, String error, long due, boolean leased) {
        ResourceHubTask task = claim.task();
        State state = claim.state();
        if (state.revision < 0) throw new IllegalStateException("MATERIAL_LEASE_LOST");
        long previous = state.revision;
        state.revision = previous + 1;
        state.leaseUntil = leased ? due : 0;
        String payload = encode(state);
        var update = new UpdateWrapper<ResourceHubTask>().eq("id", task.getId()).eq("task_type", TYPE)
                .isNull("movie_id").eq("status", task.getStatus()).eq("source", task.getSource()).eq("keyword", task.getKeyword())
                .apply("CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.revision')) AS UNSIGNED) = {0}", previous)
                .set("payload", payload).set("status", status).set("last_error", error)
                .set("scheduled_at", local(due)).set("updated_at", LocalDateTime.now());
        if ("RUNNING".equals(status)) update.setSql("finished_at = NULL");
        else update.set("finished_at", LocalDateTime.now());
        try {
            if (!tasks.update(update)) throw new IllegalStateException("MATERIAL_LEASE_LOST");
        } catch (RuntimeException lost) {
            state.revision = -1;
            throw lost;
        }
        task.setPayload(payload);
        task.setStatus(status);
    }

    private String encode(State state) {
        try { return json.writeValueAsString(state); }
        catch (Exception invalid) { throw new IllegalStateException("MATERIAL_TASK_INVALID"); }
    }

    private static LocalDateTime local(long millis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }
}
