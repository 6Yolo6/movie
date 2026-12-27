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
        assertEquals(id, controller.query(Map.of("keyword", "1"), "owner").getBody().get("jobId"));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> controller.getJob(id, "other")).getStatusCode().value());
        release.countDown();
        Map<String, Object> job = completed(id);
        assertEquals("SUCCEEDED", job.get("status"));
        assertTrue(job.get("links").toString().contains("pan.quark.cn"));
        verify(service, times(1)).search(anyString(), anyString());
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
