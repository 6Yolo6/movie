package com.gying.movie.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AutomationCenterServiceTest {
    final IResourceHubTaskService tasks = mock(IResourceHubTaskService.class);
    final IResourceDiscoveryResultService discoveries = mock(IResourceDiscoveryResultService.class);
    final IResourceLinkService links = mock(IResourceLinkService.class);
    final IQqBotSearchLogService searches = mock(IQqBotSearchLogService.class);
    final IQqChannelPostLogService channels = mock(IQqChannelPostLogService.class);
    final ISocialPostLogService social = mock(ISocialPostLogService.class);
    final ISocialPublishTargetService targets = mock(ISocialPublishTargetService.class);
    final AutomationCenterService center = new AutomationCenterService(tasks, discoveries, links, searches, channels, social, targets, mock(IMovieMetadataService.class));

    @Test void destinationFailureExposesOnlyTheKnownCode() {
        var failed = new ResourceDiscoveryResult();
        failed.setId(17L);
        failed.setStatus("FAILED");
        failed.setFailureReason("quark-auto-save run failed: GYING_QQ_TRANSFER_ERROR code=QUARK_FILE_PLAN_DESTINATION private");
        when(discoveries.list(any(QueryWrapper.class))).thenReturn(List.of(failed));
        var rows = center.events(1, "RESOURCE_DISCOVERY", null);
        assertThat(rows.get(0)).containsEntry("failureCode", "QUARK_FILE_PLAN_DESTINATION");
        assertThat(rows.toString()).doesNotContain("private", "GYING_QQ_TRANSFER_ERROR");
        failed.setStatus("SAVED");
        assertThat(center.events(1, "RESOURCE_DISCOVERY", null).get(0).get("failureCode")).isNull();
    }

    @Test void groupsMissingAndBlankStatusesAndKeepsLinkStatusSeparate() {
        when(links.listMaps(any(QueryWrapper.class))).thenReturn(List.of(Map.of("cnt", 2L), Map.of("status", " ", "cnt", 3),
                Map.of("status", "unknown", "cnt", 1), Map.of("status", "normal", "cnt", 4)));
        ResourceLink link = new ResourceLink();
        link.setId(1L);
        link.setStatus("ENABLED");
        link.setLinkStatus("normal");
        link.setUrl("https://example.org/s/item?pwd=hidden#hidden");
        link.setCode("hidden");
        when(links.list(any(QueryWrapper.class))).thenReturn(List.of(link));
        var result = center.overview(500, "RESOURCE_LINK", null);
        assertThat(result).containsEntry("limit", 100);
        assertThat(((Map<?,?>) result.get("statuses")).get("RESOURCE_LINK")).isEqualTo(Map.of("UNKNOWN", 6L, "NORMAL", 4L));
        assertThat(((Map<?,?>) result.get("domains")).get("RESOURCE_LINK")).isEqualTo(10L);
        assertThat(result.toString()).contains("https://example.org/s/item", "status=NORMAL").doesNotContain("hidden");
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(links).listMaps(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("link_status");
    }

    @Test void onlyProjectedFieldsAreReadForEventsAndDetail() {
        center.events(100, null, null);
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(tasks).list(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("last_error", "task_type").doesNotContain("payload");
        verify(searches).list(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("keyword").doesNotContain("user_key", "reply_preview");
        verify(discoveries).list(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("share_url").doesNotContain("code", "original_url");
        assertThrows(IllegalArgumentException.class, () -> center.detail("RESOURCE_LINK", 5L));
        verify(links).getOne(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("link_status", "validated_at").doesNotContain("code", "uploader_id");
        assertThat(query.getValue().getSqlSegment()).contains("deleted_at IS NULL", "id =");
        assertThat(query.getValue().getParamNameValuePairs().values()).contains(5L);
    }

    @Test void filtersBeforeLimitAndSkipsOtherDomains() {
        center.events(0, " qq_bot_search ", " unknown ");
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(searches).list(query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("status", "LIMIT 1", "created_at");
        assertThat(query.getValue().getParamNameValuePairs().values()).contains("UNKNOWN");
        verifyNoInteractions(tasks, discoveries, links, channels, social, targets);
        assertThrows(IllegalArgumentException.class, () -> center.events(1, "invalid", null));
    }

    @Test void detailIncludesOldAnchorAndDirectRelationsWithoutMatchingCollidingIds() {
        var anchor = new ResourceDiscoveryResult();
        anchor.setId(7L);
        anchor.setTaskId(12L);
        anchor.setResourceLinkId(23L);
        anchor.setMovieId("movie-a");
        anchor.setUpdatedAt(LocalDateTime.of(2020,1,1,0,0));
        when(discoveries.getOne(any(QueryWrapper.class))).thenReturn(anchor);
        ResourceHubTask parent = new ResourceHubTask();
        parent.setId(12L);
        parent.setUpdatedAt(anchor.getUpdatedAt().minusDays(1));
        when(tasks.list(any(QueryWrapper.class))).thenReturn(List.of(parent));
        var post = post(7L, "PUBLISHING", null);
        post.setResourceLinkId(23L);
        post.setUpdatedAt(anchor.getUpdatedAt().plusDays(1));
        when(social.list(any(QueryWrapper.class))).thenReturn(List.of(post));
        var detail = center.detail("resource_discovery", 7L);
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(tasks).list(query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("id =").doesNotContain("movie_id =");
        verify(social).list(query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("resource_link_id =").doesNotContain("movie_id =");
        assertThat(detail.get("timeline").toString()).containsSubsequence("RESOURCE_HUB_TASK", "RESOURCE_DISCOVERY", "SOCIAL_POST");
        assertThat(detail).containsEntry("retryEligible", false);
    }

    @Test void unlinkedEventDoesNotReadUnrelatedHistoryOrExposeRawReplies() {
        var log = new QqBotSearchLog();
        log.setId(9L);
        log.setMovieId(" ");
        log.setFailureReason("untrusted detail");
        log.setReplyPreview("untrusted reply");
        when(searches.getOne(any(QueryWrapper.class))).thenReturn(log);
        var detail = center.detail("QQ_BOT_SEARCH", 9L);
        assertThat((List<?>) detail.get("timeline")).hasSize(1);
        assertThat(detail.toString()).contains("UNKNOWN").doesNotContain("untrusted");
        verifyNoInteractions(tasks, discoveries, links, channels, social, targets);
        assertThrows(IllegalArgumentException.class, () -> center.detail("SOCIAL_POST", 77L));
    }

    @Test void retryRequiresSafeStateAndEnabledTargetAndNeverResetsUnknownOrCleanup() {
        var target = new SocialPublishTarget();
        target.setId(5L);
        target.setEnabled(true);
        when(targets.list(any(QueryWrapper.class))).thenReturn(List.of(target));
        var disabled = post(9L, "PENDING", null);
        disabled.setTargetId(6L);
        when(social.list(any(QueryWrapper.class))).thenReturn(List.of(post(1L, "PREPARE_FAILED", "network detail"),
                post(2L, "PENDING", null), post(3L, "UNKNOWN", null), post(4L, "PUBLISHING", null),
                post(5L, "FAILED", null), post(6L, "PREPARE_FAILED", "CLEANUP_UNCONFIRMED"),
                post(7L, "PENDING", "RESULT_UNCERTAIN"), post(8L, null, null), disabled));
        var events = center.events(100, "SOCIAL_POST", null);
        assertThat(events).filteredOn(row -> Boolean.TRUE.equals(row.get("retryEligible")))
                .extracting(row -> row.get("recordId")).containsExactlyInAnyOrder(1L, 2L);
        assertThat(events.toString()).contains("IN_FLIGHT", "CLEANUP_REQUIRES_VERIFICATION",
                "UNKNOWN_REQUIRES_REVIEW", "TARGET_UNAVAILABLE").doesNotContain("network detail");
        verify(targets).list(any(QueryWrapper.class));
    }

    @Test void closedTiebaEventsDoNotReopenOrExposeTheOldFailure() {
        var reviewed = post(2L, "FAILED", "[TIEBA_NOT_POSTED] 已人工核实未发出，不再重试。原记录时间 "
                + "2026-12-30 20:49:03 unconfirmed private detail");
        reviewed.setPlatform("TIEBA");
        var discarded = post(1L, "FAILED", "[TIEBA_NOT_POSTED] 管理员放弃未提交的草稿，不再重试。原记录时间 "
                + "2027-01-01 10:01:02 Failed before publication: private detail");
        discarded.setPlatform("TIEBA");
        when(social.list(any(QueryWrapper.class))).thenReturn(List.of(reviewed, discarded));
        when(social.getOne(any(QueryWrapper.class))).thenReturn(reviewed);
        var events = center.events(2, "SOCIAL_POST", "FAILED");
        assertThat(events).allSatisfy(row -> assertThat(row).containsEntry("status", "FAILED")
                .containsEntry("failureCode", null).containsEntry("retryEligible", false));
        assertThat(events).extracting(row -> row.get("retryBlockedReason"))
                .containsExactly("TIEBA_NOT_POSTED", "TIEBA_DRAFT_DISCARDED");
        var detail = center.detail("SOCIAL_POST", 2L);
        assertThat(detail).containsEntry("retryBlockedReason", "TIEBA_NOT_POSTED").containsEntry("retryEligible", false);
        assertThat(detail.toString()).doesNotContain("private detail", "OUTCOME_UNKNOWN");

        reviewed.setExternalUrl("");
        assertThat(center.events(1, "SOCIAL_POST", "FAILED").get(0))
                .containsEntry("failureCode", "OUTCOME_UNKNOWN").containsEntry("retryBlockedReason", "UNKNOWN_REQUIRES_REVIEW");
        verifyNoInteractions(targets);
    }

    @Test void fallbackNotesOnSuccessfulSearchAreNotFailuresButCleanupWarningsRemain() {
        var success = new QqBotSearchLog();
        success.setId(4L);
        success.setStatus("SUCCEEDED");
        success.setFailureReason("fallback diagnostic");
        when(searches.list(any(QueryWrapper.class))).thenReturn(List.of(success));
        assertThat(center.events(1, "QQ_BOT_SEARCH", null).get(0))
                .containsEntry("failureCode", null).containsEntry("retryEligible", false);
        success.setFailureReason("CLEANUP_UNCONFIRMED");
        assertThat(center.events(1, "QQ_BOT_SEARCH", null).get(0))
                .containsEntry("failureCode", "CLEANUP_UNCONFIRMED");
    }

    @Test void exhaustedOrUncertainTasksNeverAllowRetry() {
        var task = new ResourceHubTask();
        task.setId(1L);
        task.setStatus("FAILED");
        task.setAttempts(3);
        task.setMaxAttempts(3);
        when(tasks.list(any(QueryWrapper.class))).thenReturn(List.of(task));
        assertThat(center.events(1, "RESOURCE_HUB_TASK", null).get(0)).containsEntry("retryEligible", false);
        task.setAttempts(1);
        task.setLastError("CLEANUP_UNCONFIRMED");
        assertThat(center.events(1, "RESOURCE_HUB_TASK", null).get(0)).containsEntry("retryEligible", false)
                .containsEntry("retryBlockedReason", "CLEANUP_REQUIRES_VERIFICATION");
    }

    private SocialPostLog post(long id, String status, String error) {
        var log = new SocialPostLog();
        log.setId(id);
        log.setStatus(status);
        log.setErrorMessage(error);
        log.setTargetId(5L);
        return log;
    }
    @Test void reviewNeverInventsHistoricalCandidatesOrLeaksPrivateErrors() {
        var row = new ResourceDiscoveryResult();
        row.setId(401L); row.setProvider("QUARK"); row.setUpdatedAt(LocalDateTime.now()); row.setStatus("FAILED");
        row.setFailureReason("private text; scope=INCOMPLETE");
        when(discoveries.getOne(any(QueryWrapper.class))).thenReturn(row);
        var historical = center.detail("RESOURCE_DISCOVERY", 401L);
        assertThat(historical.toString()).contains("directoryReview", "INCOMPLETE").doesNotContain("private", "candidates");
        var failure = mock(com.gying.movie.client.QuarkAutoSaveClient.DirectoryFailure.class);
        when(failure.getMessage()).thenReturn(row.getFailureReason());
        when(failure.review()).thenReturn(Map.of("visited", 3, "candidates", List.of("S01")));
        DirectoryReview.capture(row.getId(), row.getUpdatedAt(), failure);
        assertThat(center.detail("RESOURCE_DISCOVERY", 401L).toString()).contains("S01", "visited");
        row.setUpdatedAt(row.getUpdatedAt().plusMinutes(1));
        assertThat(center.detail("RESOURCE_DISCOVERY", 401L).toString()).doesNotContain("S01");
        row.setStatus("SAVED");
        assertThat(center.detail("RESOURCE_DISCOVERY", 401L).toString()).doesNotContain("directoryReview");
    }
}
