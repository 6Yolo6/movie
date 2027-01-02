package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.gying.movie.client.SocialPublisherClient;
import com.gying.movie.dto.ShareCheck;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import com.gying.movie.service.impl.SocialPublishingService.DiscardTiebaDraft;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AutomationActionServiceTest {
    final IMovieMetadataService movies = mock(IMovieMetadataService.class);
    final IResourceLinkService links = mock(IResourceLinkService.class);
    final ISocialPublishTargetService targets = mock(ISocialPublishTargetService.class);
    final ISocialPostLogService logs = mock(ISocialPostLogService.class);
    final IQqChannelPostLogService channels = mock(IQqChannelPostLogService.class);
    final IMovieSourceIdentityService identities = mock(IMovieSourceIdentityService.class);
    final ResourceHubProperties config = mock(ResourceHubProperties.class);
    final GyingSourceWorkflowService gying = mock(GyingSourceWorkflowService.class);
    final SocialPublisherClient client = mock(SocialPublisherClient.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final SocialPublishingService social = new SocialPublishingService(targets, logs, client, jdbc);
    final AutomationActionService service = new AutomationActionService(
            movies, links, targets, logs, channels, identities, config, gying, social, jdbc);
    final ResourceLink link = new ResourceLink();
    final SocialPublishTarget target = new SocialPublishTarget();
    final SocialPostLog log = new SocialPostLog();

    @BeforeEach void setUp() {
        var movie = new MovieMetadata();
        movie.setId("film"); movie.setTitleCn("测试片");
        when(movies.getOne(any(Wrapper.class))).thenReturn(movie);
        link.setId(9L); link.setMovieId("film"); link.setProvider("QUARK"); link.setSource("RESOURCE_HUB");
        link.setUrl("https://pan.quark.cn/s/example");
        when(links.list(any(Wrapper.class))).thenReturn(List.of(link));
        when(links.getById(9L)).thenReturn(link);
        target.setId(7L); target.setName("site"); target.setPlatform("WEIBO"); target.setEnabled(true);
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target));
        when(targets.getById(7L)).thenReturn(target);
        log.setId(11L); log.setTargetId(7L); log.setResourceLinkId(9L); log.setMovieId("film");
        log.setPlatform("WEIBO"); log.setStatus("PREPARE_FAILED");
        when(logs.getById(11L)).thenReturn(log);
        when(client.publish(11L)).thenReturn(Map.of("status","POSTED","detail","private"));
    }

    @AfterEach void close() { service.stopSyncs(); social.shutdown(); }

    private String waitForSync(Map<String, Object> submitted) {
        assertEquals("SYNCING", submitted.get("status"));
        String id = (String) submitted.get("jobId");
        assertNotNull(id);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                .until(() -> !"SYNCING".equals(service.syncStatus(id)));
        return service.syncStatus(id);
    }

    AutomationActionService.Confirmation confirm(int index) {
        var action = service.options("film").get(index);
        return new AutomationActionService.Confirmation("film", action, true, action.forum(), false, false);
    }

    private void tiebaDraft() {
        target.setPlatform("TIEBA");
        target.setAccountKey("default");
        target.setTargetRef("电影");
        target.setUpdatedAt(java.time.LocalDateTime.of(2027, 1, 1, 12, 0));
        log.setTitle("测试片");
        log.setPlatform("TIEBA");
        log.setUpdatedAt(target.getUpdatedAt());
        log.setErrorMessage("Failed before publication: 贴吧草稿核对失败，尚未提交帖子");
    }

    private ShareCheck probe(ShareStatus status) {
        return new ShareCheck(link.getId(), link.getMovieId(), link.getProvider(), ResourceHubHashUtils.sha256(link.getUrl()), status);
    }

    private void selectedShare() {
        when(jdbc.queryForList(contains("rl.id = ?"), eq(9L), eq("film"))).thenReturn(List.of(Map.of(
                "resource_link_id", 9L, "movie_id", "film", "provider", link.getProvider(),
                "url_hash", ResourceHubHashUtils.sha256(link.getUrl()))));
        when(client.checkShare(9L)).thenReturn(probe(ShareStatus.AVAILABLE));
    }

    @Test void manualResourceIsTrustedWithoutTransferButStillRequiresAnIdleQueueAndConfirmation() {
        tiebaDraft();
        log.setMovieId("another-film");
        link.setSource("ADMIN_MANUAL");
        link.setUrl(link.getUrl() + "?pwd=demo#folder");
        when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(log).thenReturn(null);
        var blocked = service.options("film").get(1);
        assertEquals("QUEUE_BUSY", blocked.reason());
        assertNull(blocked.shareReason());
        assertEquals("another-film", blocked.queue().movieId());
        assertEquals(11L, blocked.queue().logId());
        assertEquals("电影", blocked.queue().forum());
        assertTrue(blocked.queue().discardable());
        assertFalse(blocked.queue().needsReview());
        assertNotNull(blocked.queue().version());
        assertFalse(blocked.toString().contains(log.getErrorMessage()));
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("film", blocked, true, "电影", false, false)));
        var manual = confirm(1);
        assertEquals("SEND", manual.choice().kind());
        assertEquals(9L, manual.choice().resourceId());
        target.setPlatform("WEIBO");
        assertThrows(ResponseStatusException.class, () -> service.execute(manual));
        assertEquals("SEND_OWNED", confirm(1).choice().kind());
        assertEquals(9L, confirm(1).choice().resourceId());
        link.setMovieId("other");
        assertEquals("NO_SHARE", confirm(1).choice().reason());
        link.setMovieId("film");
        link.setUrl("https://pan.quark.cn.example.invalid/s/no");
        assertEquals("NO_SHARE", confirm(1).choice().reason());
        link.setUrl("https://pan.baidu.com/s/test");
        assertEquals("NO_SHARE", confirm(1).choice().reason());
        verifyNoInteractions(jdbc, client);
    }

    @Test void retryCannotUseAnUnconfirmedOrDailyLogForAnAdminShare() {
        link.setSource("ADMIN_MANUAL");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        log.setErrorMessage("[MANUAL_WEIBO_OWNED] Failed before publication");
        when(client.publishOwnedWeibo(11L)).thenReturn(Map.of("status", "POSTED"));
        var retry = confirm(1);
        assertEquals("RETRY", retry.choice().kind());
        assertEquals("POSTED", service.execute(retry).get("status"));
        verify(client).publishOwnedWeibo(11L);
        tiebaDraft();
        log.setErrorMessage("[DAILY_SYNC] Failed before publication");
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        verifyNoMoreInteractions(client);
    }

    @Test void aTrustedManualShareStillRequiresFreshVideoEvidenceBeforeCreatingAnyLog() {
        tiebaDraft();
        target.setPostsPerRun(1);
        link.setSource("ADMIN_MANUAL");
        selectedShare();
        when(client.health()).thenReturn(Map.of("tieba", Map.of("ready", true, "enabled", true,
                "forum", "电影", "publication", Map.of("status", "CLEAR"))));
        when(client.checkShare(9L)).thenReturn(probe(ShareStatus.UNAVAILABLE), probe(ShareStatus.INDETERMINATE),
                new ShareCheck(9L, "film", "QUARK", "replaced", ShareStatus.AVAILABLE));
        var command = confirm(1);
        assertEquals("SHARE_UNAVAILABLE", service.execute(command).get("status"));
        assertEquals("SHARE_CHECK_FAILED", service.execute(command).get("status"));
        assertEquals("SHARE_CHECK_FAILED", service.execute(command).get("status"));
        when(client.checkShare(9L)).thenAnswer(call -> {
            var ok = probe(ShareStatus.AVAILABLE);
            link.setCode("abcd");
            return ok;
        });
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        verify(logs, never()).save(any(SocialPostLog.class));
        verify(client, never()).publishTieba(anyLong(), anyString());
    }

    @Test void tiebaRetryBindsTheSameQueueVersionAndRefusesChangedDrafts() {
        tiebaDraft();
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var retry = confirm(1);
        assertEquals("RETRY", retry.choice().kind());
        assertEquals(SocialPublishingService.queueItem(log, target), retry.choice().queue());
        log.setErrorMessage("Failed before publication: 编辑器填写失败，尚未提交帖子");
        assertNotEquals(retry.choice().queue().version(), confirm(1).choice().queue().version());
        assertThrows(ResponseStatusException.class, () -> service.execute(retry));
        log.setErrorMessage("Failed before publication: 清理未确认");
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        verifyNoInteractions(jdbc, client);
    }

    @Test void closedTiebaHistoryKeepsTheLogAndNeverOffersAnotherSend() {
        tiebaDraft();
        log.setStatus("FAILED");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var closures = Map.of(
                "TIEBA_NOT_POSTED", "[TIEBA_NOT_POSTED] 已人工核实未发出，不再重试。原记录时间 2026-12-30 20:49:03 unconfirmed receipt",
                "TIEBA_DRAFT_DISCARDED", "[TIEBA_NOT_POSTED] 管理员放弃未提交的草稿，不再重试。原记录时间 2027-01-01 10:01:02 "
                        + "[DAILY_SYNC] " + log.getErrorMessage());
        for (var closure : closures.entrySet()) {
            log.setErrorMessage(closure.getValue());
            var input = confirm(1);
            var choice = input.choice();
            assertEquals("BLOCKED", choice.kind());
            assertEquals(closure.getKey(), choice.reason());
            assertEquals(11L, choice.logId());
            assertNull(choice.resourceId());
            assertEquals(choice.logId(), choice.queue().logId());
            assertEquals(closure.getKey(), choice.queue().resolution());
            assertEquals("FAILED", choice.queue().status());
            assertFalse(choice.queue().needsReview());
            assertFalse(choice.queue().discardable());
            assertFalse(choice.toString().contains(log.getErrorMessage()));
            assertThrows(ResponseStatusException.class, () -> service.execute(input));
        }
        var other = new SocialPostLog();
        other.setTargetId(target.getId());
        other.setId(12L);
        other.setStatus("UNKNOWN");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log, other));
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        other.setStatus("POSTED");
        assertEquals("ALREADY_SENT", confirm(1).choice().reason());
        target.setEnabled(false);
        assertEquals("TARGET_OFF", confirm(1).choice().reason());
        verifyNoInteractions(jdbc, client);
    }

    @Test void onlyExactReceiptFreeTiebaFailuresHaveAResolution() {
        tiebaDraft();
        log.setStatus("FAILED");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        String closed = "[TIEBA_NOT_POSTED] 已人工核实未发出，不再重试。原记录时间 2026-12-30 20:49:03 unconfirmed";
        for (String message : Arrays.asList(null, "legacy failure", "[TIEBA_NOT_POSTED] closed draft",
                "quoted " + closed, closed.replace("已人工核实", "未核实"), closed.replace("12-30", "02-30"),
                closed.replace("20:49:03", "25:49:03"), closed.replace("20:49:03", "20:49:03.000"))) {
            log.setErrorMessage(message);
            var choice = confirm(1).choice();
            assertEquals("CHECK_HISTORY", choice.reason());
            assertNull(choice.queue().resolution());
            assertTrue(choice.queue().needsReview());
        }
        log.setErrorMessage(closed);
        log.setMovieId("FILM");
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        log.setMovieId("film");
        for (String url : List.of("", "https://example.org/receipt")) {
            log.setExternalUrl(url);
            assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        }
        log.setExternalUrl(null);
        log.setPostedAt(log.getUpdatedAt());
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        log.setPostedAt(null);
        log.setPlatform("WEIBO");
        assertEquals("CHECK_HISTORY", confirm(1).choice().reason());
        log.setPlatform("TIEBA");
        for (String status : List.of("PREPARE_FAILED", "UNKNOWN", "PUBLISHING", "POSTED")) {
            log.setStatus(status);
            assertNull(SocialPublishingService.queueItem(log, target).resolution());
        }
        verifyNoInteractions(jdbc, client);
    }

    @Test void discardRequiresBooleanConfirmationAndTheExactCurrentBinding() {
        tiebaDraft();
        var version = SocialPublishingService.queueItem(log, target).version();
        for (var consent : List.of(false, "true", 1)) {
            var invalid = new DiscardTiebaDraft(7L, "film", 9L, "电影", version, consent);
            assertEquals(400, assertThrows(ResponseStatusException.class,
                    () -> social.discardTiebaDraft(11L, invalid)).getStatusCode().value());
        }
        for (var input : List.of(new DiscardTiebaDraft(8L, "film", 9L, "电影", version, true),
                new DiscardTiebaDraft(7L, "other", 9L, "电影", version, true),
                new DiscardTiebaDraft(7L, "film", 10L, "电影", version, true),
                new DiscardTiebaDraft(7L, "film", 9L, "另一个吧", version, true),
                new DiscardTiebaDraft(7L, "film", 9L, "电影", "stale", true))) {
            assertEquals(409, assertThrows(ResponseStatusException.class,
                    () -> social.discardTiebaDraft(11L, input)).getStatusCode().value());
        }
        var request = new DiscardTiebaDraft(7L, "film", 9L, "电影", version, true);
        assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(12L, request));
        target.setUpdatedAt(target.getUpdatedAt().plusSeconds(1));
        assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        verifyNoInteractions(jdbc, client);
    }

    @Test void discardRejectsInFlightUncertainHistoricalUnboundAndReceiptedRows() {
        tiebaDraft();
        var version = SocialPublishingService.queueItem(log, target).version();
        var request = new DiscardTiebaDraft(7L, "film", 9L, "电影", version, true);
        for (String status : List.of("PENDING", "PREPARING", "PUBLISHING", "UNKNOWN", "POSTED", "FAILED")) {
            log.setStatus(status);
            assertFalse(SocialPublishingService.queueItem(log, target).discardable());
            assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        }
        log.setStatus("PREPARE_FAILED");
        log.setErrorMessage("legacy error");
        assertFalse(SocialPublishingService.queueItem(log, target).discardable());
        for (String detail : List.of("CLEANUP", "清理未确认", "结果不明", "unconfirmed", "outcome unclear", "收到回执", "已提交")) {
            log.setErrorMessage("Failed before publication: " + detail);
            var row = SocialPublishingService.queueItem(log, target);
            assertTrue(row.needsReview());
            assertFalse(row.discardable());
            assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        }
        tiebaDraft();
        log.setExternalUrl("https://example.org/receipt");
        assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        log.setExternalUrl(null);
        log.setPostedAt(log.getUpdatedAt());
        assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        log.setPostedAt(null);
        target.setPlatform("WEIBO");
        assertThrows(ResponseStatusException.class, () -> social.discardTiebaDraft(11L, request));
        log.setPlatform("WEIBO");
        assertFalse(SocialPublishingService.queueItem(log, target).discardable());
        verifyNoInteractions(jdbc, client);
    }

    @Test void sendsOnlyTheSelectedResourceWithoutAdvancingAnotherMovie() {
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog selected = call.getArgument(0);
            assertEquals("film", selected.getMovieId());
            assertEquals(9L, selected.getResourceLinkId());
            selected.setId(11L);
            return true;
        });
        var command = confirm(1);
        assertEquals("SEND", command.choice().kind());
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("film", command.choice(), false, null, false, false)));
        assertEquals(Map.of("status", "POSTED"), service.execute(command));
        verify(client).publish(11L);
        verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
    }

    @Test void retriesExactLogAndRejectsStaleOrUncertainResults() {
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var command = confirm(1);
        assertEquals("RETRY", command.choice().kind());
        assertEquals(Map.of("status","POSTED"), service.execute(command));
        for (String status : List.of("POSTED","UNKNOWN","FAILED","PUBLISHING","PREPARING","OTHER")) {
            log.setStatus(status);
            assertEquals("BLOCKED", confirm(1).choice().kind());
            assertThrows(ResponseStatusException.class, () -> service.execute(command));
        }
        log.setStatus("PREPARE_FAILED");
        for (String reason : List.of("CLEANUP_UNCONFIRMED", "结果不明", "OUTCOME_UNKNOWN")) {
            log.setErrorMessage(reason);
            assertThrows(ResponseStatusException.class, () -> service.execute(command));
        }
        verify(client, times(1)).publish(11L);
        verify(logs, never()).save(any(SocialPostLog.class));
    }

    @Test void disabledTargetWrongFilmAndMissingForumCannotSend() {
        var command = confirm(1);
        target.setEnabled(false);
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        target.setEnabled(true);
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("other", command.choice(), true, null, false, false)));
        target.setPlatform("TIEBA"); target.setTargetRef("测试吧");
        var tieba = confirm(1);
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("film", tieba.choice(), true, "其他吧", false, false)));
        target.setPlatform("QQ_CHANNEL");
        assertEquals("CHECK_LEGACY", confirm(1).choice().reason());
        verifyNoInteractions(client);
    }

    @Test void tiebaFlowSendsTheSelectedOwnedShareAndRetriesItsOwnLogOnly() {
        target.setPlatform("TIEBA"); target.setTargetRef("电影"); target.setAccountKey("default");
        target.setPostsPerRun(3);
        link.setSource("GYING_PUBLISHED"); link.setSourceRef("ref");
        selectedShare();
        log.setPlatform("TIEBA");
        when(client.health()).thenReturn(Map.of("tieba", Map.of("ready", true, "enabled", true,
                "forum", "电影", "publication", Map.of("status", "CLEAR"))));
        when(logs.save(any(SocialPostLog.class))).thenAnswer(invocation -> {
            SocialPostLog row = invocation.getArgument(0);
            assertEquals(9L, row.getResourceLinkId());
            assertEquals("film", row.getMovieId());
            row.setId(11L);
            return true;
        });
        when(client.publishTieba(11L, "电影")).thenReturn(Map.of("status","PREPARE_FAILED"));
        var send = confirm(1);
        assertEquals("SEND", send.choice().kind());
        assertEquals("PREPARE_FAILED", service.execute(send).get("status"));
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var retry = confirm(1);
        assertEquals("RETRY", retry.choice().kind());
        assertEquals(11L, retry.choice().logId());
        assertThrows(ResponseStatusException.class, () -> service.execute(send));
        when(client.publishTieba(11L, "电影")).thenReturn(Map.of("status","POSTED"));
        assertEquals("POSTED", service.execute(retry).get("status"));
        log.setStatus("UNKNOWN");
        assertThrows(ResponseStatusException.class, () -> service.execute(retry));
        log.setStatus("PENDING");
        link.setSourceRef(null);
        assertEquals("NO_SHARE", confirm(1).choice().reason());
        verify(client, times(2)).publishTieba(11L, "电影");
        verify(logs).save(any(SocialPostLog.class));
        verify(client, times(2)).checkShare(9L);
    }

    @Test void onlyAnExplicitReviewCanSendTheExactUnconfirmedTiebaAttempt() {
        target.setPlatform("TIEBA"); target.setTargetRef("电影"); target.setAccountKey("default"); target.setPostsPerRun(3);
        log.setPlatform("TIEBA"); log.setStatus("UNKNOWN");
        log.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 31, 13, 15));
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var unconfirmed = confirm(1);
        assertEquals("REVIEW_TIEBA", unconfirmed.choice().kind());
        assertThrows(ResponseStatusException.class, () -> service.execute(unconfirmed));
        var review = new AutomationActionService.Confirmation("film", unconfirmed.choice(), true, "电影", true, false);
        when(client.health()).thenReturn(Map.of("tieba", Map.of("ready", true, "enabled", true,
                "forum", "电影", "publication", Map.of("status", "UNKNOWN", "logId", 11))));
        selectedShare();
        when(client.checkShare(9L)).thenReturn(probe(ShareStatus.UNAVAILABLE), probe(ShareStatus.AVAILABLE));
        assertEquals("SHARE_UNAVAILABLE", service.execute(review).get("status"));
        verify(client, never()).publishReviewedTieba(anyLong(), anyMap());
        assertEquals("UNKNOWN", log.getStatus());
        when(client.publishReviewedTieba(eq(11L), anyMap())).thenReturn(Map.of("status","POSTED"));
        assertEquals("POSTED", service.execute(review).get("status"));
        log.setUpdatedAt(log.getUpdatedAt().plusSeconds(1));
        assertThrows(ResponseStatusException.class, () -> service.execute(review));
        log.setExternalUrl("https://example.org/post");
        assertEquals("BLOCKED", confirm(1).choice().kind());
        verify(client).publishReviewedTieba(eq(11L), argThat(r -> "2026-12-31 13:15:00".equals(r.get("expectedUpdatedAt"))));
        verify(client, never()).publishTieba(anyLong(), anyString());
        verify(logs, never()).save(any(SocialPostLog.class));
    }

    @Test void rechecksOnlyTheExactProviderAndLeavesThePublicationUntouched() {
        target.setPlatform("TIEBA"); target.setTargetRef("电影");
        log.setPlatform("TIEBA"); log.setStatus("UNKNOWN");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        when(links.list(any(Wrapper.class))).thenReturn(List.of());
        link.setProvider("XUNLEI"); link.setUrl("https://pan.xunlei.com/s/example");
        link.setType("DISK"); link.setStatus("ACTIVE"); link.setLinkStatus("NORMAL");
        link.setAuditStatus(1); link.setAutoCollected(true); link.setLastCheckError("bad");
        link.setUpdatedAt(java.time.LocalDateTime.now()); link.setValidatedAt(link.getUpdatedAt());
        var check = confirm(1);
        assertEquals("CHECK_TIEBA_LINK", check.choice().kind());
        assertEquals(11L, check.choice().queue().logId());
        assertFalse(check.choice().queue().discardable());
        verifyNoInteractions(client);
        when(client.checkShare(9L)).thenReturn(probe(ShareStatus.INDETERMINATE),
                new ShareCheck(9L, "film", "QUARK", ResourceHubHashUtils.sha256(link.getUrl()), ShareStatus.AVAILABLE),
                probe(ShareStatus.AVAILABLE));
        assertEquals("CHECK_FAILED", service.execute(check).get("status"));
        assertEquals("CHECK_FAILED", service.execute(check).get("status"));
        verify(links, never()).update(any(Wrapper.class));
        when(links.update(any(Wrapper.class))).thenReturn(true);
        assertEquals("CHECKED", service.execute(check).get("status"));
        link.setReportCount(1);
        assertThrows(ResponseStatusException.class, () -> service.execute(check));
        verify(links).update(any(Wrapper.class));
        verify(client, times(3)).checkShare(9L);
        verifyNoMoreInteractions(client);
        log.setUpdatedAt(link.getUpdatedAt());
        link.setSource("ADMIN_MANUAL");
        link.setReportCount(0);
        link.setValidatedAt(null);
        link.setAutoCollected(false);
        assertEquals("CHECK_TIEBA_LINK", confirm(1).choice().kind());
        link.setAuditStatus(0);
        assertEquals("NO_SHARE", confirm(1).choice().reason());
    }

    @Test void syncRequiresSingleMappingAndRechecksShare() {
        assertEquals("CHECK_MAPPING", confirm(0).choice().reason());
        when(config.isDriveGyingPublishEnabled("QUARK")).thenReturn(true);
        assertEquals("CHECK_MAPPING", confirm(0).choice().reason());
        mapped();
        var command = confirm(0);
        when(gying.syncSelectedResource(link, command.choice().version(), false)).thenReturn(true);
        assertEquals("SYNCED", waitForSync(service.execute(command)));
        link.setUrl("https://example.org/s/test");
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        verify(gying).syncSelectedResource(link, command.choice().version(), false);
    }

    @Test void syncRevalidatesWhenResourceBecomesSharedAndReportsRemoteProtection() {
        mapped();
        when(config.isDriveGyingPublishEnabled("QUARK")).thenReturn(true);
        var command = confirm(0);
        when(links.count(any(Wrapper.class))).thenReturn(1L);
        assertEquals("SHARED_RESOURCE", confirm(0).choice().reason());
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        verifyNoInteractions(gying);
        when(links.count(any(Wrapper.class))).thenReturn(0L);
        when(gying.syncSelectedResource(link, command.choice().version(), false))
                .thenThrow(new GyingSourceWorkflowService.SharedPublicationException());
        assertEquals("SHARED_RESOURCE", waitForSync(service.execute(command)));
    }

    @Test void slowSyncIsSingleFlightAndStatusReadsNeverReplayIt() throws Exception {
        mapped();
        when(config.isDriveGyingPublishEnabled("QUARK")).thenReturn(true);
        var command = confirm(0);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(gying.syncSelectedResource(link, command.choice().version(), false)).thenAnswer(call -> {
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            throw new IllegalStateException("unconfirmed lookup");
        });
        var submitted = service.execute(command);
        try {
            assertEquals(submitted.get("jobId"), service.activeSync("film"));
            assertNull(service.activeSync("other"));
            assertEquals("SYNCING", service.syncStatus(service.activeSync("film")));
            assertEquals("UNKNOWN", service.syncStatus("lost-job"));
            assertThrows(ResponseStatusException.class, () -> service.execute(command));
        } finally {
            release.countDown();
        }
        assertEquals("UNCONFIRMED", waitForSync(submitted));
        assertNull(service.activeSync("film"));
        verify(gying).syncSelectedResource(link, command.choice().version(), false);
        verifyNoInteractions(client);
    }

    @Test void sharedGyingLinkBlocksOnlyThatChannelAndInvalidatesPriorConfirmation() {
        mapped();
        when(config.isDriveGyingPublishEnabled("QUARK")).thenReturn(true);
        var command = confirm(0);
        when(links.count(any(Wrapper.class))).thenReturn(1L);
        assertEquals("SHARED_RESOURCE", confirm(0).choice().reason());
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        when(links.count(any(Wrapper.class))).thenReturn(0L);
        link.setName("漫威 66部");
        assertEquals("SHARED_RESOURCE", confirm(0).choice().reason());
        assertEquals("WEIBO", confirm(1).choice().platform());
        verifyNoInteractions(gying);
    }

    private MovieSourceIdentity mapped() {
        var identity = new MovieSourceIdentity();
        identity.setSourceType("mv"); identity.setExternalId("mapped");
        link.setUpdatedAt(java.time.LocalDateTime.now());
        when(identities.list(any(Wrapper.class))).thenReturn(List.of(identity));
        return identity;
    }

    @Test void disabledProviderAllowsOnlyAnExplicitSingleMovieAndMapping() {
        var identity = mapped();
        var normal = confirm(0);
        var choice = normal.choice();
        assertEquals("SYNC_ONCE", choice.kind());
        assertThrows(ResponseStatusException.class, () -> service.execute(normal));
        var approved = new AutomationActionService.Confirmation("film", choice, true, null, false, true);
        when(gying.syncSelectedResource(link, choice.version(), true)).thenReturn(true);
        assertEquals("SYNCED", waitForSync(service.execute(approved)));
        identity.setExternalId("changed");
        assertThrows(ResponseStatusException.class, () -> service.execute(approved));
        when(identities.list(any(Wrapper.class))).thenReturn(List.of(identity, identity));
        assertEquals("CHECK_MAPPING", confirm(0).choice().reason());
        when(links.list(any(Wrapper.class))).thenReturn(List.of());
        assertEquals("NO_SHARE", confirm(0).choice().reason());
        verify(gying).syncSelectedResource(link, choice.version(), true);
        verifyNoMoreInteractions(gying);
        verifyNoInteractions(client);
    }
}
