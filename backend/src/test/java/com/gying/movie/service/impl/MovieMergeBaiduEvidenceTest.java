package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.BaiduWebClient.*;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MovieMergeBaiduEvidenceTest {
    @Test void closedScopeRequiresBoundTaskDirectoryRecycleCloneAndInvalidatedResource() throws Exception {
        var json=new ObjectMapper(); var start=LocalDateTime.of(2026,12,20,12,0);
        String scope="QQ_BOT:"+UUID.randomUUID(), path="/Temp/baidu-3", hash="b".repeat(64);
        String source="https://pan.baidu.com/s/1fixture", share="https://pan.baidu.com/s/1result";
        String cleaned="百度搜索临时资源已按计划彻底清理";
        String plan=json.writeValueAsString(new TransferPlan(source,null,path,"12","13",List.of("4"),
                List.of(new ExpectedFile("fixture.mp4",20,false))));
        String files=json.writeValueAsString(new DestinationEvidence("10",path,"11",
                List.of(new DestinationFile("fixture.mp4","8",20,false,null))));
        var task=new HashMap<String,Object>(Map.of("id",3L,"scope_key",scope,"account_uid","10","movie_id","old",
                "discovery_result_id",2L,"status","SUCCEEDED","share_confirmed_at",start,"finished_at",start));
        task.put("original_url",source); task.put("original_url_hash",ResourceHubHashUtils.sha256(source));
        task.put("share_url_hash",ResourceHubHashUtils.sha256(share));
        var job=new HashMap<>(task); job.put("id",5L); job.put("transfer_task_id",3L); job.put("resource_link_id",4L);
        job.put("finished_at",start.plusMinutes(2)); job.put("delete_after",start.plusMinutes(1)); job.put("delete_mode","PERMANENT");
        job.put("target_path",path); job.put("directory_id","11"); job.put("plan_json",plan); job.put("evidence_json",files);
        job.put("recycle_evidence",json.writeValueAsString(new RecycleEvidence("10",path,"11")));
        task.put("share_url",share); task.put("phase","SHARED"); task.put("saved_path",path); task.put("search_request_hash",hash);
        task.put("request_payload",BaiduTemporaryScope.payload(scope,hash,1L,path,1));
        task.put("response_payload",plan); task.put("cleanup_evidence",files);
        var original=new HashMap<String,Object>(Map.of("id",1L,"movie_id","old","provider","BAIDU","original_url",source,
                "original_url_hash",task.get("original_url_hash")));
        var clone=new HashMap<>(original); clone.put("id",2L); clone.put("source","QQ_BOT"); clone.put("resource_type","DISK");
        clone.put("source_ref","BAIDU_TEMP:"+scope); clone.put("resource_link_id",4L); clone.put("status","IGNORED");
        clone.put("share_url",share); clone.put("share_url_hash",task.get("share_url_hash")); clone.put("failure_reason",cleaned);
        var link=new HashMap<String,Object>(Map.of("id",4L,"movie_id","old","provider","BAIDU","type","DISK","source","BAIDU_TEMP",
                "status","DELETED","link_status","INVALID","source_ref",scope,"source_url",source));
        link.put("url",share); link.put("url_hash",task.get("share_url_hash")); link.put("deleted_at",start.plusMinutes(2));
        link.put("last_check_error",cleaned);
        Map<String,List<Map<String,Object>>> rows=Map.of("baidu_transfer_task",List.of(task),"baidu_temporary_cleanup_job",List.of(job),
                "resource_discovery_result",List.of(original,clone),"resource_link",List.of(link));
        assertEquals(4,MovieMergeTransferEvidence.cleanedReferences(rows,json).size());
        for (var row:List.of(job,task,clone,link,original)) {
            for (String key:List.copyOf(row.keySet())) {
                Object value=row.remove(key);
                assertTrue(MovieMergeTransferEvidence.cleanedReferences(rows,json).isEmpty(), key);
                row.put(key,value);
            }
        }
        job.put("status","PURGE_UNKNOWN"); assertTrue(MovieMergeTransferEvidence.cleanedReferences(rows,json).isEmpty());
        job.put("status","SUCCEEDED"); job.put("recycle_evidence",json.writeValueAsString(new RecycleEvidence("10",path,"99")));
        assertTrue(MovieMergeTransferEvidence.cleanedReferences(rows,json).isEmpty());
    }
}
