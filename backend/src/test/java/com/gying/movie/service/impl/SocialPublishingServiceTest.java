package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.gying.movie.client.SocialPublisherClient;
import com.gying.movie.dto.ShareCheck;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.entity.SocialPostLog;
import com.gying.movie.entity.SocialPublishTarget;
import com.gying.movie.service.ISocialPostLogService;
import com.gying.movie.service.ISocialPublishTargetService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SocialPublishingServiceTest {
    private final ISocialPublishTargetService targets = mock(ISocialPublishTargetService.class);
    private final ISocialPostLogService logs = mock(ISocialPostLogService.class);
    private final SocialPublisherClient publisher = mock(SocialPublisherClient.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SocialPublishingService service = new SocialPublishingService(targets, logs, publisher, jdbc);
    private SocialPublishTarget target;

    @BeforeEach
    void setUp() {
        target = target(7L);
        when(targets.getById(7L)).thenReturn(target);
        when(jdbc.queryForList(anyString(), eq(7L))).thenReturn(List.of(
                Map.of("resource_link_id", 19L, "movie_id", "fixture-movie", "title", "Fixture")));
    }

    @AfterEach
    void tearDown() { service.shutdown(); }

    @Test
    void existingProtectedOutcomesAreNeverResetOrRepublishedEvenWithAStaleCandidate() {
        for (String status : List.of("POSTED", "PREPARING", "PUBLISHING", "UNKNOWN", "FAILED", "FUTURE_STATE")) {
            SocialPostLog existing = log(status);
            when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(existing);

            Map<String, Object> result = service.publishNext(7L, true);

            assertEquals(status, result.get("status"));
            assertEquals(status, existing.getStatus());
            assertEquals("keep diagnostic", existing.getErrorMessage());
            assertEquals(false, result.get("retryable"));
        }
        verifyNoInteractions(publisher);
        verify(logs, never()).save(any(SocialPostLog.class));
        verify(logs, never()).saveOrUpdate(any(SocialPostLog.class));
        verify(logs, never()).updateById(any(SocialPostLog.class));
    }

    @Test
    void aNewLogIsInsertedOnceAndThePublisherOwnsAllFurtherTransitions() {
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog created = call.getArgument(0); created.setId(12L); return true;
        });
        when(publisher.publish(12L)).thenReturn(Map.of("status", "POSTED", "ok", true));

        var result = service.publishNext(7L, true);

        assertEquals("POSTED", result.get("status"));
        ArgumentCaptor<SocialPostLog> captor = ArgumentCaptor.forClass(SocialPostLog.class);
        verify(logs).save(captor.capture());
        assertEquals("PENDING", captor.getValue().getStatus());
        assertEquals(19L, captor.getValue().getResourceLinkId());
        verify(publisher).publish(12L);
        verify(logs, never()).saveOrUpdate(any(SocialPostLog.class));
        verify(logs, never()).updateById(any(SocialPostLog.class));
    }

    @Test
    void aConcurrentInsertReturnsTheWinningRowWithoutClearingItsOwnership() {
        SocialPostLog winner = log("PUBLISHING");
        when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(null, winner);
        when(logs.save(any(SocialPostLog.class))).thenThrow(new DuplicateKeyException("fixture race"));

        var result = service.publishNext(7L, true);

        assertEquals("PUBLISHING", result.get("status"));
        assertEquals("keep diagnostic", winner.getErrorMessage());
        verifyNoInteractions(publisher);
        verify(logs, never()).updateById(any(SocialPostLog.class));
    }

    @Test
    void anUnresolvedInsertRaceOrFailedSaveNeverStartsPublishing() {
        when(logs.save(any(SocialPostLog.class))).thenThrow(new DuplicateKeyException("fixture race"));
        assertThrows(DuplicateKeyException.class, () -> service.publishNext(7L, true));
        when(logs.save(any(SocialPostLog.class))).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.publishNext(7L, true));
        verifyNoInteractions(publisher);
    }

    @Test
    void queuingWithoutRunNowDoesNotSubmitExistingPendingLogs() {
        SocialPostLog pending = log("PENDING");
        when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(pending);

        var result = service.publishNext(7L, false);

        assertEquals("PENDING", result.get("status"));
        verifyNoInteractions(publisher);
        verify(logs, never()).saveOrUpdate(any(SocialPostLog.class));
    }

    @Test
    void retryOnlyAllowsUnsubmittedAndProvenPreparationFailuresWithoutResettingStatus() {
        when(publisher.publish(12L)).thenReturn(Map.of("status", "POSTED"));
        for (String status : List.of("PENDING", "PREPARE_FAILED")) {
            SocialPostLog existing = log(status);
            when(logs.getById(12L)).thenReturn(existing);
            assertEquals("POSTED", service.retry(12L).get("status"));
            assertEquals(status, existing.getStatus());
            assertEquals("keep diagnostic", existing.getErrorMessage());
        }
        verify(publisher, times(2)).publish(12L);
        verify(logs, never()).updateById(any(SocialPostLog.class));
    }

    @Test
    void retryRejectsHistoricalFailedUnknownPostedAndActiveStates() {
        for (String status : Arrays.asList("FAILED", "UNKNOWN", "POSTED", "PREPARING", "PUBLISHING", "FUTURE", null)) {
            when(logs.getById(12L)).thenReturn(log(status));
            ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.retry(12L));
            assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        }
        verifyNoInteractions(publisher);
        verify(logs, never()).updateById(any(SocialPostLog.class));
    }

    @Test
    void retryRejectsDisabledOrMissingTargetsBeforeSending() {
        when(logs.getById(12L)).thenReturn(log("PENDING"));
        target.setEnabled(false);
        assertThrows(IllegalStateException.class, () -> service.retry(12L));
        when(targets.getById(7L)).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.retry(12L));
        when(logs.getById(12L)).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.retry(12L));
        verifyNoInteractions(publisher);
    }

    @Test
    void publisherUncertaintyIsNotOverwrittenByAnOlderDatabaseRead() {
        when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(log("PENDING"));
        when(publisher.publish(12L)).thenReturn(Map.of("status", "UNKNOWN", "blocked", true));

        var result = service.publishNext(7L, true);

        assertEquals("UNKNOWN", result.get("status")); assertEquals(true, result.get("blocked"));
        verify(logs, never()).getById(12L);
    }

    @Test
    void candidateSelectionBlocksProtectedMoviesAcrossResourceVersions() {
        when(jdbc.queryForList(anyString(), eq(7L))).thenReturn(List.of());
        assertEquals("SKIPPED", service.publishNext(7L, true).get("status"));
        ArgumentCaptor<String> query = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(query.capture(), eq(7L));
        assertTrue(query.getValue().contains("existing.movie_id = rl.movie_id"));
        assertTrue(query.getValue().contains("existing.status NOT IN ('PENDING', 'PREPARE_FAILED')"));
        assertTrue(query.getValue().contains("rl.source = 'RESOURCE_HUB'"));
        verifyNoInteractions(publisher);
    }

    @Test
    void batchSummariesKeepInFlightAndUnconfirmedResultsSeparateFromSuccess() {
        var spied = spy(service);
        when(targets.listByIds(List.of(7L, 8L, 9L, 10L))).thenReturn(List.of(target(7L), target(8L), target(9L), target(10L)));
        doReturn(Map.of("status", "POSTED")).when(spied).publishNext(7L, true);
        doReturn(Map.of("status", "PUBLISHING")).when(spied).publishNext(8L, true);
        doReturn(Map.of("status", "PREPARE_FAILED")).when(spied).publishNext(9L, true);
        doThrow(new IllegalStateException("publisher acknowledgement missing")).when(spied).publishNext(10L, true);

        var result = spied.publishNext(List.of(7L, 8L, 9L, 10L), true);

        assertEquals(1, result.get("posted")); assertEquals(1, result.get("processing"));
        assertEquals(1, result.get("failed")); assertEquals(1, result.get("unknown"));
    }

    @Test
    void existingPendingQueueIsResumedBeforeNewCandidatesEvenAfterResourceVersionChanges() {
        SocialPostLog queued = log("PREPARE_FAILED");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(queued));
        when(publisher.publish(12L)).thenReturn(Map.of("status", "POSTED"));
        assertEquals("POSTED", service.publishNext(7L, true).get("status"));
        verifyNoInteractions(jdbc);
        verify(logs, never()).save(any(SocialPostLog.class));
        verify(publisher).publish(12L);
    }

    @Test
    void loggingInAfterAuthenticationFailureResumesTheSameLogEvenAfterTodaysAutomaticRun() {
        automaticTargetAlreadyRun();
        SocialPostLog failed = authenticationFailure(LocalDateTime.now().minusHours(1));
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(failed));
        when(logs.getById(12L)).thenReturn(failed);
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true,
                "sessionUpdatedAt", OffsetDateTime.now().toString()));
        when(publisher.publish(12L)).thenReturn(Map.of("status", "POSTED"));

        service.runDueTargets();

        verify(publisher, timeout(2000)).publish(12L);
        verify(logs, never()).updateById(any(SocialPostLog.class));
        verify(targets, never()).updateById(any(SocialPublishTarget.class));
        assertEquals("PREPARE_FAILED", failed.getStatus());
    }

    @Test
    void theSameExpiredSessionOrAnUnreadyPublisherDoesNotTriggerAuthenticationRecovery() {
        automaticTargetAlreadyRun();
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(authenticationFailure(LocalDateTime.now())));
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true,
                "sessionUpdatedAt", OffsetDateTime.now().minusHours(1).toString()));
        service.runDueTargets();
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", false,
                "sessionUpdatedAt", OffsetDateTime.now().plusHours(1).toString()));
        service.runDueTargets();
        verify(publisher, never()).publish(anyLong());
    }

    @Test
    void authenticationRecoveryOnlySelectsMarkedUnsubmittedWeiboLogs() {
        automaticTargetAlreadyRun();
        when(logs.list(any(Wrapper.class))).thenReturn(List.of());
        service.runDueTargets();
        ArgumentCaptor<Wrapper> query = ArgumentCaptor.forClass(Wrapper.class);
        verify(logs).list(query.capture());
        String sql = query.getValue().getSqlSegment();
        assertTrue(sql.contains("status =")); assertTrue(sql.contains("platform ="));
        assertTrue(sql.contains("error_message LIKE")); assertTrue(sql.contains("external_url IS NULL"));
        verify(publisher, never()).weiboSessionStatus();
        verify(publisher, never()).publish(anyLong());
    }

    @Test
    void disabledAutomaticTargetsNeverResumeOnLogin() {
        automaticTargetAlreadyRun();
        target.setAutoPostEnabled(false);
        service.runDueTargets();
        verifyNoInteractions(publisher);
        verify(logs, never()).list(any(Wrapper.class));
    }

    @Test
    void recoveryHonorsTheConfiguredBatchSize() {
        automaticTargetAlreadyRun(); target.setPostsPerRun(3);
        SocialPostLog first = authenticationFailure(LocalDateTime.now().minusHours(1));
        SocialPostLog second = authenticationFailure(LocalDateTime.now().minusHours(1)); second.setId(13L);
        SocialPostLog third = authenticationFailure(LocalDateTime.now().minusHours(1)); third.setId(14L);
        SocialPostLog fourth = authenticationFailure(LocalDateTime.now().minusHours(1)); fourth.setId(15L);
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(first, second, third, fourth));
        when(logs.getById(12L)).thenReturn(first); when(logs.getById(13L)).thenReturn(second);
        when(logs.getById(14L)).thenReturn(third);
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true,
                "sessionUpdatedAt", OffsetDateTime.now().toString()));
        when(publisher.publish(anyLong())).thenReturn(Map.of("status", "POSTED"));
        service.runDueTargets();
        verify(publisher, timeout(2000)).publish(14L);
        verify(publisher, never()).publish(15L);
    }

    @Test
    void aRenewedLoginFailureStopsTheRecoveredBatchBeforeTheNextPost() {
        automaticTargetAlreadyRun(); target.setPostsPerRun(3);
        SocialPostLog first = authenticationFailure(LocalDateTime.now().minusHours(1));
        SocialPostLog second = authenticationFailure(LocalDateTime.now().minusHours(1)); second.setId(13L);
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(first, second));
        when(logs.getById(12L)).thenReturn(first);
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true,
                "sessionUpdatedAt", OffsetDateTime.now().toString()));
        when(publisher.publish(12L)).thenReturn(Map.of("status", "PREPARE_FAILED", "authenticationRequired", true));
        service.runDueTargets();
        verify(publisher, timeout(2000)).publish(12L);
        verify(publisher, after(100).never()).publish(13L);
    }

    @Test
    void recoveryKeepsTheConfiguredPostIntervalAndDoesNotOverlapSchedulerTicks() {
        automaticTargetAlreadyRun(); target.setPostsPerRun(3); target.setPostIntervalSeconds(500);
        SocialPostLog first = authenticationFailure(LocalDateTime.now().minusHours(1));
        SocialPostLog second = authenticationFailure(LocalDateTime.now().minusHours(1)); second.setId(13L);
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(first, second));
        when(logs.getById(12L)).thenReturn(first);
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true,
                "sessionUpdatedAt", OffsetDateTime.now().toString()));
        when(publisher.publish(12L)).thenReturn(Map.of("status", "POSTED"));
        service.runDueTargets();
        verify(publisher, timeout(2000)).publish(12L);
        service.runDueTargets();
        verify(publisher, after(100).times(1)).publish(12L);
        verify(publisher, never()).publish(13L);
    }

    @Test
    void unsuccessfulPublicationStopsAnAutomaticBatchBeforeSelectingAnotherMovie() {
        automaticTargetAlreadyRun(); target.setLastAutoRunAt(null);
        target.setScheduleTime("00:00"); target.setPostsPerRun(3);
        var spied = spy(service);
        doReturn(Map.of("status", "UNKNOWN", "publisher", Map.of("ok", false, "status", "UNKNOWN")))
                .when(spied).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
        spied.runDueTargets();
        verify(spied, timeout(2000)).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
        verify(spied, after(100).times(1)).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
    }

    @Test
    void aLostPublisherResponseStopsTheAutomaticBatch() {
        automaticTargetAlreadyRun(); target.setLastAutoRunAt(null);
        target.setScheduleTime("00:00"); target.setPostsPerRun(3);
        var spied = spy(service);
        doThrow(new IllegalStateException("publisher response lost")).when(spied).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
        spied.runDueTargets();
        verify(spied, timeout(2000)).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
        verify(spied, after(100).times(1)).publishNext(eq(target), eq(true), isNull(), any(LocalDateTime.class));
    }

    @Test
    void ownedPreviewIsReadOnlyAndDoesNotIncludeShareUrls() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq(7L))).thenReturn(2L);
        when(jdbc.queryForList(contains("rl.source IN ('GYING_PUBLISHED', 'ADMIN_MANUAL')"), eq(7L))).thenReturn(List.of());
        when(logs.count(any(Wrapper.class))).thenReturn(0L, 4L);

        var preview = service.previewOwnedWeibo(7L);

        assertEquals(2L, preview.get("available"));
        assertTrue(preview.containsKey("candidate"));
        assertNull(preview.get("candidate"));
        assertEquals(4L, preview.get("unknown"));
        verify(jdbc).queryForList(andSql("REGEXP_LIKE", "existing.movie_id", "AS share_host"), eq(7L));
        verify(logs, never()).save(any(SocialPostLog.class));
        verifyNoInteractions(publisher);
    }

    @Test
    void ownedConfirmationRechecksExactIdAndNeverFallsBackToAnotherCandidate() {
        var candidate = Map.<String, Object>of("resource_link_id", 22L, "movie_id", "owned", "title", "Fixture owned");
        when(jdbc.queryForList(contains("AND rl.id = ?"), eq(7L), eq(22L)))
                .thenReturn(List.of(), List.of(candidate));
        assertThrows(ResponseStatusException.class, () -> service.publishOwnedWeibo(7L, 22L));
        verifyNoInteractions(publisher);
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog created = call.getArgument(0);
            assertEquals(22L, created.getResourceLinkId());
            assertTrue(created.getErrorMessage().startsWith("[MANUAL_WEIBO_OWNED]"));
            created.setId(12L);
            return true;
        });
        when(publisher.publishOwnedWeibo(12L)).thenReturn(Map.of("status", "UNKNOWN"));
        assertEquals("UNKNOWN", service.publishOwnedWeibo(7L, 22L).get("status"));
        verify(publisher).publishOwnedWeibo(12L);
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void anOccupiedQueuePreventsConfirmationBeforeCandidateLookup() {
        when(logs.count(any(Wrapper.class))).thenReturn(1L);
        assertThrows(ResponseStatusException.class, () -> service.publishOwnedWeibo(7L, 22L));
        verifyNoInteractions(jdbc, publisher);
    }

    @Test
    void publicationOfOneTargetDoesNotBlockOtherTargets() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(targets.getById(8L)).thenReturn(target(8L));
        when(logs.getOne(any(Wrapper.class), eq(false))).thenReturn(log("PENDING"));
        when(publisher.publish(12L)).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
            return Map.of("status", "UNKNOWN");
        });
        var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> service.publishNext(7L, true));
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(ResponseStatusException.class, () -> service.publishOwnedWeibo(7L, 22L));
            assertEquals("SKIPPED", service.publishNext(8L, true).get("status"));
        } finally { release.countDown(); }
        assertEquals("UNKNOWN", running.get(5, java.util.concurrent.TimeUnit.SECONDS).get("status"));
    }

    @Test
    void ownedRetryDoesNotCrossAnExistingSameFilmPublication() {
        SocialPostLog owned = log("PREPARE_FAILED");
        owned.setPlatform("WEIBO"); owned.setMovieId("owned");
        owned.setErrorMessage("[MANUAL_WEIBO_OWNED] Failed before publication");
        when(logs.getById(12L)).thenReturn(owned);
        when(jdbc.queryForObject(contains("movie_id = ?"), eq(Long.class), eq(7L), eq("owned"), eq(12L))).thenReturn(1L);
        assertThrows(ResponseStatusException.class, () -> service.retry(12L));
        verifyNoInteractions(publisher);
    }

    @Test
    void anOwnedFailureIsNeverSentByWeiboLoginRecovery() {
        automaticTargetAlreadyRun();
        SocialPostLog owned = authenticationFailure(LocalDateTime.now().minusHours(1));
        owned.setErrorMessage("[MANUAL_WEIBO_OWNED] [WEIBO_AUTH_REQUIRED] login again");
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(owned));
        when(logs.getById(12L)).thenReturn(owned);
        when(publisher.weiboSessionStatus()).thenReturn(Map.of("ready", true, "sessionUpdatedAt", OffsetDateTime.now().toString()));
        service.runDueTargets();
        verify(publisher, after(200).never()).publish(anyLong());
        verify(publisher, never()).publishOwnedWeibo(anyLong());
    }

    private String andSql(String... required) {
        return argThat(sql -> Arrays.stream(required).allMatch(sql::contains));
    }

    private void automaticTargetAlreadyRun() {
        when(targets.updateById(any(SocialPublishTarget.class))).thenReturn(true);
        target.setAutoPostEnabled(true); target.setLastAutoRunAt(LocalDateTime.now());
        target.setPostIntervalSeconds(0);
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target));
    }

    private SocialPostLog authenticationFailure(LocalDateTime failedAt) {
        SocialPostLog failed = log("PREPARE_FAILED"); failed.setPlatform("WEIBO");
        failed.setErrorMessage("[WEIBO_AUTH_REQUIRED] Log in again"); failed.setUpdatedAt(failedAt);
        return failed;
    }

    private SocialPostLog log(String status) {
        SocialPostLog log = new SocialPostLog(); log.setId(12L); log.setTargetId(7L);
        log.setStatus(status); log.setErrorMessage("keep diagnostic"); return log;
    }

    private SocialPublishTarget target(Long id) {
        SocialPublishTarget target = new SocialPublishTarget(); target.setId(id);
        target.setEnabled(true); target.setPlatform("WEIBO"); return target;
    }
    @Test
    void tiebaRequiresExplicitConfirmationBeforeQueueingAndSkipsAutomaticPaths() {
        target.setPlatform("TIEBA");
        target.setAccountKey("default");
        target.setTargetRef("电影");
        target.setPostsPerRun(1);
        target.setAutoPostEnabled(false);
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target));
        assertThrows(ResponseStatusException.class, () -> service.publishNext(7L, true));
        assertThrows(ResponseStatusException.class, () -> service.publishNext(7L, false));
        assertThrows(ResponseStatusException.class, () -> service.confirmTieba(7L, "其他"));
        when(publisher.health()).thenReturn(Map.of("tieba", Map.of("enabled", false)));
        assertThrows(ResponseStatusException.class, () -> service.confirmTieba(7L, "电影"));
        assertEquals(1, service.publishNext(List.<Long>of(), true).get("skipped"));
        service.runDueTargets();
        verify(targets, never()).updateById(any(SocialPublishTarget.class));
        verifyNoInteractions(logs);
        when(publisher.health()).thenReturn(tiebaHealth("CLEAR"));
        SocialPostLog pending = log("PENDING");
        pending.setPlatform("TIEBA");
        pending.setMovieId("m"); pending.setResourceLinkId(19L);
        when(jdbc.queryForList(contains("rl.id = ?"), eq(19L), eq("m"))).thenReturn(List.of(tiebaCandidate(19L, "m")));
        when(publisher.checkShare(19L)).thenReturn(checked(19L, "m", ShareStatus.UNAVAILABLE), checked(19L, "m", ShareStatus.AVAILABLE));
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(pending));
        assertEquals("SHARE_UNAVAILABLE", service.confirmTieba(7L, "电影").get("status"));
        verify(publisher, never()).publishTieba(anyLong(), anyString());
        verify(logs, never()).save(any(SocialPostLog.class));
        when(publisher.publishTieba(pending.getId(), "电影")).thenReturn(Map.of("status", "POSTED"));
        assertEquals("POSTED", service.confirmTieba(7L, "电影").get("status"));
        verify(publisher, never()).publish(anyLong());
    }

    private Map<String, Object> tiebaHealth(String status) {
        return Map.of("tieba", Map.of("enabled", true, "ready", true, "forum", "电影",
                "publication", Map.of("status", status, "logId", 45, "retryAfterSeconds", 61)));
    }

    @Test void tiebaExplainsEachBlockBeforeQueueingAndFailsClosedWithAnOldPublisher() {
        target.setPlatform("TIEBA"); target.setAccountKey("default"); target.setTargetRef("电影");
        target.setPostsPerRun(1);
        Map.of("UNKNOWN", "#45 发布结果未确认", "PREPARING", "#45 正在处理", "PUBLISHING", "#45 正在处理",
                "COOLDOWN", "2 分钟", "ERROR", "无法核对").forEach((state, expected) -> {
            when(publisher.health()).thenReturn(tiebaHealth(state));
            var error = assertThrows(ResponseStatusException.class, () -> service.confirmTieba(7L, "电影"));
            assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
            assertTrue(error.getReason().contains(expected));
        });
        when(publisher.health()).thenReturn(Map.of("tieba", Map.of("enabled", true, "ready", true, "forum", "电影")));
        assertThrows(ResponseStatusException.class, () -> service.confirmTieba(7L, "电影"));
        verifyNoInteractions(logs, jdbc);
        verify(publisher, never()).publishTieba(anyLong(), anyString());
    }

    @Test void forumReadinessIsIndependentAndDoesNotOverrideTheAccountCooldown() {
        target.setPlatform("TIEBA"); target.setAccountKey("default"); target.setTargetRef("网盘资源");
        target.setPostsPerRun(2);
        var state = Map.of("enabled", true, "forum", "电影", "ready", false,
                "forums", List.of(Map.of("forum", "电影", "ready", false), Map.of("forum", "网盘资源", "ready", true)),
                "publication", Map.of("status", "COOLDOWN", "retryAfterSeconds", 135));
        when(publisher.health()).thenReturn(Map.of("tieba", state));
        assertEquals(state, service.requireTiebaReady(target, "网盘资源"));
        assertThrows(ResponseStatusException.class, () -> service.confirmTieba(7L, "网盘资源"));
        target.setTargetRef("电影");
        assertThrows(ResponseStatusException.class, () -> service.requireTiebaReady(target, "电影"));
        target.setTargetRef("未配置");
        assertThrows(ResponseStatusException.class, () -> service.requireTiebaReady(target, "未配置"));
        verify(logs, never()).save(any(SocialPostLog.class));
    }

    @Test void simultaneousForumsDoNotConsumeTheirScheduleDuringSharedCooldown() {
        var other = target(8L);
        for (var forum : List.of(target, other)) {
            forum.setPlatform("TIEBA"); forum.setAccountKey("default"); forum.setAutoPostEnabled(true);
            forum.setScheduleTime("00:00"); forum.setTargetRef("电影" + forum.getId()); forum.setPostsPerRun(3);
        }
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target, other));
        when(publisher.health()).thenReturn(tiebaHealth("COOLDOWN"));
        service.runDueTargets();
        verify(publisher, timeout(1500)).health();
        verify(targets, after(100).never()).updateById(any(SocialPublishTarget.class));
        verify(logs, never()).save(any(SocialPostLog.class));
    }

    private Map<String, Object> tiebaCandidate(long id, String movieId) {
        return Map.of("resource_link_id", id, "movie_id", movieId, "title", "film", "provider", "QUARK", "url_hash", "share" + id);
    }

    private ShareCheck checked(long id, String movieId, ShareStatus status) {
        return new ShareCheck(id, movieId, "QUARK", "share" + id, status);
    }

    @Test void nextTiebaSkipsConfirmedEmptyLinksAndStopsOnAnInconclusiveCheck() {
        target.setPlatform("TIEBA"); target.setAccountKey("default"); target.setTargetRef("电影"); target.setPostsPerRun(1);
        when(publisher.health()).thenReturn(tiebaHealth("CLEAR"));
        when(jdbc.queryForList(SocialPublishingService.TIEBA_NEXT_SQL, 7L))
                .thenReturn(List.of(tiebaCandidate(8L, "first"), tiebaCandidate(9L, "second")));
        when(publisher.checkShare(8L)).thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"))
                .thenReturn(checked(8L, "first", ShareStatus.UNAVAILABLE));
        when(publisher.checkShare(9L)).thenReturn(checked(9L, "second", ShareStatus.AVAILABLE));
        assertEquals("SHARE_CHECK_FAILED", service.confirmTieba(7L, "电影").get("status"));
        verify(logs, never()).save(any(SocialPostLog.class));
        verify(publisher, never()).checkShare(9L);
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog saved = call.getArgument(0);
            assertEquals(9L, saved.getResourceLinkId());
            assertEquals("second", saved.getMovieId());
            saved.setId(22L);
            return true;
        });
        when(publisher.publishTieba(22L, "电影")).thenReturn(Map.of("status", "POSTED"));
        assertEquals("POSTED", service.confirmTieba(7L, "电影").get("status"));
        verify(logs).save(any(SocialPostLog.class));
        verify(publisher).publishTieba(22L, "电影");
    }

    @Test void dailyTiebaDoesNotQueueAPostWhenNoCandidateStillHasVideos() {
        target.setPlatform("TIEBA");
        LocalDateTime since = LocalDateTime.now();
        var candidate = new java.util.HashMap<>(tiebaCandidate(8L, "film"));
        candidate.put("daily_sync", 1);
        when(jdbc.queryForList(SocialPublishingService.TIEBA_DAILY_SQL, 7L, since)).thenReturn(List.of(candidate));
        when(publisher.checkShare(8L)).thenReturn(checked(8L, "film", ShareStatus.UNAVAILABLE));
        assertEquals("SHARE_UNAVAILABLE", service.publishNext(target, true, "电影", since).get("status"));
        verify(logs, never()).save(any(SocialPostLog.class));
        verify(publisher, never()).publishDaily(anyLong(), anyString());
    }

    @Test void scheduledTiebaRechecksForumAndPublishesOneDailyChoice() {
        automaticTargetAlreadyRun();
        target.setPlatform("TIEBA"); target.setAccountKey("default"); target.setTargetRef("电影");
        target.setLastAutoRunAt(null); target.setScheduleTime("00:00"); target.setPostsPerRun(1);
        when(publisher.health()).thenReturn(tiebaHealth("CLEAR"));
        when(jdbc.queryForList(eq(SocialPublishingService.TIEBA_DAILY_SQL), eq(7L), any(LocalDateTime.class)))
                .thenReturn(List.of(tiebaCandidate(18L, "empty"), Map.of("resource_link_id", 19L, "movie_id", "m",
                        "title", "film", "daily_sync", 1, "provider", "QUARK", "url_hash", "share19")));
        when(publisher.checkShare(18L)).thenReturn(checked(18L, "empty", ShareStatus.UNAVAILABLE));
        when(publisher.checkShare(19L)).thenReturn(checked(19L, "m", ShareStatus.AVAILABLE));
        when(logs.save(any(SocialPostLog.class))).thenAnswer(invocation -> {
            SocialPostLog row = invocation.getArgument(0);
            assertEquals("[DAILY_SYNC] ", row.getErrorMessage()); row.setId(16L); return true;
        });
        when(publisher.publishDaily(16L, "电影")).thenReturn(Map.of("status", "POSTED"));
        service.runDueTargets();
        verify(publisher, timeout(2000)).publishDaily(16L, "电影");
        verify(publisher, never()).publish(anyLong());
    }

    private final LocalDateTime start = java.time.LocalDate.now().atTime(10, 0);
    private final java.util.concurrent.atomic.AtomicReference<String> continuation = new java.util.concurrent.atomic.AtomicReference<>("");

    private void startTiebaBatch(String secondResult) {
        automaticTargetAlreadyRun();
        target.setPlatform("TIEBA"); target.setAccountKey("default"); target.setTargetRef("电影");
        target.setLastAutoRunAt(null); target.setScheduleTime("00:00"); target.setPostsPerRun(3);
        when(publisher.health()).thenReturn(tiebaHealth("CLEAR"));
        var next = new java.util.concurrent.atomic.AtomicLong(10);
        when(jdbc.queryForList(eq(SocialPublishingService.TIEBA_DAILY_SQL), eq(7L), any(LocalDateTime.class)))
                .thenAnswer(call -> List.of(Map.of("resource_link_id", next.get(), "movie_id", "film" + next.get(),
                        "title", "film", "daily_sync", 1, "provider", "QUARK", "url_hash", "share" + next.get())));
        when(publisher.checkShare(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            return checked(id, "film" + id, ShareStatus.AVAILABLE);
        });
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog row = call.getArgument(0);
            row.setId(next.getAndIncrement());
            return true;
        });
        when(publisher.publishDaily(anyLong(), eq("电影"))).thenAnswer(call ->
                Map.of("status", Long.valueOf(11L).equals(call.getArgument(0)) ? secondResult : "POSTED"));
        when(targets.updateById(any(SocialPublishTarget.class))).thenAnswer(call -> {
            SocialPublishTarget stamp = call.getArgument(0);
            target.setLastAutoRunAt(stamp.getLastAutoRunAt());
            target.setUpdatedAt(stamp.getUpdatedAt());
            return true;
        });
        when(jdbc.queryForList(startsWith("SELECT config_value"), eq(String.class), eq(TiebaBatchProgress.KEY)))
                .thenAnswer(call -> List.of(continuation.get()));
        when(jdbc.update(contains("INSERT INTO sys_config"), eq(TiebaBatchProgress.KEY), anyString(), anyString()))
                .thenAnswer(call -> { continuation.set(call.getArgument(2)); return 1; });
        when(jdbc.update(startsWith("UPDATE sys_config"), eq(TiebaBatchProgress.KEY), anyString()))
                .thenAnswer(call -> {
                    if (!continuation.get().equals(call.getArgument(2))) return 0;
                    continuation.set("");
                    return 1;
                });
        when(logs.getById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            var receipt = log("POSTED");
            receipt.setTargetId(7L); receipt.setId(id); receipt.setPlatform("TIEBA");
            receipt.setPostedAt(start.plusHours(id - 10));
            receipt.setExternalUrl("https://example.invalid/post/" + id);
            return receipt;
        });
        tick(service, start);
        assertFalse(continuation.get().isBlank());
    }

    private void tick(SocialPublishingService instance, LocalDateTime at) {
        instance.runDueTargets(at);
        var active = (java.util.Set<?>) org.springframework.test.util.ReflectionTestUtils.getField(instance, "activeTargets");
        org.awaitility.Awaitility.await().atMost(3, java.util.concurrent.TimeUnit.SECONDS).until(active::isEmpty);
    }

    @Test void threePostsResumeAfterRestartWithOneStampAndNoEarlyOrFourthSend() {
        startTiebaBatch("POSTED");
        service.shutdown();
        var restarted = new SocialPublishingService(targets, logs, publisher, jdbc);
        try {
            tick(restarted, start.plusMinutes(59));
            verify(publisher, times(1)).health();
            when(publisher.health()).thenReturn(tiebaHealth("COOLDOWN"));
            tick(restarted, start.plusHours(1));
            verify(publisher, times(1)).publishDaily(anyLong(), eq("电影"));
            when(publisher.health()).thenReturn(tiebaHealth("CLEAR"));
            tick(restarted, start.plusMinutes(61));
            verify(publisher).publishDaily(11L, "电影");
            tick(restarted, start.plusHours(2));
            tick(restarted, start.plusHours(3));
            verify(publisher).publishDaily(12L, "电影");
            verify(publisher, times(3)).publishDaily(anyLong(), eq("电影"));
            verify(targets).updateById(any(SocialPublishTarget.class));
            assertTrue(continuation.get().isEmpty());
        } finally { restarted.shutdown(); }
    }

    @Test void tiebaDoesNotResumeAfterChangingForumOrStartingAnotherDay() {
        startTiebaBatch("POSTED");
        var progress = TiebaBatchProgress.load(jdbc);
        assertFalse(progress.matches(target, start.plusDays(1)));
        target.setTargetRef("其他");
        tick(service, start.plusHours(1));
        assertTrue(continuation.get().isEmpty());
        verify(publisher, times(1)).publishDaily(anyLong(), eq("电影"));
    }

    @Test void tiebaDoesNotAdvanceAfterUnconfirmedResponse() {
        startTiebaBatch("UNKNOWN");
        tick(service, start.plusHours(1));
        tick(service, start.plusHours(2));
        verify(publisher, times(2)).publishDaily(anyLong(), eq("电影"));
        assertTrue(continuation.get().isEmpty());
    }

    @Test void tiebaRechecksTheEnabledScheduleBetweenPosts() {
        startTiebaBatch("POSTED");
        target.setAutoPostEnabled(false);
        tick(service, start.plusHours(1));
        verify(publisher, times(1)).publishDaily(anyLong(), eq("电影"));
        assertTrue(continuation.get().isEmpty());
    }

    @Test void tiebaDoesNotInferBatchFromManualReceiptsOrResumeWithAnInvalidReceipt() {
        startTiebaBatch("POSTED");
        when(logs.getById(10L)).thenReturn(log("UNKNOWN"));
        tick(service, start.plusHours(1));
        tick(service, start.plusHours(2));
        verify(publisher, times(1)).publishDaily(anyLong(), eq("电影"));
        assertTrue(continuation.get().isEmpty());
    }

    @Test void activeLegacyChannelBlocksAutomaticAndBatchSelectionButNotOtherPlatforms() {
        target.setAutoPostEnabled(true);
        target.setPlatform("QQ_CHANNEL");
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target));
        when(jdbc.queryForObject(contains("qq.channel.auto_post.enabled"), eq(Integer.class))).thenReturn(0, 0, 1);
        service.runDueTargets();
        assertEquals(1, service.publishNext(List.<Long>of(), true).get("skipped"));
        verify(targets, never()).updateById(any(SocialPublishTarget.class));
        verifyNoInteractions(logs, publisher);
        assertTrue(service.legacyQqPaused());
    }
}
