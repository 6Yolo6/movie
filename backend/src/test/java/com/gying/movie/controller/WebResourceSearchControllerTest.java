package com.gying.movie.controller;

import com.gying.movie.dto.AuthUser;
import com.gying.movie.service.IQqBotService;
import com.gying.movie.utils.AuthHelper;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebResourceSearchControllerTest {
    private final AuthHelper auth = mock(AuthHelper.class);
    private final IQqBotService service = mock(IQqBotService.class);
    private final WebResourceSearchController controller = new WebResourceSearchController(auth, service);
    @AfterEach void stop() { controller.shutdown(); }

    @Test void acceptsImmediatelyDeduplicatesAndIsolatesUsers() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        when(auth.requireUser("other")).thenReturn(new AuthUser(2L, "other", "USER"));
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        when(service.search(anyString(), eq("web:1"))).thenAnswer(i -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new IQqBotService.SearchReply("https://pan.quark.cn/s/fixture");
        });
        var response = controller.query(Map.of("keyword", "movie"), "owner");
        assertEquals(202, response.getStatusCode().value());
        String id = (String) response.getBody().get("jobId");
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals("DISK", response.getBody().get("mode"));
        assertEquals(id, controller.query(Map.of("keyword", "1"), "owner").getBody().get("jobId"));
        assertEquals(id, controller.query(Map.of("keyword", "movie", "mode", "DISK"), "owner").getBody().get("jobId"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(
                Map.of("keyword", "movie", "mode", "MAGNET"), "owner")).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(
                Map.of("keyword", "other", "mode", "DISK"), "owner")).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> controller.getJob(id, "other")).getStatusCode().value());
        release.countDown();
        Map<String, Object> job = completed(id);
        assertEquals("DISK", job.get("mode"));
        assertEquals("SUCCEEDED", job.get("status"));
        assertTrue(job.get("links").toString().contains("pan.quark.cn"));
        verify(service, times(1)).search(anyString(), anyString());
    }

    @Test void magnetJobsAreStructuredAndOnlyRepeatTheSameQuery() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        String url = "magnet:?xt=urn:btih:" + "a1".repeat(20) + "&dn=film";
        when(service.searchMagnets("片名", "web:1")).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new IQqBotService.MagnetSearchReply("片名：片名\n当前第 2/2 页",
                    java.util.List.of(new IQqBotService.MagnetLink("电影 4K", url)), 2, 2);
        });
        Map<String, Object> query = Map.of("keyword", "片名", "mode", "MAGNET");
        var submitted = controller.query(query, "owner").getBody();
        String id = (String) submitted.get("jobId");
        assertEquals("MAGNET", submitted.get("mode"));
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertEquals(id, controller.query(query, "owner").getBody().get("jobId"));
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(
                    Map.of("keyword", "片名"), "owner")).getStatusCode().value());
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(
                    Map.of("keyword", "其他片名", "mode", "MAGNET"), "owner")).getStatusCode().value());
        } finally {
            release.countDown();
        }
        var job = completed(id);
        assertEquals("SUCCEEDED", job.get("status"));
        assertEquals("MAGNET", job.get("mode"));
        assertEquals(2, job.get("current"));
        assertEquals(2, job.get("pages"));
        assertEquals(java.util.List.of(Map.of("name", "电影 4K", "type", "MAGNET", "url", url)), job.get("links"));
        verify(service).searchMagnets("片名", "web:1");
        verifyNoMoreInteractions(service);
    }

    @Test void followUpsUseTheLatestReplyForThisUserAndMode() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        when(auth.requireUser("other")).thenReturn(new AuthUser(2L, "other", "USER"));
        when(service.searchMagnets(anyString(), eq("web:1"))).thenReturn(new IQqBotService.MagnetSearchReply("候选"));
        when(service.search(anyString(), eq("web:1"))).thenReturn(new IQqBotService.SearchReply("候选"));
        String first = (String) controller.query(Map.of("keyword", "甲片", "mode", "MAGNET"), "owner").getBody().get("jobId");
        completed(first);
        String disk = (String) controller.query(Map.of("keyword", "网盘", "mode", "DISK"), "owner").getBody().get("jobId");
        completed(disk);
        String second = (String) controller.query(Map.of("keyword", "乙片", "mode", "MAGNET", "previousJobId", first),
                "owner").getBody().get("jobId");
        completed(second);
        for (String command : java.util.List.of("1", "下一页", "搜 《1》")) {
            var obsolete = Map.<String, Object>of("keyword", command, "mode", "MAGNET", "previousJobId", first);
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(obsolete, "owner")).getStatusCode().value());
        }
        var choice = Map.<String, Object>of("keyword", "1", "mode", "MAGNET", "previousJobId", second);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(choice, "other")).getStatusCode().value());
        completed((String) controller.query(choice, "owner").getBody().get("jobId"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(choice, "owner")).getStatusCode().value());
        var filter = Map.<String, Object>of("keyword", "百度", "mode", "DISK", "previousJobId", disk);
        completed((String) controller.query(filter, "owner").getBody().get("jobId"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.query(filter, "owner")).getStatusCode().value());
        verify(service).searchMagnets("1", "web:1");
        verify(service, never()).searchMagnets("下一页", "web:1");
        verify(service).search("百度", "web:1");
    }

    @Test void rejectsUnknownModesAndDirectLinksBeforeQueueing() {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.query(
                Map.of("keyword", "1", "mode", "invalid"), "owner")).getStatusCode().value());
        for (String keyword : java.util.List.of("magnet:?xt=urn:btih:invalid", "https://example.invalid/", "片名\n1")) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.query(
                    Map.of("keyword", keyword, "mode", "MAGNET"), "owner")).getStatusCode().value());
        }
        verifyNoInteractions(service);
    }

    @Test void failureIsPollableAndDoesNotLeakUpstreamBody() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        when(service.search(anyString(), anyString())).thenThrow(new IllegalStateException("private upstream secret"));
        String id = (String) controller.query(Map.of("keyword", "movie"), "owner").getBody().get("jobId");
        Map<String, Object> job = completed(id);
        assertEquals("FAILED", job.get("status"));
        assertFalse(job.toString().contains("private upstream"));
    }

    @Test void categorizedRepliesExposeNamesAndDistinguishCloudHostedTorrentFiles() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        when(service.search(anyString(), anyString())).thenReturn(new IQqBotService.SearchReply(
                "网盘资源：\n- 正片 [夸克]\nhttps://pan.quark.cn/s/video\n"
                + "磁力资源：\n- 原始磁力\nmagnet:?xt=urn:btih:fixture\n"
                + "种子资源（仅种子/磁力文件，不含视频）：\n- 种子归档 [迅雷]\nhttps://pan.xunlei.com/s/torrent"));
        String id = (String) controller.query(Map.of("keyword", "movie"), "owner").getBody().get("jobId");
        var result = completed(id);
        @SuppressWarnings("unchecked")
        var links = (java.util.List<Map<String, String>>) result.get("links");
        assertEquals(3, links.size());
        assertEquals("正片", links.get(0).get("name"));
        assertEquals("DISK", links.get(0).get("type"));
        assertEquals("MAGNET", links.get(1).get("type"));
        assertEquals("TORRENT", links.get(2).get("type"));
        assertEquals("https://pan.xunlei.com/s/torrent", links.get(2).get("url"));
    }

    @Test void expiredMaterialShareIsRemovedFromReplyAndLinkList() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        var expiresAt = java.time.Instant.now().minusSeconds(1);
        when(service.search(anyString(), anyString())).thenReturn(new IQqBotService.SearchReply(
                "网盘资源：\n- 资料 [百度]\nhttps://pan.baidu.com/s/1owned?pwd=1234\n提取码：1234", expiresAt));
        String id = (String) controller.query(Map.of("keyword", "资料 Python"), "owner").getBody().get("jobId");

        Map<String, Object> result = completed(id);

        assertTrue(String.valueOf(result.get("reply")).contains("已到期"));
        assertTrue(result.get("links") instanceof java.util.List<?> links && links.isEmpty());
        assertFalse(result.toString().contains("1owned") || result.toString().contains("1234"));
        assertEquals(expiresAt.toEpochMilli(), result.get("expiresAt"));
    }

    @Test void forwardsExactDeadlineWithoutParsingTheMessage() throws Exception {
        when(auth.requireUser("owner")).thenReturn(new AuthUser(1L, "fixture", "USER"));
        var expiresAt = java.time.Instant.now().plusSeconds(50);
        when(service.search("资料 Python", "web:1")).thenReturn(new IQqBotService.SearchReply(
                "网盘资源：\n- 资料 [夸克]\nhttps://pan.quark.cn/s/owned", expiresAt));
        String id = (String) controller.query(Map.of("keyword", "资料 Python"), "owner").getBody().get("jobId");
        var job = completed(id);
        assertEquals(expiresAt.toEpochMilli(), job.get("expiresAt"));
        assertTrue(job.get("links").toString().contains("/s/owned"));
    }

    private Map<String, Object> completed(String id) throws Exception {
        for (int i = 0; i < 200; i++) {
            var result = controller.getJob(id, "owner");
            if ("SUCCEEDED".equals(result.get("status")) || "FAILED".equals(result.get("status"))) return result;
            Thread.sleep(10);
        }
        fail("Job did not finish"); return Map.of();
    }
}
