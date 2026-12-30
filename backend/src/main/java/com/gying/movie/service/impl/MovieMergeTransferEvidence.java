package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed temporary transfers retain their original intent and cleanup proof during a movie merge. */
final class MovieMergeTransferEvidence {
    private static final String CLEANED = "QQ 群临时转存已按计划清理";
    private MovieMergeTransferEvidence() { }

    static String key(String table, Map<String,Object> row) { return table + ":" + text(row.get("id")); }

    static Set<String> cleanedReferences(Map<String,List<Map<String,Object>>> all, ObjectMapper json) {
        Map<String,Map<String,Map<String,Object>>> indices = new HashMap<>();
        for (String table : List.of("quark_transfer_task", "xunlei_transfer_task", "baidu_transfer_task", "resource_discovery_result", "resource_link")) {
            Map<String,Map<String,Object>> rows = new HashMap<>();
            for (Map<String,Object> row : all.getOrDefault(table, List.of())) rows.put(text(row.get("id")), row);
            indices.put(table, rows);
        }
        Map<String,Integer> jobsPerTask = new HashMap<>();
        List<Map<String,Object>> jobs = all.getOrDefault("qq_transfer_cleanup_job", List.of());
        for (Map<String,Object> job : jobs) jobsPerTask.merge(taskKey(job), 1, Integer::sum);
        Set<String> cleaned = new HashSet<>();
        for (Map<String,Object> job : jobs) {
            String provider = text(job.get("provider"));
            String table = switch (provider) { case "QUARK" -> "quark_transfer_task"; case "XUNLEI" -> "xunlei_transfer_task"; default -> null; };
            if (table == null || jobsPerTask.get(taskKey(job)) != 1) continue;
            Map<String,Object> task = indices.get(table).get(text(job.get("transfer_task_id")));
            Map<String,Object> discovery = indices.get("resource_discovery_result").get(text(job.get("discovery_result_id")));
            Map<String,Object> link = indices.get("resource_link").get(text(job.get("resource_link_id")));
            if (!closed(job, task, discovery, link, provider, json)) continue;
            cleaned.add(key("qq_transfer_cleanup_job", job));
            cleaned.add(key(table, task));
            cleaned.add(key("resource_discovery_result", discovery));
            cleaned.add(key("resource_link", link));
        }
        for (String table : List.of("quark_transfer_task", "xunlei_transfer_task")) {
            String provider = table.startsWith("quark") ? "QUARK" : "XUNLEI";
            for (Map<String,Object> task : all.getOrDefault(table, List.of())) {
                if (jobsPerTask.containsKey(provider + ":" + text(task.get("id")))) continue;
                Map<String,Object> discovery = indices.get("resource_discovery_result").get(text(task.get("discovery_result_id")));
                if (failedBeforeWrite(task, discovery, provider, json)) cleaned.add(key(table, task));
            }
        }
        MovieMergeBaiduEvidence.collect(all.getOrDefault("baidu_temporary_cleanup_job", List.of()), indices, json, cleaned);
        return Set.copyOf(cleaned);
    }

    private static boolean failedBeforeWrite(Map<String,Object> task, Map<String,Object> discovery, String provider, ObjectMapper json) {
        if (!positive(task.get("id")) || !"FAILED".equals(task.get("status")) || !"1".equals(text(task.get("attempts")))
                || date(task.get("finished_at")) == null
                || !text(task.get("saved_path")).isBlank() || !text(task.get("share_url")).isBlank()
                || !text(task.get("share_url_hash")).isBlank() || !text(task.get("response_payload")).isBlank()
                || discovery == null || !text(task.get("movie_id")).equals(discovery.get("movie_id"))
                || !provider.equals(discovery.get("provider"))) return false;
        String failure = text(task.get("last_error"));
        boolean unavailable = "QUARK".equals(provider) && Set.of("read Quark share directory failed: 好友已取消了分享",
                "read Quark share directory failed: 分享地址已失效").contains(failure);
        boolean sourceReadFailure = provider.equals("QUARK")
                ? unavailable || Set.of("Quark source movie directory scan limit reached", "read Quark share directory failed").contains(failure)
                : failure.equals("Xunlei share contains no video files");
        if (!sourceReadFailure) return false;
        String request = text(task.get("request_payload"));
        try {
            JsonNode marker = json.readTree(request);
            if (marker == null || !marker.isObject() || !QqTransferMarker.isTemporary(request)
                    || marker.has(QqTransferMarker.QUARK_ACCOUNT_ID)) return false;
            Set<String> keys = new HashSet<>(); marker.fieldNames().forEachRemaining(keys::add);
            if (unavailable && (!"FAILED".equals(discovery.get("status")) || !failure.equals(discovery.get("failure_reason"))
                    || discovery.get("resource_link_id") != null || discovery.get("share_url") != null || discovery.get("share_url_hash") != null
                    || !"VERIFICATION".equals(QqTransferMarker.quarkExecutionState(request)))) return false;
            if ("QUARK".equals(provider) && QqTransferMarker.hasOneMinuteRetention(request)) keys.remove("cleanupRetentionMinutes");
            if (!keys.equals(Set.of("origin", "targetPath"))
                    && !(provider.equals("QUARK") && keys.equals(Set.of("origin", "targetPath", QqTransferMarker.QUARK_EXECUTION_STATE))
                        && "VERIFICATION".equals(QqTransferMarker.quarkExecutionState(request)))) return false;
            String path = QqTransferMarker.targetPath(request);
            if (path == null || !path.startsWith("/") || path.contains("/../") || path.contains("\\")
                    || !path.endsWith("/" + provider.toLowerCase(java.util.Locale.ROOT) + "-" + text(task.get("id")))) return false;
            String original = text(task.get("original_url")), hash = text(task.get("original_url_hash"));
            String source = text(discovery.get("original_url")), sourceHash = text(discovery.get("original_url_hash"));
            return !original.isBlank() && !source.isBlank() && ResourceHubHashUtils.sha256(original).equals(hash)
                    && ResourceHubHashUtils.sha256(source).equals(sourceHash)
                    && (original.equals(source) || "XUNLEI".equals(provider) && sameXunleiShare(original, source));
        } catch (Exception invalid) { return false; }
    }

    // Used only for initial read failures. A corrected extraction code retains the same share ID.
    // Never normalize an executed task or overwrite either original URL/hash.
    private static boolean sameXunleiShare(String left, String right) {
        try {
            java.net.URI a = java.net.URI.create(left), b = java.net.URI.create(right);
            for (java.net.URI value : List.of(a, b)) {
                String query = value.getRawQuery(), path = value.getRawPath();
                if (!"https".equals(value.getScheme()) || !"pan.xunlei.com".equals(value.getRawAuthority())
                        || value.getUserInfo() != null || value.getPort() != -1
                        || value.getRawFragment() != null && !value.getRawFragment().isEmpty()
                        || path == null || !path.matches("/s/[A-Za-z0-9_-]{1,100}")
                        || query != null && !query.matches("pwd=[A-Za-z0-9]{1,32}")) return false;
            }
            return a.getRawPath().equals(b.getRawPath());
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static boolean closed(Map<String,Object> job, Map<String,Object> task, Map<String,Object> discovery,
            Map<String,Object> link, String provider, ObjectMapper json) {
        if (task == null || discovery == null || link == null || !positive(job.get("id")) || !positive(task.get("id"))
                || !positive(discovery.get("id")) || !positive(link.get("id"))
                || !"SUCCEEDED".equals(job.get("status")) || !text(job.get("last_error")).isBlank()
                || date(job.get("finished_at")) == null || date(task.get("finished_at")) == null
                || date(job.get("finished_at")).isBefore(date(task.get("finished_at")))
                || !text(task.get("last_error")).isBlank()
                || !("SUCCEEDED".equals(task.get("status")) || "QUARK".equals(provider) && "SUBMITTED".equals(task.get("status")))) return false;
        String movie = text(job.get("movie_id")), path = text(job.get("target_path"));
        if (movie.isBlank() || !movie.equals(task.get("movie_id")) || !movie.equals(discovery.get("movie_id")) || !movie.equals(link.get("movie_id"))
                || !provider.equals(discovery.get("provider")) || !provider.equals(link.get("provider"))
                || !"DISK".equals(discovery.get("resource_type")) || !"DISK".equals(link.get("type"))
                || !text(task.get("discovery_result_id")).equals(text(discovery.get("id")))
                || !text(discovery.get("resource_link_id")).equals(text(link.get("id")))
                || !"IGNORED".equals(discovery.get("status")) || !CLEANED.equals(discovery.get("failure_reason"))
                || !"DELETED".equals(link.get("status")) || !"INVALID".equals(link.get("link_status"))
                || date(link.get("deleted_at")) == null || !CLEANED.equals(link.get("last_check_error"))) return false;
        // An old cleanup may reference a resource reused by a later share. Its current URL is not
        // evidence for the old task; the task/discovery pair and exact cleanup destination are.
        if (path.isBlank() || path.length() > 2048 || !path.startsWith("/") || path.contains("\\")
                || path.contains("/../") || path.endsWith("/..") || path.contains("/./")
                || path.chars().anyMatch(c -> c < 32 || c == 127)
                || text(task.get("saved_path")).isBlank() || !text(task.get("saved_path")).equals(job.get("saved_path"))) return false;
        String request = text(task.get("request_payload"));
        try {
            JsonNode payload = json.readTree(request);
            if (payload == null || !payload.isObject() || !QqTransferMarker.isTemporary(request)
                    || !path.equals(QqTransferMarker.targetPath(request))) return false;
            if ("QUARK".equals(provider)) {
                if (!path.equals(task.get("saved_path")) || !path.endsWith("/quark-" + text(task.get("id")))
                        || !path.equals(payload.path("savepath").asText())) return false;
                String state = QqTransferMarker.quarkExecutionState(request);
                String owner = QqTransferMarker.quarkExecutionAccountId(request);
                if (state != null && (!"TRANSFER_COMPLETE".equals(state) || owner == null)) return false;
            } else if (!path.endsWith("/xunlei-" + text(task.get("id")))) return false;
            for (String prefix : List.of("original", "share")) {
                String url = text(task.get(prefix + "_url")), hash = text(task.get(prefix + "_url_hash"));
                if (url.isBlank() || !ResourceHubHashUtils.sha256(url).equals(hash)
                        || !url.equals(discovery.get(prefix + "_url")) || !hash.equals(discovery.get(prefix + "_url_hash"))) return false;
            }
            return true;
        } catch (Exception invalid) { return false; }
    }

    private static String taskKey(Map<String,Object> row) { return text(row.get("provider")) + ":" + text(row.get("transfer_task_id")); }
    private static boolean positive(Object value) { return value instanceof Number n && n.longValue() > 0; }
    private static String text(Object value) { return value == null ? "" : String.valueOf(value); }
    private static LocalDateTime date(Object value) {
        if (value instanceof LocalDateTime local) return local;
        return value instanceof Timestamp stamp ? stamp.toLocalDateTime() : null;
    }
}
