package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class MovieMergeTransferEvidenceTest {
    private static final String CLEANED = "QQ 群临时转存已按计划清理";
    private static final ObjectMapper JSON = new ObjectMapper();
    private Map<String,List<Map<String,Object>>> fixture() {
        var time = LocalDateTime.of(2026, 12, 16, 12, 0);
        var task = new HashMap<String,Object>(Map.of("id", 7L, "movie_id", "old", "discovery_result_id", 8L,
                "status", "SUBMITTED", "finished_at", time, "saved_path", "/QQ/quark-7"));
        task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/quark-7\",\"savepath\":\"/QQ/quark-7\"}");
        var discovery = new HashMap<String,Object>(Map.of("id", 8L, "movie_id", "old", "provider", "QUARK",
                "resource_type", "DISK", "status", "IGNORED", "resource_link_id", 9L, "failure_reason", CLEANED));
        for (String prefix : List.of("original", "share")) {
            String value = "https://pan.quark.cn/s/" + prefix;
            String hash = ResourceHubHashUtils.sha256(value);
            task.put(prefix + "_url", value); task.put(prefix + "_url_hash", hash);
            discovery.put(prefix + "_url", value); discovery.put(prefix + "_url_hash", hash);
        }
        var link = new HashMap<String,Object>(Map.of("id", 9L, "movie_id", "old", "provider", "QUARK", "type", "DISK",
                "status", "DELETED", "link_status", "INVALID", "deleted_at", time.plusMinutes(1), "last_check_error", CLEANED));
        // Another successful transfer reused this local resource row before it, too, was cleaned.
        link.put("url", "https://pan.quark.cn/s/laterShare");
        var job = new HashMap<String,Object>(Map.of("id", 10L, "movie_id", "old", "provider", "QUARK",
                "transfer_task_id", 7L, "discovery_result_id", 8L, "resource_link_id", 9L, "status", "SUCCEEDED",
                "finished_at", time.plusMinutes(1), "target_path", "/QQ/quark-7", "saved_path", "/QQ/quark-7"));
        return new HashMap<>(Map.of("quark_transfer_task", List.of(task), "resource_discovery_result", List.of(discovery),
                "resource_link", List.of(link), "qq_transfer_cleanup_job", List.of(job)));
    }
    private Map<String,Object> row(Map<String,List<Map<String,Object>>> all, String table) { return all.get(table).get(0); }
    private Set<String> evidence(Map<String,List<Map<String,Object>>> all) { return MovieMergeTransferEvidence.cleanedReferences(all, JSON); }

    @Test void closedLegacyScopeUsesCleanupBindingAndRetainsAResourceReusedByLaterShares() {
        var all = fixture();
        assertEquals(Set.of("quark_transfer_task:7", "resource_discovery_result:8", "resource_link:9", "qq_transfer_cleanup_job:10"), evidence(all));
        assertEquals("SUBMITTED", row(all, "quark_transfer_task").get("status"));
        assertEquals("https://pan.quark.cn/s/laterShare", row(all, "resource_link").get("url"));
    }

    @Test void closedAccountBoundScopeRequiresTheRecordedCompletedExecutionOwner() {
        var all = fixture();
        row(all, "quark_transfer_task").put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/quark-7\",\"savepath\":\"/QQ/quark-7\",\"quark_account_id\":\"" + "a".repeat(64) + "\",\"quark_execution_state\":\"TRANSFER_COMPLETE\"}");
        assertEquals(4, evidence(all).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_JOB", "RUNNING_JOB", "UNKNOWN_TASK", "UNFINISHED_JOB", "UNFINISHED_TASK", "TASK_ERROR",
            "JOB_ERROR", "WRONG_MOVIE", "WRONG_TASK", "WRONG_DISCOVERY", "WRONG_RESOURCE", "ACTIVE_LINK", "VALID_LINK",
            "NO_DELETED_AT", "NOT_CLEANED_DISCOVERY", "FOREIGN_PROVIDER", "FOREIGN_PATH", "WRONG_MARKER", "OTHER_TASK_PATH",
            "STARTED_EXECUTION", "INVALID_OWNER", "WRONG_HASH", "WRONG_ORIGINAL", "DUPLICATE_JOB", "EARLY_CLEANUP"})
    void incompleteOrContradictoryCleanupCannotAuthorizeMigration(String scenario) {
        var all = fixture(); var job = row(all, "qq_transfer_cleanup_job"); var task = row(all, "quark_transfer_task");
        var discovery = row(all, "resource_discovery_result"); var link = row(all, "resource_link");
        switch (scenario) {
            case "NO_JOB" -> all.remove("qq_transfer_cleanup_job");
            case "RUNNING_JOB" -> job.put("status", "RUNNING");
            case "UNKNOWN_TASK" -> task.put("status", "UNKNOWN");
            case "UNFINISHED_JOB" -> job.remove("finished_at");
            case "UNFINISHED_TASK" -> task.remove("finished_at");
            case "TASK_ERROR" -> task.put("last_error", "unconfirmed transfer");
            case "JOB_ERROR" -> job.put("last_error", "unconfirmed cleanup");
            case "WRONG_MOVIE" -> link.put("movie_id", "another");
            case "WRONG_TASK" -> job.put("transfer_task_id", 999L);
            case "WRONG_DISCOVERY" -> task.put("discovery_result_id", 999L);
            case "WRONG_RESOURCE" -> discovery.put("resource_link_id", 999L);
            case "ACTIVE_LINK" -> link.put("status", "ACTIVE");
            case "VALID_LINK" -> link.put("link_status", "NORMAL");
            case "NO_DELETED_AT" -> link.remove("deleted_at");
            case "NOT_CLEANED_DISCOVERY" -> discovery.put("failure_reason", "other failure");
            case "FOREIGN_PROVIDER" -> discovery.put("provider", "XUNLEI");
            case "FOREIGN_PATH" -> task.put("saved_path", "/QQ/quark-8");
            case "WRONG_MARKER" -> task.put("request_payload", "{}");
            case "OTHER_TASK_PATH" -> {
                for (var value : List.of(task, job)) value.put("saved_path", "/QQ/quark-8"); job.put("target_path", "/QQ/quark-8");
                task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/quark-8\",\"savepath\":\"/QQ/quark-8\"}");
            }
            case "STARTED_EXECUTION", "INVALID_OWNER" -> task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/quark-7\",\"savepath\":\"/QQ/quark-7\",\"quark_execution_state\":\"TRANSFER_STARTED\"}");
            case "WRONG_HASH" -> task.put("share_url_hash", "b".repeat(64));
            case "WRONG_ORIGINAL" -> discovery.put("original_url", "https://pan.quark.cn/s/another");
            case "DUPLICATE_JOB" -> { var duplicate = new HashMap<>(job); duplicate.put("id", 11L); all.put("qq_transfer_cleanup_job", List.of(job, duplicate)); }
            case "EARLY_CLEANUP" -> job.put("finished_at", ((LocalDateTime)task.get("finished_at")).minusSeconds(1));
            default -> throw new AssertionError(scenario);
        }
        assertTrue(evidence(all).isEmpty(), scenario);
    }

    @Test void failuresBeforeAnyRemoteWriteCanMoveButAnyStoredIntentOrSideEffectBlocks() {
        for (String provider : List.of("QUARK", "XUNLEI")) {
            var all = fixture(); var task = row(all, "quark_transfer_task");
            all.remove("qq_transfer_cleanup_job"); all.remove("resource_link");
            String table = provider.equals("QUARK") ? "quark_transfer_task" : "xunlei_transfer_task";
            all.remove("quark_transfer_task"); all.put(table, List.of(task));
            task.put("status", "FAILED"); task.remove("saved_path"); task.remove("share_url"); task.remove("share_url_hash");
            String error=provider.equals("QUARK") ? "read Quark share directory failed" : "Xunlei share contains no video files";
            task.put("last_error",error); task.put("attempts",1);
            row(all, "resource_discovery_result").put("provider", provider);
            String path="/QQ/"+provider.toLowerCase(java.util.Locale.ROOT)+"-7";
            task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\""+path+"\"}");
            assertEquals(Set.of(table+":7"), evidence(all));
            task.put("attempts",2); assertTrue(evidence(all).isEmpty()); task.put("attempts",1);
            task.put("last_error","restore returned no id after submission"); assertTrue(evidence(all).isEmpty()); task.put("last_error",error);
            task.put("saved_path", path); assertTrue(evidence(all).isEmpty()); task.remove("saved_path");
            task.put("response_payload", "{}"); assertTrue(evidence(all).isEmpty()); task.remove("response_payload");
            task.put("status", "UNKNOWN"); assertTrue(evidence(all).isEmpty()); task.put("status", "FAILED");
            task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\""+path+"\",\"savepath\":\""+path+"\"}");
            assertTrue(evidence(all).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODE_CASE", "CODE_UPDATED", "NO_CODE", "SOURCE_EMPTY_FRAGMENT", "TASK_EMPTY_FRAGMENT", "BOTH_EMPTY_FRAGMENT", "DIFFERENT_SHARE", "FOREIGN_HOST", "HTTP", "USER_INFO", "PORT", "FRAGMENT", "EXTRA_QUERY", "DUPLICATE_CODE", "ENCODED_CODE", "ENCODED_PATH", "WRONG_HASH", "WRONG_TASK_HASH", "FOREIGN_TASK_HOST", "QUARK_CODE"})
    void initialXunleiReadFailureMatchesTheShareIdentityWhileKeepingBothOriginalCredentials(String scenario) {
        var all=fixture(); var task=row(all,"quark_transfer_task"); var discovery=row(all,"resource_discovery_result");
        all.remove("quark_transfer_task"); all.remove("qq_transfer_cleanup_job"); all.remove("resource_link");
        all.put("xunlei_transfer_task",List.of(task)); discovery.put("provider","XUNLEI");
        task.put("status","FAILED"); task.put("attempts",1); task.put("last_error","Xunlei share contains no video files");
        task.remove("saved_path"); task.remove("share_url"); task.remove("share_url_hash");
        task.put("request_payload","{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/xunlei-7\"}");
        String taskUrl="https://pan.xunlei.com/s/Source1?pwd=AbCd";
        String source="https://pan.xunlei.com/s/Source1?pwd=abcd";
        source=switch(scenario) {
            case "CODE_UPDATED" -> "https://pan.xunlei.com/s/Source1?pwd=New1";
            case "NO_CODE" -> "https://pan.xunlei.com/s/Source1";
            case "SOURCE_EMPTY_FRAGMENT", "BOTH_EMPTY_FRAGMENT" -> "https://pan.xunlei.com/s/Source1?pwd=abcd#";
            case "DIFFERENT_SHARE" -> "https://pan.xunlei.com/s/source1?pwd=abcd";
            case "FOREIGN_HOST" -> "https://example.test/s/Source1?pwd=abcd";
            case "HTTP" -> "http://pan.xunlei.com/s/Source1?pwd=abcd";
            case "USER_INFO" -> "https://owner@pan.xunlei.com/s/Source1?pwd=abcd";
            case "PORT" -> "https://pan.xunlei.com:443/s/Source1?pwd=abcd";
            case "FRAGMENT" -> "https://pan.xunlei.com/s/Source1?pwd=abcd#other";
            case "EXTRA_QUERY" -> "https://pan.xunlei.com/s/Source1?pwd=abcd&other=1";
            case "DUPLICATE_CODE" -> "https://pan.xunlei.com/s/Source1?pwd=abcd&pwd=AbCd";
            case "ENCODED_CODE" -> "https://pan.xunlei.com/s/Source1?pwd=%61bcd";
            case "ENCODED_PATH" -> "https://pan.xunlei.com/s/%53ource1?pwd=abcd";
            default -> source;
        };
        if(Set.of("TASK_EMPTY_FRAGMENT","BOTH_EMPTY_FRAGMENT").contains(scenario)) taskUrl+="#";
        if(scenario.equals("FOREIGN_TASK_HOST")) taskUrl="https://example.test/s/Source1?pwd=AbCd";
        if(scenario.equals("QUARK_CODE")) {
            all.remove("xunlei_transfer_task"); all.put("quark_transfer_task",List.of(task)); discovery.put("provider","QUARK");
            task.put("last_error","read Quark share directory failed");
            task.put("request_payload","{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/quark-7\"}");
            taskUrl="https://pan.quark.cn/s/Source1?pwd=AbCd";source="https://pan.quark.cn/s/Source1?pwd=abcd";
        }
        task.put("original_url",taskUrl);task.put("original_url_hash",ResourceHubHashUtils.sha256(taskUrl));
        discovery.put("original_url",source);discovery.put("original_url_hash",ResourceHubHashUtils.sha256(source));
        if(scenario.equals("WRONG_HASH")) discovery.put("original_url_hash","0".repeat(64));
        if(scenario.equals("WRONG_TASK_HASH")) task.put("original_url_hash","0".repeat(64));
        assertEquals(Set.of("CODE_CASE","CODE_UPDATED","NO_CODE","SOURCE_EMPTY_FRAGMENT","TASK_EMPTY_FRAGMENT","BOTH_EMPTY_FRAGMENT").contains(scenario)?Set.of("xunlei_transfer_task:7"):Set.of(),evidence(all),scenario);
        assertEquals(taskUrl,task.get("original_url"));assertEquals(source,discovery.get("original_url"));
    }

    @Test void failedOrUnfinishedOtherProvidersRemainBlockedWhileCompletedXunleiBindingsCanMove() {
        var all = fixture(); var task = row(all, "quark_transfer_task"); all.remove("quark_transfer_task");
        all.put("xunlei_transfer_task", List.of(task)); task.put("status", "SUCCEEDED"); task.put("saved_path", "folder-id-7");
        task.put("request_payload", "{\"origin\":\"QQ_BOT\",\"targetPath\":\"/QQ/xunlei-7\"}");
        row(all, "qq_transfer_cleanup_job").put("saved_path", "folder-id-7");
        row(all, "qq_transfer_cleanup_job").put("target_path", "/QQ/xunlei-7");
        for (String table : List.of("qq_transfer_cleanup_job", "resource_discovery_result", "resource_link")) row(all, table).put("provider", "XUNLEI");
        assertEquals(4, evidence(all).size());
        task.put("status", "SUBMITTED"); assertTrue(evidence(all).isEmpty());
        task.put("status", "SUCCEEDED"); task.put("share_url_hash", "c".repeat(64)); assertTrue(evidence(all).isEmpty());
    }
    @ParameterizedTest
    @ValueSource(strings={"好友已取消了分享","分享地址已失效"})
    void expiredSourceNeedsMatchingInitialReadFailureAndNoRemoteIntent(String reason) throws Exception {
        var all=fixture(); var task=row(all,"quark_transfer_task"); var discovery=row(all,"resource_discovery_result");
        all.remove("qq_transfer_cleanup_job"); all.remove("resource_link");
        String failure="read Quark share directory failed: "+reason;
        for (var record : List.of(task,discovery)) {
            record.keySet().removeAll(Set.of("share_url","share_url_hash","saved_path","resource_link_id"));
            record.put("status","FAILED");
        }
        task.put("attempts",1); task.put("last_error",failure); discovery.put("failure_reason",failure);
        var marker=JSON.createObjectNode().put("origin","QQ_BOT").put("targetPath","/QQ/quark-7")
                .put("quark_execution_state","VERIFICATION").put("cleanupRetentionMinutes",1);
        task.put("request_payload",marker.toString()); assertEquals(Set.of("quark_transfer_task:7"),evidence(all));
        discovery.put("failure_reason","other"); assertTrue(evidence(all).isEmpty()); discovery.put("failure_reason",failure);
        task.put("request_payload",marker.put("cleanupRetentionMinutes",2).toString()); assertTrue(evidence(all).isEmpty());
        task.put("request_payload",marker.put("cleanupRetentionMinutes",1).put("quark_execution_state","TRANSFER_STARTED").toString());
        assertTrue(evidence(all).isEmpty());
    }
}
