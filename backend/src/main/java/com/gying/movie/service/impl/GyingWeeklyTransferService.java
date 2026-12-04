package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.dto.GyingWeeklyTransferSchedule;
import com.gying.movie.service.IResourceHubTaskService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Set;
import java.util.Map;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single backend instance. Never consumes generic discovery/transfer queues. */
@Service
public class GyingWeeklyTransferService {
    private static final Logger log = LoggerFactory.getLogger(GyingWeeklyTransferService.class);
    private final ResourceHubProperties properties;
    private final GyingWeeklyTransferSettings settings;
    private final GyingSourceWorkflowService workflow;
    private final IResourceHubTaskService tasks;
    private final ObjectMapper mapper;
    private final AtomicBoolean running = new AtomicBoolean();

    public GyingWeeklyTransferService(ResourceHubProperties properties, GyingWeeklyTransferSettings settings,
            GyingSourceWorkflowService workflow, IResourceHubTaskService tasks, ObjectMapper mapper) {
        this.properties = properties; this.settings = settings; this.workflow = workflow;
        this.tasks = tasks; this.mapper = mapper;
    }

    @Scheduled(fixedDelayString = "${resource-hub.worker.fixed-delay-ms:60000}")
    public void runDue() {
        if (!properties.isEnabled() || !properties.getWorker().isEnabled() || !running.compareAndSet(false, true)) return;
        try { runOne(); }
        catch (Exception e) { log.warn("Scheduled GYING video workflow failed: {}", e.getClass().getSimpleName()); }
        finally { running.set(false); }
    }

    private void runOne() throws Exception {
        var schedule = settings.claimDue();
        if (schedule == null) return;
        var task = new ResourceHubTask();
        task.setTaskType("WEEKLY_TRANSFER"); task.setSource("GYING_WEEKLY"); task.setKeyword(schedule.getTypeCode());
        task.setStatus("RUNNING"); task.setStartedAt(LocalDateTime.now());
        task.setPayload(mapper.writeValueAsString(Map.of("typeCode", schedule.getTypeCode(),
                "intervalDays", schedule.getIntervalDays(), "maxItemsPerSource", schedule.getMaxItems(),
                "sources", List.of("WEEKLY_POPULAR", "RECENT"))));
        var items = new ArrayList<Map<String, Object>>();
        var sourceResults = new ArrayList<Map<String, Object>>();
        String status = "SUCCEEDED";
        try {
            ResourceHubTask persisted = tasks.enqueue(task);
            if (persisted == null || persisted.getId() == null) {
                throw new IllegalStateException("Weekly audit task was not persisted");
            }
            task.setId(persisted.getId());
            var seen = new HashSet<String>();
            for (String source : List.of("WEEKLY_POPULAR", "RECENT")) {
                try {
                    boolean succeeded = processSource(schedule, source, seen, items);
                    sourceResults.add(Map.of("source", source, "status", succeeded ? "SUCCEEDED" : "FAILED"));
                    if (!succeeded) status = "FAILED";
                } catch (Exception e) {
                    sourceResults.add(Map.of("source", source, "status", "FAILED", "errorType", e.getClass().getSimpleName()));
                    status = "FAILED";
                }
            }
        } catch (Exception e) {
            status = "FAILED"; task.setLastError("Scheduled video workflow: " + e.getClass().getSimpleName());
        } finally {
            task.setStatus(status); task.setFinishedAt(LocalDateTime.now()); task.setUpdatedAt(LocalDateTime.now());
            task.setPayload(mapper.writeValueAsString(Map.of("typeCode", schedule.getTypeCode(),
                    "intervalDays", schedule.getIntervalDays(), "maxItemsPerSource", schedule.getMaxItems(),
                    "sources", sourceResults, "items", items)));
            if (task.getId() != null) tasks.updateById(task);
            settings.finished(schedule.getTypeCode(), status, task.getId());
        }
    }

    private boolean processSource(GyingWeeklyTransferSchedule schedule, String source, Set<String> seen,
            List<Map<String, Object>> items) {
        var candidates = "RECENT".equals(source)
                ? workflow.recentTransferCandidates(schedule.getTypeCode(), schedule.getMaxItems())
                : workflow.weeklyPopularCandidates(schedule.getTypeCode(), schedule.getMaxItems());
        if (candidates == null || candidates.isEmpty()) throw new IllegalStateException("Video source is empty");
        var selected = new LinkedHashSet<String>();
        for (var candidate : candidates) {
            if (selected.size() >= schedule.getMaxItems()) break;
            String mid = candidate != null && candidate.get("mid") instanceof String text ? text : "";
            if (candidate == null || !schedule.getTypeCode().equals(candidate.get("typeCode"))
                    || !mid.matches("[A-Za-z0-9]+")) throw new IllegalStateException("Video source identity mismatch");
            selected.add(mid);
        }
        boolean succeeded = true;
        for (String mid : selected) {
            if (!seen.add(mid)) {
                items.add(Map.of("mid", mid, "source", source, "status", "DUPLICATE_SKIPPED"));
                continue;
            }
            try {
                var outcome = workflow.ensureWeeklyMovieResource(schedule.getTypeCode(), mid);
                String itemStatus = String.valueOf(outcome.getOrDefault("status", "UNKNOWN"));
                items.add(Map.of("mid", mid, "source", source, "status", itemStatus));
                if (!Set.of("PUBLISHED", "ALREADY_PUBLISHED").contains(itemStatus)) succeeded = false;
            } catch (Exception e) {
                items.add(Map.of("mid", mid, "source", source, "status", "FAILED",
                        "errorType", e.getClass().getSimpleName()));
                succeeded = false;
            }
        }
        return succeeded;
    }
}
