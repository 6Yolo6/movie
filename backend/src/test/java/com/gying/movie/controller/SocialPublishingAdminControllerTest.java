package com.gying.movie.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gying.movie.client.SocialPublisherClient;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.dto.ApiResponse;
import com.gying.movie.entity.SocialPostLog;
import com.gying.movie.entity.SocialPublishTarget;
import com.gying.movie.service.ISocialPostLogService;
import com.gying.movie.service.ISocialPublishTargetService;
import com.gying.movie.service.impl.SocialPublishingService;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SocialPublishingAdminControllerTest {
    private AuthHelper authHelper;
    private ISocialPublishTargetService targetService;
    private ISocialPostLogService logService;
    private SocialPublisherClient publisherClient;
    private SocialPublishingAdminController controller;
    private SocialPublishingService publishing;

    @BeforeEach
    void setUp() {
        authHelper = mock(AuthHelper.class);
        targetService = mock(ISocialPublishTargetService.class);
        logService = mock(ISocialPostLogService.class);
        publisherClient = mock(SocialPublisherClient.class);
        publishing = mock(SocialPublishingService.class);
        controller = new SocialPublishingAdminController(
                authHelper,
                targetService,
                logService,
                publishing,
                publisherClient);
    }

    @Test
    void newPublishingEndpointsRequireAdminBeforeDelegating() {
        org.mockito.Mockito.doThrow(new SecurityException()).when(authHelper).requireAdmin(null);
        assertThrows(SecurityException.class, () -> controller.startTiebaLogin(null));
        assertThrows(SecurityException.class, () -> controller.tiebaLoginStatus(null));
        assertThrows(SecurityException.class, () -> controller.previewOwnedWeibo(7L, null));
        assertThrows(SecurityException.class, () -> controller.publishOwnedWeibo(7L, 22L, null));
        assertThrows(SecurityException.class, () -> controller.discardTiebaDraft(11L, null, null));
        assertThrows(SecurityException.class, () -> controller.logs(null, null, 7L, 11L, true, 1, 20, null));
        org.mockito.Mockito.verifyNoInteractions(publishing, publisherClient, logService, targetService);
    }

    @Test
    void filteredLogsRetainFlatFieldsAndExposeTheSameDraftVersionAsTheFlow() {
        var target = new SocialPublishTarget();
        target.setId(7L);
        target.setPlatform("TIEBA");
        target.setTargetRef("电影");
        target.setAccountKey("default");
        target.setUpdatedAt(java.time.LocalDateTime.of(2027, 1, 1, 12, 0));
        var log = new SocialPostLog();
        log.setId(11L);
        log.setTargetId(7L);
        log.setPlatform("TIEBA");
        log.setMovieId("film");
        log.setResourceLinkId(9L);
        log.setStatus("PREPARE_FAILED");
        log.setUpdatedAt(target.getUpdatedAt());
        log.setErrorMessage("Failed before publication: 贴吧草稿核对失败，尚未提交帖子");
        var page = new Page<SocialPostLog>(1, 20, 1);
        page.setRecords(List.of(log));
        when(logService.page(any(Page.class), any(QueryWrapper.class))).thenReturn(page);
        when(targetService.listByIds(List.of(7L))).thenReturn(List.of(target));

        var result = controller.logs("prepare_failed", "tieba", 7L, 11L, true, 1, 20, "admin");
        verify(authHelper).requireAdmin("admin");
        var wrapper = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(logService).page(any(Page.class), wrapper.capture());
        var filter = wrapper.getValue();
        String sql = filter.getSqlSegment();
        assertTrue(sql.contains("target_id =") && sql.contains(" AND id =") && sql.contains("status IN"), sql);
        assertTrue(filter.getParamNameValuePairs().values().containsAll(List.of("TIEBA", 7L, 11L)));
        assertTrue(filter.getParamNameValuePairs().values().containsAll(SocialPublishingService.ACTIVE_QUEUE));
        var data = new ObjectMapper().findAndRegisterModules().valueToTree(result).path("data");
        assertEquals(1, data.path("total").asInt());
        var row = data.path("records").path(0);
        assertEquals(11L, row.path("id").asLong());
        assertEquals("film", row.path("movieId").asText());
        assertEquals(9L, row.path("resourceLinkId").asLong());
        assertTrue(row.path("queue").path("discardable").asBoolean());
        assertEquals(SocialPublishingService.queueItem(log, target).version(), row.path("queue").path("version").asText());
        org.mockito.Mockito.verifyNoInteractions(publishing, publisherClient);
    }

    @Test
    void loginResponsesAndOwnedPreviewCannotBeCached() {
        when(publisherClient.startTiebaLogin()).thenReturn(Map.of("status", "STARTING"));
        when(publisherClient.tiebaLoginStatus()).thenReturn(Map.of("status", "WAITING"));
        when(publishing.previewOwnedWeibo(7L)).thenReturn(Map.of("available", 1));
        when(publishing.publishOwnedWeibo(7L, 22L)).thenReturn(Map.of("status", "UNKNOWN"));
        assertEquals("no-store", controller.startTiebaLogin("admin").getHeaders().getCacheControl());
        assertEquals("no-store", controller.tiebaLoginStatus("admin").getHeaders().getCacheControl());
        assertEquals("no-store", controller.previewOwnedWeibo(7L, "admin").getHeaders().getCacheControl());
        assertEquals("UNKNOWN", controller.publishOwnedWeibo(7L, 22L, "admin").getData().get("status"));
        verify(publishing).publishOwnedWeibo(7L, 22L);
    }

    @Test
    void createsQqPublishingTargetWithValidatedDefaults() {
        when(targetService.count(any())).thenReturn(0L);
        when(targetService.save(any())).thenAnswer(invocation -> {
            SocialPublishTarget target = invocation.getArgument(0);
            target.setId(7L);
            return true;
        });

        ApiResponse<SocialPublishTarget> response = controller.createTarget(Map.of(
                "platform", "qq_channel",
                "accountKey", "secondary",
                "name", "备用频道",
                "targetRef", "pd12345678"), "Bearer admin");

        assertEquals("OK", response.getCode());
        assertEquals(7L, response.getData().getId());
        assertEquals("QQ_CHANNEL", response.getData().getPlatform());
        assertEquals("10:00", response.getData().getScheduleTime());
        assertEquals(1, response.getData().getPostsPerRun());
        assertEquals(60, response.getData().getPostIntervalSeconds());
        assertTrue(response.getData().getEnabled());
        verify(authHelper).requireAdmin("Bearer admin");
        ArgumentCaptor<SocialPublishTarget> captor = ArgumentCaptor.forClass(SocialPublishTarget.class);
        verify(targetService).save(captor.capture());
        assertTrue(captor.getValue().getTemplate().contains("{{title}}"));
    }

    @Test
    void rejectsInvalidQqAccountKey() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                controller.createTarget(Map.of(
                        "platform", "QQ_CHANNEL",
                        "accountKey", "bad account key",
                        "name", "频道",
                        "targetRef", "pd12345678"), "Bearer admin"));

        assertEquals(
                "QQ account key must be 2-32 characters using letters, numbers, _ or -",
                error.getMessage());
    }

    @Test
    void removesQqAccountAndDisablesItsTargets() {
        SocialPublishTarget target = new SocialPublishTarget();
        target.setId(9L);
        target.setEnabled(true);
        target.setAutoPostEnabled(true);
        when(targetService.list(any(QueryWrapper.class))).thenReturn(List.of(target));
        when(publisherClient.removeQqAccount("secondary")).thenReturn(Map.of("deleted", true));

        ApiResponse<Map<String, Object>> response = controller.removeQqAccount("secondary", "Bearer admin");

        assertEquals("OK", response.getCode());
        assertEquals(1, response.getData().get("disabledTargets"));
        assertTrue(!target.getEnabled());
        assertTrue(!target.getAutoPostEnabled());
        verify(targetService).updateBatchById(List.of(target));
        verify(publisherClient).removeQqAccount("secondary");
    }

    @Test
    void rejectsDuplicateTarget() {
        when(targetService.count(any())).thenReturn(1L);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                controller.createTarget(Map.of(
                        "platform", "WEIBO",
                        "accountKey", "default",
                        "name", "新浪微博"), "Bearer admin"));

        assertEquals("Publishing account target already exists", error.getMessage());
    }

    @Test
    void deletesTargetAndRetainsPublishingHistory() {
        SocialPublishTarget target = new SocialPublishTarget();
        target.setId(11L);
        when(targetService.getById(11L)).thenReturn(target);
        when(targetService.removeById(11L)).thenReturn(true);

        ApiResponse<Map<String, Object>> response = controller.deleteTarget(11L, "Bearer admin");

        assertEquals("OK", response.getCode());
        assertEquals(true, response.getData().get("deleted"));
        assertEquals(true, response.getData().get("historyRetained"));
        verify(authHelper).requireAdmin("Bearer admin");
        verify(logService).update(any(UpdateWrapper.class));
        verify(targetService).removeById(11L);
    }

    @Test
    void overviewIncludesProcessingAndUnconfirmedOutcomesWithOneGroupedCountQuery() {
        when(logService.listMaps(any(QueryWrapper.class))).thenReturn(List.of(
                Map.of("status", "POSTED", "cnt", 12L),
                Map.of("status", "PENDING", "cnt", 2L),
                Map.of("status", "PREPARING", "cnt", 3L),
                Map.of("status", "PUBLISHING", "cnt", 4L),
                Map.of("status", "PREPARE_FAILED", "cnt", 5L),
                Map.of("status", "FAILED", "cnt", 6L),
                Map.of("status", "UNKNOWN", "cnt", 7L)));
        when(publisherClient.health()).thenReturn(Map.of("ok", true));

        var data = controller.overview("Bearer admin").getData();

        assertEquals(12L, data.get("posted")); assertEquals(2L, data.get("pending"));
        assertEquals(7L, data.get("processing")); assertEquals(11L, data.get("failed"));
        assertEquals(7L, data.get("unknown"));
        verify(logService).listMaps(any(QueryWrapper.class));
        verify(authHelper).requireAdmin("Bearer admin");
    }

    @Test
    void overviewNormalizesGroupedStatusCaseWithoutLosingCounts() {
        when(logService.listMaps(any(QueryWrapper.class))).thenReturn(List.of(
                Map.of("status", "posted", "cnt", 4L),
                Map.of("status", "POSTED", "cnt", 5L),
                Map.of("status", "prepare_failed", "cnt", 2L),
                Map.of("status", "publishing", "cnt", 3L),
                Map.of("status", "unknown", "cnt", 1L)));
        when(publisherClient.health()).thenReturn(Map.of("ok", true));

        var data = controller.overview("Bearer admin").getData();

        assertEquals(9L, data.get("posted"));
        assertEquals(2L, data.get("failed"));
        assertEquals(3L, data.get("processing"));
        assertEquals(1L, data.get("unknown"));
        assertEquals(0L, data.get("pending"));
    }
    @Test
    void tiebaDraftDefaultsToThreePostsAndRetainsAnHourlyMinimum() {
        var form = new java.util.HashMap<String, Object>(Map.of("platform", "TIEBA", "accountKey", "default",
                "name", "草稿", "enabled", false, "targetRef", "电影"));
        SocialPublishTarget draft = controller.createTarget(form, "admin").getData();
        assertEquals(3600, draft.getPostIntervalSeconds());
        assertEquals(3, draft.getPostsPerRun());
        assertEquals(false, draft.getEnabled());
        verify(publishing, never()).requireTiebaReady(any(), any());
        doThrow(new IllegalArgumentException("Tieba disabled, unconfirmed or unavailable"))
                .when(publishing).requireTiebaReady(any(), any());
        form.put("enabled", true);
        assertThrows(IllegalArgumentException.class, () -> controller.createTarget(form, "admin"));
        form.put("enabled", false);
        form.put("autoPostEnabled", true);
        assertTrue(controller.createTarget(form, "admin").getData().getAutoPostEnabled());
        form.put("postsPerRun", 2);
        assertEquals(2, controller.createTarget(form, "admin").getData().getPostsPerRun());
        form.put("postsPerRun", 4);
        assertThrows(IllegalArgumentException.class, () -> controller.createTarget(form, "admin"));
        form.put("postsPerRun", 1);
        form.put("autoPostEnabled", false);
        form.put("targetRef", "../other");
        assertThrows(IllegalArgumentException.class, () -> controller.createTarget(form, "admin"));
    }
}
