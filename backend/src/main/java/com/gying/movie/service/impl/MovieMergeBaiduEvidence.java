package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

/** Only a fully reconciled, expired scoped share is immutable merge history. */
final class MovieMergeBaiduEvidence {
    private static final String CLEANED = "百度搜索临时资源已按计划彻底清理";
    private MovieMergeBaiduEvidence() { }

    static void collect(List<Map<String,Object>> jobs, Map<String,Map<String,Map<String,Object>>> index,
                        ObjectMapper json, Set<String> settled) {
        var counts = new HashMap<String,Integer>();
        for (var job : jobs) counts.merge(String.valueOf(job.get("transfer_task_id")), 1, Integer::sum);
        for (var job : jobs) {
            String id = String.valueOf(job.get("transfer_task_id"));
            if (counts.get(id) != 1) continue;
            var task = index.get("baidu_transfer_task").get(id);
            var discovery = index.get("resource_discovery_result").get(String.valueOf(job.get("discovery_result_id")));
            var link = index.get("resource_link").get(String.valueOf(job.get("resource_link_id")));
            if (task == null || discovery == null || link == null) continue;
            try {
                if (!closed(job, task, discovery, link, index.get("resource_discovery_result"), json)) continue;
            } catch (Exception malformed) { continue; }
            settled.add(MovieMergeTransferEvidence.key("baidu_temporary_cleanup_job",job));
            settled.add(MovieMergeTransferEvidence.key("baidu_transfer_task",task));
            settled.add(MovieMergeTransferEvidence.key("resource_discovery_result",discovery));
            settled.add(MovieMergeTransferEvidence.key("resource_link",link));
        }
    }

    private static boolean closed(Map<String,Object> job, Map<String,Object> task, Map<String,Object> clone,
            Map<String,Object> link, Map<String,Map<String,Object>> discoveries, ObjectMapper json) throws Exception {
        for (var row : List.of(job,task,clone,link)) {
            if (!(row.get("id") instanceof Number id) || id.longValue() <= 0 || job.get("movie_id") == null
                    || !job.get("movie_id").equals(row.get("movie_id"))) return false;
        }
        for (var row : List.of(job,task)) {
            if (!"SUCCEEDED".equals(row.get("status")) || row.get("last_error") != null || row.get("lease_owner") != null
                    || row.get("lease_until") != null || time(row.get("finished_at")) == null) return false;
        }
        for (var key : List.of("scope_key","account_uid","discovery_result_id","share_confirmed_at","original_url",
                "original_url_hash","share_url_hash")) {
            if (job.get(key) == null || !job.get(key).equals(task.get(key))) return false;
        }
        String scope = (String)job.get("scope_key"), path = (String)job.get("target_path");
        if (!"PERMANENT".equals(job.get("delete_mode")) || !"SHARED".equals(task.get("phase"))
                || !path.equals(task.get("saved_path")) || !path.endsWith("/baidu-" + task.get("id"))
                || !job.get("plan_json").equals(task.get("response_payload"))
                || !job.get("evidence_json").equals(task.get("cleanup_evidence"))) return false;
        var scoped = new BaiduTransferTask();
        scoped.setId(((Number)task.get("id")).longValue()); scoped.setScopeKey(scope);
        scoped.setSearchRequestHash((String)task.get("search_request_hash"));
        scoped.setRequestPayload((String)task.get("request_payload"));
        BaiduTemporaryScope.requireTarget(scoped,path);
        var deadline = time(job.get("share_confirmed_at")).plusMinutes(BaiduTemporaryScope.retentionMinutes(scoped));
        var finished = time(job.get("finished_at"));
        if (!deadline.equals(time(job.get("delete_after"))) || finished.isBefore(deadline)
                || finished.isBefore(time(task.get("finished_at")))) return false;
        var plan = json.readValue((String)job.get("plan_json"), BaiduWebClient.TransferPlan.class);
        var evidence = json.readValue((String)job.get("evidence_json"), BaiduWebClient.DestinationEvidence.class);
        var recycle = json.readValue((String)job.get("recycle_evidence"), BaiduWebClient.RecycleEvidence.class);
        if (!BaiduWebClient.matchesDestinationEvidence(plan,evidence) || !path.equals(evidence.destination())
                || !evidence.accountUid().equals(job.get("account_uid")) || !evidence.directoryId().equals(job.get("directory_id"))
                || !new BaiduWebClient.RecycleEvidence(evidence.accountUid(),path,evidence.directoryId()).equals(recycle)) return false;
        String original = (String)task.get("original_url"), share = (String)task.get("share_url");
        var source = discoveries.get(json.readTree(scoped.getRequestPayload()).path("sourceDiscoveryId").asText());
        if (source == null || source == clone || !job.get("movie_id").equals(source.get("movie_id"))
                || !"BAIDU".equals(source.get("provider")) || !original.equals(source.get("original_url"))
                || !job.get("original_url_hash").equals(source.get("original_url_hash"))
                || !BaiduWebClient.normalizeShareUrl(original,plan.code()).equals(plan.sourceUrl())
                || share == null || share.isBlank() || !ResourceHubHashUtils.sha256(share).equals(job.get("share_url_hash"))
                || !ResourceHubHashUtils.sha256(original).equals(job.get("original_url_hash"))) return false;
        return "QQ_BOT".equals(clone.get("source")) && "BAIDU".equals(clone.get("provider")) && "DISK".equals(clone.get("resource_type"))
                && (BaiduTemporaryScope.DISCOVERY_PREFIX + scope).equals(clone.get("source_ref"))
                && original.equals(clone.get("original_url")) && job.get("original_url_hash").equals(clone.get("original_url_hash"))
                && share.equals(clone.get("share_url")) && job.get("share_url_hash").equals(clone.get("share_url_hash"))
                && "IGNORED".equals(clone.get("status")) && CLEANED.equals(clone.get("failure_reason"))
                && link.get("id").equals(clone.get("resource_link_id")) && "BAIDU".equals(link.get("provider"))
                && "DISK".equals(link.get("type")) && BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.get("source"))
                && scope.equals(link.get("source_ref")) && original.equals(link.get("source_url"))
                && share.equals(link.get("url")) && job.get("share_url_hash").equals(link.get("url_hash"))
                && "DELETED".equals(link.get("status")) && "INVALID".equals(link.get("link_status"))
                && time(link.get("deleted_at")) != null && CLEANED.equals(link.get("last_check_error"));
    }

    private static LocalDateTime time(Object value) {
        return value instanceof Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime)value;
    }
}
