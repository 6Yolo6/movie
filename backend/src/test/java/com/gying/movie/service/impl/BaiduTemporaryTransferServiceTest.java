package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.BaiduSessionVault;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.*;
import com.gying.movie.service.impl.BaiduTemporaryTransferService.SourceHistory;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class BaiduTemporaryTransferServiceTest {
    ResourceHubProperties properties; BaiduWebClient client; BaiduSessionVault vault;
    IBaiduTransferTaskService tasks; IResourceDiscoveryResultService discoveries; IResourceLinkService links;
    IBaiduTransferRunnerService runner; QqTransferCleanupSettings settings; BaiduTemporaryCleanupService cleanup;
    JdbcTemplate jdbc; TransactionTemplate transactions; BaiduTemporaryTransferService service;
    ResourceDiscoveryResult source; List<BaiduTransferTask> inserted; ObjectMapper mapper = new ObjectMapper();
    @BeforeEach void setup() {
        properties = new ResourceHubProperties(); properties.setEnabled(true); properties.getBaidu().setEnabled(true);
        properties.getBaidu().setVideoEnabled(true);
        client = mock(BaiduWebClient.class); vault = mock(BaiduSessionVault.class); tasks = mock(IBaiduTransferTaskService.class);
        discoveries = mock(IResourceDiscoveryResultService.class); links = mock(IResourceLinkService.class);
        runner = mock(IBaiduTransferRunnerService.class); settings = mock(QqTransferCleanupSettings.class);
        cleanup = mock(BaiduTemporaryCleanupService.class); jdbc = mock(JdbcTemplate.class); transactions = mock(TransactionTemplate.class);
        when(client.isConfigured()).thenReturn(true);
        when(transactions.execute(any())).thenAnswer(i -> ((TransactionCallback<?>) i.getArgument(0)).doInTransaction(mock(TransactionStatus.class)));
        when(jdbc.queryForList(anyString(), eq(String.class), eq("movie1"))).thenReturn(List.of("movie1"));
        when(settings.baiduTarget(anyLong())).thenAnswer(i -> "/GYing QQ Temp/baidu-" + i.getArgument(0));
        when(settings.delayMinutes()).thenReturn(1);
        inserted = new ArrayList<>();
        when(tasks.save(any())).thenAnswer(i -> {
            BaiduTransferTask task = i.getArgument(0); assertEquals("INITIALIZING", task.getStatus()); assertNull(task.getRequestPayload());
            task.setId(100L + inserted.size()); inserted.add(task); return true;
        });
        when(discoveries.save(any())).thenAnswer(i -> { ResourceDiscoveryResult clone = i.getArgument(0); clone.setId(200L + inserted.size()); return true; });
        when(tasks.update(any(Wrapper.class))).thenReturn(true);
        source = new ResourceDiscoveryResult(); source.setId(1L); source.setMovieId("movie1"); source.setProvider("BAIDU");
        source.setTitle("测试影片"); source.setOriginalUrl("https://pan.baidu.com/s/1SourceCase"); source.setCode("abcd"); source.setStatus("DISCOVERED");
        when(discoveries.getById(1L)).thenReturn(source);
        service = new BaiduTemporaryTransferService(properties, client, vault, tasks, discoveries, links, runner, settings, cleanup, jdbc, transactions, mapper);
    }
    @Test void temporaryInsertAndExactMarkerCompleteBeforeAnyRunnerOrCloudCall() {
        BaiduTransferTask task = service.findOrCreate(source, "web:1");
        assertTrue(BaiduTemporaryScope.isTemporary(task)); assertEquals("PENDING", task.getStatus()); assertNotNull(task.getDiscoveryResultId());
        assertEquals(1, BaiduTemporaryScope.retentionMinutes(task));
        assertEquals("/GYing QQ Temp/baidu-100", BaiduTemporaryScope.requireTarget(task, settings.baiduTarget(task.getId())));
        verify(tasks).update(any(Wrapper.class));
        verifyNoInteractions(runner); verify(client, never()).planTransfer(anyString(), any(), anyString(), anyBoolean(), anyBoolean());
        var clone = ArgumentCaptor.forClass(ResourceDiscoveryResult.class); verify(discoveries).save(clone.capture());
        assertEquals("QQ_BOT", clone.getValue().getSource()); assertEquals("BAIDU_TEMP:" + task.getScopeKey(), clone.getValue().getSourceRef());
        assertNull(source.getShareUrl()); assertNull(source.getResourceLinkId()); assertEquals("DISCOVERED", source.getStatus());
    }
    @Test void repeatedSelectionAndRestartReuseTheUncleanedScopeWithoutTouchingPermanentTasks() {
        when(settings.delayMinutes()).thenReturn(10);
        BaiduTransferTask first = service.findOrCreate(source, "qq:user1");
        when(settings.delayMinutes()).thenReturn(1);
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(first);
        assertSame(first, service.findOrCreate(source, "qq:user1"));
        assertEquals(10, BaiduTemporaryScope.retentionMinutes(first));
        assertEquals(1, inserted.size());
        var query = ArgumentCaptor.forClass(QueryWrapper.class); verify(tasks, times(2)).getOne(query.capture(), eq(false));
        assertTrue(query.getValue().getSqlSegment().contains("search_request_hash"));
        assertTrue(query.getValue().getSqlSegment().contains("FOR UPDATE"));
        verify(cleanup).isCleaned(first.getId());
    }
    @Test void onlyConfirmedCleanupAllowsANewScopeForTheSameSelection() {
        BaiduTransferTask first = service.findOrCreate(source, "web:1");
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(first); when(cleanup.isCleaned(first.getId())).thenReturn(true);
        BaiduTransferTask second = service.findOrCreate(source, "web:1");
        assertNotEquals(first.getScopeKey(), second.getScopeKey()); assertEquals(first.getSearchRequestHash(), second.getSearchRequestHash());
        assertEquals(2, inserted.size());
    }
    @Test void expiredOrUnknownDeletionReusesTheOldTaskAndNeverCreatesAnotherTransfer() {
        BaiduTransferTask existing = service.findOrCreate(source, "web:1");
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(existing);
        when(cleanup.isExpired(existing.getId())).thenReturn(true); when(cleanup.isCleaned(existing.getId())).thenReturn(false);
        var result = service.select(1L, "web:1");
        assertEquals("EXPIRED", result.status()); assertNull(result.resource()); assertEquals(1, inserted.size());
        verifyNoInteractions(runner);
    }
    @Test void disabledOrUnconfiguredBaiduDoesNotAllocateOrSend() {
        properties.getBaidu().setEnabled(false);
        assertEquals("BAIDU_NOT_READY", service.select(1L, "web:1").status());
        properties.getBaidu().setEnabled(true); when(client.isConfigured()).thenReturn(false);
        assertEquals("BAIDU_NOT_READY", service.select(1L, "web:1").status());
        verifyNoInteractions(jdbc, transactions, tasks, discoveries, runner);
    }
    @Test void temporarySelectionDoesNotDependOnPermanentFileCollectionSwitches() {
        properties.getBaidu().setVideoEnabled(false); properties.getBaidu().setTorrentEnabled(false);
        when(tasks.getById(100L)).thenAnswer(i -> inserted.get(0));
        assertEquals("PENDING", service.select(1L, "qq:user1").status());
        verify(runner).submitOne(100L); assertEquals(1, inserted.size());
        assertFalse(properties.getBaidu().isVideoEnabled()); assertFalse(properties.getBaidu().isTorrentEnabled());
    }

    @Test void gyingFormattingIsCanonicalizedOnlyInTheTemporaryClone() {
        source.setSource("GYING"); source.setOriginalUrl("https://pan.baidu.com/s/1SourceCase?pwd=a1B2#"); source.setCode("提取码：");
        BaiduTransferTask task = service.findOrCreate(source, "qq:user1");
        assertEquals("https://pan.baidu.com/s/1SourceCase?pwd=a1B2", task.getOriginalUrl());
        var clone = ArgumentCaptor.forClass(ResourceDiscoveryResult.class); verify(discoveries).save(clone.capture());
        assertEquals(task.getOriginalUrl(), clone.getValue().getOriginalUrl()); assertEquals("a1B2", clone.getValue().getCode());
        assertEquals("https://pan.baidu.com/s/1SourceCase?pwd=a1B2#", source.getOriginalUrl()); assertEquals("提取码：", source.getCode());
    }

    private BaiduTransferTask historyRow(long id, String url, LocalDateTime updated, boolean shared) {
        var row = new BaiduTransferTask();
        row.setId(id); row.setMovieId(source.getMovieId()); row.setScopeKey("QQ_BOT:" + UUID.randomUUID());
        row.setOriginalUrlHash(ResourceHubHashUtils.sha256(url)); row.setUpdatedAt(updated);
        row.setStatus(shared ? "SUCCEEDED" : "ACTION_REQUIRED"); row.setPhase(shared ? "SHARED" : "NEW");
        if (shared) row.setShareConfirmedAt(updated);
        else row.setLastError("BAIDU_API_NEG_21_SOURCE_DIRECTORY");
        return row;
    }

    @Test void historyUsesLatestTemporaryTaskPerMovieAndShareIncludingTheExtractionCode() {
        LocalDateTime time = LocalDateTime.now().minusMinutes(10);
        String first = BaiduTemporaryTransferService.canonicalSource(source);
        source.setCode("zzZZ");
        String otherCode = BaiduTemporaryTransferService.canonicalSource(source);
        String inconclusive = "https://pan.baidu.com/s/1Another";
        var newerFailure = historyRow(2, first, time, false);
        var laterSuccess = historyRow(3, otherCode, time, true);
        var newerUnknown = historyRow(5, inconclusive, time, false);
        newerUnknown.setLastError("BAIDU_API_NEG_21_SOURCE_VERIFICATION");
        var permanent = historyRow(6, first, time, true);
        permanent.setScopeKey(BaiduTemporaryScope.PERMANENT);
        var otherMovie = historyRow(7, first, time, true);
        otherMovie.setMovieId("other");
        when(tasks.list(any(QueryWrapper.class))).thenReturn(List.of(
                historyRow(1, first, time, true), newerFailure, laterSuccess, historyRow(4, otherCode, time.minusMinutes(1), false),
                newerUnknown, historyRow(8, inconclusive, time.minusMinutes(1), true), permanent, otherMovie,
                historyRow(9, "https://pan.baidu.com/s/1Unrelated", time, true)));

        var history = service.recentSourceHistory("movie1", Set.of(first, otherCode, inconclusive));

        assertEquals(Map.of(first, SourceHistory.DIRECTORY_REJECTED, otherCode, SourceHistory.RECENTLY_SHARED), history);
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(tasks).list(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("original_url_hash"));
        assertFalse(query.getValue().getSqlSelect().contains("payload"));
        assertFalse(query.getValue().getSqlSelect().contains("cleanup_evidence"));
        verifyNoInteractions(runner, client);
    }

    @Test void sourceHistoryHonorsBothTimeWindowsAndRequiresConfirmedShares() {
        LocalDateTime now = LocalDateTime.now();
        String base = "https://pan.baidu.com/s/1";
        var noConfirmation = historyRow(1, base + "A", now, true);
        noConfirmation.setShareConfirmedAt(null);
        var afterSubmission = historyRow(2, base + "B", now, false);
        afterSubmission.setPhase("SHARE_SUBMITTING");
        var prepared = historyRow(3, base + "C", now.minusMinutes(119), false);
        prepared.setStatus("FAILED"); prepared.setPhase("PREPARED");
        when(tasks.list(any(QueryWrapper.class))).thenReturn(List.of(noConfirmation, afterSubmission, prepared,
                historyRow(4, base + "D", now.minusHours(2), false),
                historyRow(5, base + "E", now.minusHours(24), true),
                historyRow(6, base + "F", now.minusHours(24).plusMinutes(1), true)));

        var history = service.recentSourceHistory("movie1", Set.of(base + "A", base + "B", base + "C", base + "D", base + "E", base + "F"));

        assertEquals(Map.of(base + "C", SourceHistory.DIRECTORY_REJECTED, base + "F", SourceHistory.RECENTLY_SHARED), history);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NEW", "PREPARED"})
    void repeatedSelectionDoesNotResubmitTheSameDirectoryDuringCooldown(String phase) {
        var task = service.findOrCreate(source, "qq:user1");
        task.setPhase(phase); task.setStatus("ACTION_REQUIRED"); task.setAttempts(1);
        task.setLastError("BAIDU_API_NEG_21_SOURCE_DIRECTORY");
        task.setUpdatedAt(LocalDateTime.now().minusMinutes(119));
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);

        var result = service.select(1L, "qq:user1");

        assertEquals("BAIDU_API_NEG_21_SOURCE_DIRECTORY", result.status());
        assertEquals(task.getId(), result.taskId());
        assertEquals(1, inserted.size());
        verifyNoInteractions(runner);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "NEW,120,1,BAIDU_API_NEG_21_SOURCE_DIRECTORY",
            "PREPARED,1,1,BAIDU_API_NEG_21_SOURCE_VERIFICATION",
            "TRANSFER_SUBMITTING,1,3,BAIDU_API_NEG_21_SOURCE_DIRECTORY",
            "SHARE_SUBMITTING,1,3,BAIDU_API_NEG_21_SOURCE_DIRECTORY"})
    void cooldownDoesNotInterfereWithLaterRetryOrReconciliation(String phase, int minutes, int attempts, String diagnostic) {
        var task = service.findOrCreate(source, "qq:user1");
        task.setPhase(phase); task.setStatus("ACTION_REQUIRED"); task.setAttempts(attempts);
        task.setLastError(diagnostic); task.setUpdatedAt(LocalDateTime.now().minusMinutes(minutes));
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(tasks.getById(task.getId())).thenReturn(task);

        var result = service.select(1L, "qq:user1");

        if (phase.endsWith("SUBMITTING")) assertEquals("BAIDU_SHARE_UNCONFIRMED", result.status());
        verify(runner).submitOne(task.getId());
    }

    @Test void expiredDirectoryCooldownDoesNotResetAttemptLimit() {
        var task = service.findOrCreate(source, "qq:user1");
        task.setPhase("NEW"); task.setStatus("FAILED"); task.setAttempts(3);
        task.setLastError("BAIDU_API_NEG_21_SOURCE_DIRECTORY"); task.setUpdatedAt(LocalDateTime.now().minusHours(3));
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);

        assertEquals("BAIDU_DIRECTORY_ATTEMPT_LIMIT", service.select(1L, "qq:user1").status());
        verifyNoInteractions(runner);
    }

    @Test void invalidSourceFormattingIsNotReportedAsAnAccountOrWorkflowFailure() {
        source.setSource("GYING"); source.setOriginalUrl("https://pan.baidu.com/s/1SourceCase?pwd=bad#"); source.setCode("提取码：");
        assertEquals("SOURCE_FORMAT_INVALID", service.select(1L, "qq:user1").status());
        verifyNoInteractions(jdbc, transactions, tasks, runner);
    }

    @Test void taskCreationStorageFailureHasADistinctStatusAndDoesNotSendToBaidu() {
        doThrow(new RuntimeException("fixture storage failure")).when(transactions).execute(any());
        assertEquals("TEMPORARY_TASK_FAILED", service.select(1L, "qq:user1").status());
        verifyNoInteractions(tasks, runner);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "HTTP_REJECTED,HTTP_REJECTED",
            "NETWORK_UNAVAILABLE,NETWORK_UNAVAILABLE",
            "BAIDU_STATE_OR_STORAGE_FAILURE,BAIDU_STATE_OR_STORAGE_FAILURE",
            "SOURCE_INVALID,INVALID_RESOURCE",
            "BAIDU_HTTP_400_ACCOUNT_INFO_ERRNO_2,BAIDU_HTTP_400_ACCOUNT_INFO_ERRNO_2",
            "BAIDU_HTTP_502_SOURCE_DIRECTORY_ERRNO_NEG_6,BAIDU_HTTP_502_SOURCE_DIRECTORY_ERRNO_NEG_6",
            "BAIDU_API_13_OWN_SHARE_RECORD,BAIDU_API_13_OWN_SHARE_RECORD"
    })
    void selectionReturnsOnlyRecognizedFailureReasons(String lastError, String expectedStatus) {
        when(tasks.getById(100L)).thenAnswer(i -> inserted.get(0));
        doAnswer(i -> {
            BaiduTransferTask task = inserted.get(0);
            task.setStatus("FAILED");
            task.setPhase("NEW");
            task.setLastError(lastError);
            return null;
        }).when(runner).submitOne(100L);

        var result = service.select(1L, "qq:user1");

        assertEquals(expectedStatus, result.status());
        assertNull(result.resource());
        assertEquals(100L, result.taskId());
        verify(runner, times(1)).submitOne(100L);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UNRECOGNIZED_INTERNAL_DETAIL",
            "BAIDU_HTTP_400_OTHER_ERRNO_2",
            "BAIDU_HTTP_999_ACCOUNT_INFO_ERRNO_2",
            "BAIDU_HTTP_400_ACCOUNT_INFO_ERRNO_2147483648",
            "BAIDU_API_NEG_2147483649_ACCOUNT_INFO",
            "BAIDU_HTTP_400_ACCOUNT_INFO_ERRNO_NEG_0"
    })
    void unknownFailedTaskDiagnosticStaysGeneric(String lastError) {
        when(tasks.getById(100L)).thenAnswer(i -> inserted.get(0));
        doAnswer(i -> {
            BaiduTransferTask task = inserted.get(0);
            task.setStatus("FAILED");
            task.setLastError(lastError);
            return null;
        }).when(runner).submitOne(100L);

        var result = service.select(1L, "qq:user1");

        assertEquals("FAILED", result.status());
        assertNull(result.resource());
        assertEquals(100L, result.taskId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CHALLENGE_REQUIRED", "SOURCE_NO_ALLOWED_FILES"})
    void selectionPreservesTheUpstreamActionRequiredReason(String code) {
        when(tasks.getById(100L)).thenAnswer(i -> inserted.get(0));
        doAnswer(i -> { inserted.get(0).setStatus("ACTION_REQUIRED"); inserted.get(0).setLastError(code); return null; })
                .when(runner).submitOne(100L);
        assertEquals(code, service.select(1L, "qq:user1").status());
        verify(runner, times(1)).submitOne(100L);
    }

    @Test void aTemporaryCloneIsNotAcceptedAsANewSourceSelection() {
        source.setSourceRef("BAIDU_TEMP:corrupt");
        assertEquals("INVALID_RESOURCE", service.select(1L, "web:1").status());
        verifyNoInteractions(jdbc, transactions, tasks, runner);
    }
    @Test void normalOrTrustedLibraryStatusCannotBypassTheVideoShareValidator() {
        ResourceLink link = new ResourceLink(); link.setProvider("BAIDU"); link.setType("DISK"); link.setStatus("ACTIVE");
        link.setLinkStatus("NORMAL"); link.setSource("GYING_PUBLISHED"); link.setUrl("https://pan.baidu.com/s/1Own");
        when(client.validateOwnVideoShare(link.getUrl())).thenReturn(false);
        assertFalse(service.validateOwnedResource(link)); verify(client).validateOwnVideoShare(link.getUrl());
        verifyNoInteractions(tasks);
    }
    @Test void persistedMetadataOnlyPlanCannotBeReturnedAsVideo() throws Exception {
        ResourceLink link = new ResourceLink(); link.setProvider("BAIDU"); link.setType("DISK"); link.setUrl("https://pan.baidu.com/s/1Own");
        when(client.validateOwnVideoShare(link.getUrl())).thenReturn(true); when(vault.metadata()).thenReturn(new BaiduSessionVault.Metadata(true, "100", "fixture", 1));
        BaiduTransferTask task = new BaiduTransferTask(); task.setAccountUid("100"); task.setSavedPath("/archive");
        task.setResponsePayload(mapper.writeValueAsString(new BaiduWebClient.TransferPlan(link.getUrl(), null, "/archive", "1", "200", List.of("10"),
                List.of(new BaiduWebClient.ExpectedFile("magnet.txt", 61, false)))));
        when(tasks.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        assertFalse(service.validateOwnedResource(link)); verify(client, never()).verifyDestination(any());
    }
    @Test void automaticCleanupRequiresBothTheSharedSwitchAndPermanentBaiduMode() {
        when(settings.enabled()).thenReturn(true); when(settings.baiduPermanentDeleteEnabled()).thenReturn(true);
        assertTrue(service.automaticCleanupEnabled());
        when(settings.enabled()).thenReturn(false); assertFalse(service.automaticCleanupEnabled());
        when(settings.enabled()).thenReturn(true); when(settings.baiduPermanentDeleteEnabled()).thenReturn(false);
        assertFalse(service.automaticCleanupEnabled());
    }
}
