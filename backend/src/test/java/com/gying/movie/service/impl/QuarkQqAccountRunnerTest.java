package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.utils.QqTransferMarker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class QuarkQqAccountRunnerTest {
    private static final String PRIMARY = "a".repeat(64);
    private static final String BACKUP = "b".repeat(64);
    private static final Map<String, String> FILE_PLAN = Map.of("0", "c".repeat(64) + ":101");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String COMPLETE_OUTPUT = "data: GYING_QQ_TRANSFER_COMPLETE account_bound=true\n\ndata: [DONE]\n\n";

    @Test
    void remediationModeDoesNotFallBackToTheSecondAccount() {
        var f = new Fixture(); var settings = mock(com.gying.movie.service.ISysConfigService.class);
        when(settings.getConfigValue("qq.bot.quark_backup_enabled", "true")).thenReturn("false");
        f.service.configureQqFilePolicy(settings, new com.gying.movie.config.QqBotProperties());
        org.mockito.Mockito.doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("expired"))
                .when(f.client).verifyAccount(PRIMARY);
        var result = f.service.submitOne(f.task.getId());
        assertEquals(1, result.getFailed());
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    @Test
    void remediationModePreservesButDoesNotResumeAnExistingSecondAccountTask() throws Exception {
        var f = new Fixture(); f.restore(BACKUP, "TRANSFER_COMPLETE", "SUBMITTED");
        var settings = mock(com.gying.movie.service.ISysConfigService.class);
        when(settings.getConfigValue("qq.bot.quark_backup_enabled", "true")).thenReturn("false");
        f.service.configureQqFilePolicy(settings, new com.gying.movie.config.QqBotProperties());
        String payload = f.task.getRequestPayload(); String path = f.task.getSavedPath();
        var result = f.service.submitOne(f.task.getId());
        assertEquals(1, result.getSkipped()); assertEquals(payload, f.task.getRequestPayload()); assertEquals(path, f.task.getSavedPath());
        verify(f.shares, never()).ensureShareUrl(any());
        verify(f.client, never()).verifyAccount(any());
        verify(f.client, never()).runTaskNow(any(), any());
    }

    @Test
    void aNewTaskPersistsItsAccountAndStartedStateBeforeTheOnlyRemoteWrite() {
        var f = new Fixture();
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenAnswer(call -> {
            assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
            assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
            assertTrue(f.persisted.contains("TRANSFER_STARTED:" + PRIMARY));
            assertEquals(FILE_PLAN, call.<Map<?, ?>>getArgument(0).get("qq_file_plan"));
            assertFalse(f.task.getRequestPayload().contains("qq_file_plan"));
            return COMPLETE_OUTPUT;
        });

        var result = f.run();

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any());
        verify(f.client, never()).addTask(any());
        assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
    }

    @Test
    void noEligibleFilesStopsBeforeAnAccountIsBoundOrATransferStarted() {
        var f = new Fixture();
        when(f.client.buildQqFilePlan(f.task.getOriginalUrl(), true)).thenReturn(Map.of());

        assertFailed(f.run());

        assertEquals("QUARK_FILE_PLAN_FILTERED", f.task.getLastError());
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
        verifyNoInteractions(f.shares);
    }

    @Test
    void retriesRefreshTheKeywordPolicyAndKeepFilePlansOutOfPersistentCheckpoints() throws Exception {
        var f = new Fixture();
        f.restore(PRIMARY, "TRANSFER_STARTED", "FAILED");
        var oldPayload = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(f.task.getRequestPayload());
        oldPayload.putObject("qq_file_plan").put("0", "old");
        f.task.setRequestPayload(oldPayload.toString());
        var settings = mock(ISysConfigService.class);
        var bot = new QqBotProperties();
        bot.setBlockedKeywords("default");
        f.service.configureQqFilePolicy(settings, bot);
        when(settings.getConfigValue("qq.bot.blocked_keywords", "default")).thenReturn("first", "second");
        var first = mock(QuarkAutoSaveClient.class);
        var second = mock(QuarkAutoSaveClient.class);
        when(f.client.forQqTransfer("first")).thenReturn(first);
        when(f.client.forQqTransfer("second")).thenReturn(second);
        Map<String, String> replacement = Map.of("0", "c".repeat(64) + ":001");
        when(first.buildQqFilePlan(f.task.getOriginalUrl(), true)).thenReturn(FILE_PLAN);
        when(second.buildQqFilePlan(f.task.getOriginalUrl(), true)).thenReturn(replacement);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(
                "data: GYING_QQ_TRANSFER_ERROR code=QUARK_FILE_PLAN_CHANGED\n\ndata: [DONE]\n\n", COMPLETE_OUTPUT);

        assertFailed(f.run());
        assertFalse(f.task.getRequestPayload().contains("qq_file_plan"));
        assertEquals(1, f.run().getSubmitted());
        assertFalse(f.task.getRequestPayload().contains("qq_file_plan"));
        ArgumentCaptor<Map> calls = ArgumentCaptor.forClass(Map.class);
        verify(f.client, times(2)).runTaskNow(calls.capture(), eq(PRIMARY));
        assertEquals(FILE_PLAN, calls.getAllValues().get(0).get("qq_file_plan"));
        assertEquals(replacement, calls.getAllValues().get(1).get("qq_file_plan"));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    @Test
    void moviePlansRespectTheResolvedFragmentAndRecursionFlag() {
        var f = new Fixture();
        MovieMetadata movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
        movie.setId(f.task.getMovieId());
        movie.setTitleCn("Feature");
        movie.setCategory("mv");
        movie.setYear(2026);
        movie.setSeason(1);
        f.discovery.setTitle("Feature (2026)");
        when(f.movies.getById(movie.getId())).thenReturn(movie);
        var source = mock(QuarkAutoSaveClient.class);
        when(f.client.forQqTransfer(anyString())).thenReturn(source);
        String selected = f.task.getOriginalUrl() + "#/list/share/feature";
        when(source.resolveMovieShareUrl(f.task.getOriginalUrl(), "Feature", null, null, 2026, f.discovery.getTitle(), movie.getTmdbId()))
                .thenReturn(new QuarkAutoSaveClient.MovieShareSelection(selected, false));
        var plan = Map.of("feature", "d".repeat(64) + ":10");
        when(source.buildQqFilePlan(selected, false)).thenReturn(plan);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenAnswer(call -> {
            Map<?, ?> payload = call.getArgument(0);
            assertEquals(selected, payload.get("shareurl"));
            assertEquals(plan, payload.get("qq_file_plan"));
            return COMPLETE_OUTPUT;
        });

        var result = f.run();
        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
    }

    @Test
    void aFailedOwnerCheckpointCannotVerifyAccountsOrRunTheTransfer() {
        var f = new Fixture();
        when(f.tasks.updateById(any(QuarkTransferTask.class))).thenReturn(false);

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("NOT_PERSISTED"));
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).runTaskNow(any());
        verify(f.client, never()).runTaskNow(any(), anyString());
        verifyNoInteractions(f.shares);
    }

    @Test
    void aFailedStartedCheckpointCannotPerformAnyRemoteWriteAfterSuccessfulVerification() {
        var f = new Fixture();
        when(f.tasks.updateById(any(QuarkTransferTask.class))).thenAnswer(call -> {
            String state = QqTransferMarker.quarkExecutionState(((QuarkTransferTask) call.getArgument(0)).getRequestPayload());
            return !"TRANSFER_STARTED".equals(state);
        });

        var result = f.run();

        assertFailed(result);
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
        verifyNoInteractions(f.shares);
    }

    @Test
    void onlyAnExplicitPrimaryAuthenticationFailureSwitchesOnceToTheVerifiedBackup() {
        var f = new Fixture();
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(BACKUP))).thenAnswer(call -> {
            assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
            assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
            assertTrue(f.persisted.contains("VERIFICATION:" + PRIMARY));
            assertTrue(f.persisted.contains("VERIFICATION:" + BACKUP));
            assertTrue(f.persisted.contains("TRANSFER_STARTED:" + BACKUP));
            return COMPLETE_OUTPUT;
        });

        var result = f.run();

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, times(1)).runTaskNow(any(), eq(BACKUP));
        verify(f.client, never()).runTaskNow(any());
        assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.hub, never()).enqueue(any());
    }

    @Test
    void twoExpiredAccountSessionsProduceAClearFailureWithoutATransfer() {
        var f = new Fixture();
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(anyString());

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("PRIMARY_AND_BACKUP_LOGIN_EXPIRED"));
        assertTrue(f.task.getLastError().contains("主账号和备用账号登录均已失效"));
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
        verifyNoInteractions(f.shares);
    }

    @Test
    void aSourceDirectoryRestrictionCannotBeMistakenForAnAccountFailure() {
        var f = new Fixture();
        f.discovery.setTitle("单身即地狱 第四季 4K");
        when(f.client.resolveSeasonShareUrl(anyString(), anyInt(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("read Quark share directory failed: 分享者用户封禁链接查看受限; upstream code 500"));

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("分享者用户封禁链接查看受限"));
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).getConfiguredAccountIds();
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aSourceRestrictionReportedAfterSubmissionNeverSwitchesOrRepeatsTheTransfer() {
        var f = new Fixture();
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn("data: GYING_QQ_TRANSFER_ERROR 分享者用户封禁链接查看受限\n\ndata: [DONE]\n");

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("分享者用户封禁链接查看受限"));
        assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
        verifyNoInteractions(f.shares);
    }

    @Test
    void aNetworkVerificationFailureNeverSwitchesToTheBackup() {
        var f = new Fixture();
        doThrow(new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: account verification request failed (ResourceAccessException)"))
                .when(f.client).verifyAccount(PRIMARY);

        var result = f.run();

        assertFailed(result);
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aPreviouslyStartedTaskKeepsItsOwnerEvenWhenItsSessionLaterExpires() throws Exception {
        var f = new Fixture();
        f.restore(BACKUP, "TRANSFER_STARTED", "FAILED");
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(BACKUP);

        var result = f.run();

        assertFailed(result);
        assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, never()).verifyAccount(PRIMARY);
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aCompletedOrSubmittedTaskOnlyEnsuresItsShareAndNeverTransfersAgain() throws Exception {
        for (String status : List.of("FAILED", "SUBMITTED")) {
            var f = new Fixture();
            f.restore(BACKUP, "TRANSFER_COMPLETE", status);

            var result = f.run();

            assertEquals(1, result.getSubmitted(), result.getErrors().toString());
            assertEquals(0, result.getFailed());
            verify(f.shares, times(1)).ensureShareUrl(f.task);
            verifyNoInteractions(f.client);
            assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        }
    }

    @Test
    void aShareFailureIsNotReportedAsSubmissionSuccessAndItsRetryOnlyCreatesTheShare() {
        var f = new Fixture();
        org.mockito.Mockito.doThrow(new IllegalStateException("share task rejected"))
                .doAnswer(call -> {
                    f.task.setShareUrl("https://pan.quark.cn/s/owned-fixture");
                    f.task.setStatus("SUBMITTED");
                    return f.task.getShareUrl();
                }).when(f.shares).ensureShareUrl(any());

        var failed = f.run();

        assertFailed(failed);
        assertEquals("FAILED", f.task.getStatus());
        assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertTrue(f.task.getLastError().contains("share task rejected"));
        var retried = f.run();
        assertEquals(1, retried.getSubmitted(), retried.getErrors().toString());
        assertEquals(0, retried.getFailed());
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.shares, times(2)).ensureShareUrl(f.task);
    }

    @Test
    void anOwnerlessLegacyTaskWithASavedPathKeepsItsHistoricalPrimaryExecution() throws Exception {
        var f = new Fixture();
        f.restore(null, null, "FAILED");
        when(f.client.runTaskNow(any())).thenAnswer(call -> {
            assertFalse(call.<Map<?, ?>>getArgument(0).containsKey("qq_file_plan"));
            return "data: [DONE]\n\n";
        });

        var result = f.run();

        assertEquals(1, result.getSubmitted(), result.getErrors().toString());
        assertEquals(0, result.getFailed());
        verify(f.client, times(1)).requireAccountReady();
        verify(f.client, never()).forQqTransfer(any());
        verify(f.client, times(1)).runTaskNow(any());
        verify(f.client, never()).getConfiguredAccountIds();
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).runTaskNow(any(), anyString());
        assertEquals(null, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
    }

    @Test
    void aBoundTaskWithAMismatchedTemporaryTargetCannotWriteToEitherAccount() throws Exception {
        var f = new Fixture();
        f.restore(PRIMARY, "VERIFICATION", "FAILED");
        f.task.setSavedPath("/GYing QQ Temp/quark-99");

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("target does not match"));
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void anAccountBoundTransferRequiresTheExactCompletionMarkerFollowedByDone() {
        for (String output : List.of("", "data: [DONE]\n\n",
                "data: prefix GYING_QQ_TRANSFER_COMPLETE account_bound=true\n\ndata: [DONE]\n\n",
                "data: GYING_QQ_TRANSFER_COMPLETE account_bound=false\n\ndata: [DONE]\n\n",
                "data: [DONE]\n\ndata: GYING_QQ_TRANSFER_COMPLETE account_bound=true\n\n",
                "data: GYING_QQ_TRANSFER_COMPLETE account_bound=true\n\n",
                "data: GYING_QQ_TRANSFER_COMPLETE account_bound=true_more\n\ndata: [DONE]\n\n")) {
            var f = new Fixture();
            when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(output);
            var result = f.run();
            assertFailed(result);
            assertTrue(f.task.getLastError().contains("UNCONFIRMED"), output);
            assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
            verify(f.client, never()).verifyAccount(BACKUP);
            verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
            verifyNoInteractions(f.shares);
        }
    }

    @Test
    void aMissingOwnShareUrlCannotBecomeASuccessfulQqResult() {
        var f = new Fixture();
        org.mockito.Mockito.doReturn(null).when(f.shares).ensureShareUrl(any());
        var result = f.run();
        assertFailed(result);
        assertEquals("FAILED", f.task.getStatus());
        assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
    }

    @Test
    void aFailedBackupOwnerCheckpointCannotVerifyOrWriteToTheBackup() {
        var f = new Fixture();
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.tasks.updateById(any(QuarkTransferTask.class))).thenAnswer(call -> {
            QuarkTransferTask task = call.getArgument(0);
            return !BACKUP.equals(QqTransferMarker.quarkAccountId(task.getRequestPayload()));
        });
        var result = f.run();
        assertFailed(result);
        assertTrue(f.task.getLastError().contains("NOT_PERSISTED"));
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aNetworkFailureAfterStartedKeepsTheOwnerAndDoesNotRunTheBackup() {
        var f = new Fixture();
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenThrow(new IllegalStateException("quark-auto-save run task request failed"));
        var result = f.run();
        assertFailed(result);
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
        verifyNoInteractions(f.shares);
    }

    @Test
    void anUnavailableAccountRoutingCapabilityCannotFallBackToLegacyExecution() {
        var f = new Fixture();
        doThrow(new IllegalStateException("QUARK_ACCOUNT_ROUTING_UNAVAILABLE"))
                .when(f.client).requireQqAccountRouting();
        var result = f.run();
        assertFailed(result);
        verify(f.client, never()).getConfiguredAccountIds();
        verify(f.client, never()).verifyAccount(anyString());
        verify(f.client, never()).runTaskNow(any(), anyString());
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aFirstCapabilityFailureDoesNotMakeTheNextAttemptALegacyOwnerlessTransfer() {
        var f = new Fixture();
        doThrow(new IllegalStateException("QUARK_ACCOUNT_ROUTING_UNAVAILABLE")).doNothing()
                .when(f.client).requireQqAccountRouting();

        assertFailed(f.run());
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(null, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals(f.path, f.task.getSavedPath());
        verify(f.client, never()).runTaskNow(any());
        var second = f.run();

        assertEquals(1, second.getSubmitted(), second.getErrors().toString());
        assertEquals(0, second.getFailed());
        verify(f.client, times(2)).requireQqAccountRouting();
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any());
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
    }

    @Test
    void aFirstAccountListFailureDoesNotMakeTheRetryUseLegacyPrimaryExecution() {
        var f = new Fixture();
        when(f.client.getConfiguredAccountIds()).thenThrow(new IllegalStateException("quark-auto-save config check request failed"))
                .thenReturn(List.of(PRIMARY, BACKUP));
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);

        assertFailed(f.run());
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(null, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals(f.path, f.task.getSavedPath());
        var retried = f.run();

        assertEquals(1, retried.getSubmitted(), retried.getErrors().toString());
        assertEquals(0, retried.getFailed());
        verify(f.client, times(2)).getConfiguredAccountIds();
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(BACKUP));
        verify(f.client, never()).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any());
        assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
    }

    @Test
    void aNetworkSkipCannotBeOverriddenByACompletionMarkerAndRetryKeepsItsOwner() {
        var f = new Fixture();
        when(f.client.runTaskNow(any(), eq(PRIMARY)))
                .thenReturn("data: 跳过任务：网络异常 request error\n\n" + COMPLETE_OUTPUT).thenReturn(COMPLETE_OUTPUT);

        var failed = f.run();

        assertFailed(failed);
        assertTrue(f.task.getLastError().contains("网络异常"));
        assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        verifyNoInteractions(f.shares);
        var retried = f.run();

        assertEquals(1, retried.getSubmitted(), retried.getErrors().toString());
        assertEquals(0, retried.getFailed());
        assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        verify(f.client, times(2)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, never()).runTaskNow(any());
    }

    @Test
    void aStartedOrCompletedExecutionWithoutItsOwnerCannotTransferOrCreateAShare() throws Exception {
        for (String state : List.of("TRANSFER_STARTED", "TRANSFER_COMPLETE")) {
            for (boolean savedPathExists : new boolean[] {true, false}) {
                var f = new Fixture();
                f.restore(null, state, "FAILED");
                if (!savedPathExists) f.task.setSavedPath(null);

                var result = f.run();

                assertFailed(result);
                assertTrue(f.task.getLastError().contains("owner"), state);
                assertEquals(state, QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
                verify(f.client, never()).verifyAccount(anyString());
                verify(f.client, never()).runTaskNow(any(), anyString());
                verify(f.client, never()).runTaskNow(any());
                verifyNoInteractions(f.shares);
            }
        }
    }

    @Test
    void aConfirmedPrewriteAccountRefusalRechecksPrimaryAndCanRunTheBackupOnce() {
        for (String refusal : List.of("QUARK_ACCOUNT_NOT_READY", "QUARK_ACCOUNT_VALIDATION_UNAVAILABLE")) {
            var f = new Fixture();
            org.mockito.Mockito.doNothing().doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                    .when(f.client).verifyAccount(PRIMARY);
            when(f.client.runTaskNow(any(), eq(PRIMARY))).thenAnswer(call -> {
                assertEquals(FILE_PLAN, call.<Map<?, ?>>getArgument(0).get("qq_file_plan"));
                return prewriteRefusal(refusal);
            });
            when(f.client.runTaskNow(any(), eq(BACKUP))).thenAnswer(call -> {
                Map<?, ?> payload = call.getArgument(0);
                assertEquals(f.path, payload.get("savepath"));
                assertEquals(f.path, payload.get("targetPath"));
                assertEquals(f.task.getOriginalUrl(), payload.get("shareurl"));
                assertEquals(FILE_PLAN, payload.get("qq_file_plan"));
                assertFalse(f.task.getRequestPayload().contains("qq_file_plan"));
                assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
                assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
                assertTrue(f.persisted.contains("VERIFICATION:" + BACKUP));
                assertTrue(f.persisted.contains("TRANSFER_STARTED:" + BACKUP));
                return COMPLETE_OUTPUT;
            });

            var result = f.run();

            assertEquals(1, result.getSubmitted(), result.getErrors().toString());
            assertEquals(0, result.getFailed());
            assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
            assertEquals("TRANSFER_COMPLETE", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
            verify(f.client, times(2)).verifyAccount(PRIMARY);
            verify(f.client, times(1)).verifyAccount(BACKUP);
            verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
            verify(f.client, times(1)).runTaskNow(any(), eq(BACKUP));
            verify(f.client, never()).runTaskNow(any());
        }
    }

    @Test
    void aPrewriteAccountInfoRefusalCannotOverrideAHealthyOfficialSessionCheck() {
        var f = new Fixture();
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("QUARK_ACCOUNT_NOT_READY"));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(2)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
        verifyNoInteractions(f.shares);
    }

    @Test
    void aPrewriteRefusalFollowedByANetworkVerificationFailureNeverSwitchesAccounts() {
        var f = new Fixture();
        org.mockito.Mockito.doNothing().doThrow(new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: HTTP 503"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_VALIDATION_UNAVAILABLE"));

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("HTTP 503"));
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(2)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    @Test
    void anyStartTruncatedDoneUnknownCodeOrExtraOutputPreventsPrewriteAccountSwitching() {
        String exact = prewriteRefusal("QUARK_ACCOUNT_NOT_READY");
        for (String output : List.of(
                "data: GYING_QQ_TRANSFER_START account_bound=true\n\n" + exact,
                exact.replace("data: [DONE]\n\n", ""),
                exact.replace("data: [DONE]\n\n", "data: [DONE]"),
                exact.replace("QUARK_ACCOUNT_NOT_READY", "QQ_EXECUTION_FAILED"),
                exact.replace("data: [DONE]", "data: provider output\n\ndata: [DONE]"),
                "program header\n" + exact,
                ": heartbeat\n\n" + exact,
                exact + "data: GYING_QQ_TRANSFER_START account_bound=true\n\n",
                exact.replace("account_bound=true", "account_bound=false"),
                exact.replace("GYING_QQ_TRANSFER_NOT_STARTED", "prefix GYING_QQ_TRANSFER_NOT_STARTED"))) {
            var f = new Fixture();
            org.mockito.Mockito.doNothing().doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                    .when(f.client).verifyAccount(PRIMARY);
            when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(output);

            var result = f.run();

            assertFailed(result);
            assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()), output);
            assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
            verify(f.client, times(1)).verifyAccount(PRIMARY);
            verify(f.client, never()).verifyAccount(BACKUP);
            verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
            verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
        }
    }

    @Test
    void aSecondPrewriteRefusalNeverRunsAThirdAttemptOrLosesItsBackupOwner() {
        var f = new Fixture();
        org.mockito.Mockito.doNothing().doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));
        when(f.client.runTaskNow(any(), eq(BACKUP))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("QUARK_ACCOUNT_NOT_READY"));
        assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(2)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, times(1)).runTaskNow(any(), eq(BACKUP));
        verify(f.client, never()).runTaskNow(any());
        verifyNoInteractions(f.shares);
    }

    @Test
    void aBackupAlreadyChosenByPreverificationNeverTriggersAnotherExecution() {
        var f = new Fixture();
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(BACKUP))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));

        var result = f.run();

        assertFailed(result);
        assertEquals(BACKUP, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("VERIFICATION", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(BACKUP));
        verify(f.client, never()).runTaskNow(any(), eq(PRIMARY));
    }

    @Test
    void anOlderStartedExecutionCannotBeReclassifiedAsWriteFreeByANewRefusal() throws Exception {
        var f = new Fixture();
        f.restore(PRIMARY, "TRANSFER_STARTED", "FAILED");
        org.mockito.Mockito.doNothing().doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));

        var result = f.run();

        assertFailed(result);
        assertEquals(PRIMARY, QqTransferMarker.quarkAccountId(f.task.getRequestPayload()));
        assertEquals("TRANSFER_STARTED", QqTransferMarker.quarkExecutionState(f.task.getRequestPayload()));
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    @Test
    void aFailedRestoredVerificationCheckpointCannotVerifyOrRunABackup() {
        var f = new Fixture();
        var firstRunReturned = new java.util.concurrent.atomic.AtomicBoolean();
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenAnswer(call -> {
            firstRunReturned.set(true);
            return prewriteRefusal("QUARK_ACCOUNT_NOT_READY");
        });
        when(f.tasks.updateById(any(QuarkTransferTask.class))).thenAnswer(call -> {
            String state = QqTransferMarker.quarkExecutionState(((QuarkTransferTask) call.getArgument(0)).getRequestPayload());
            return !firstRunReturned.get() || !"VERIFICATION".equals(state);
        });

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("NOT_PERSISTED"));
        verify(f.client, times(1)).verifyAccount(PRIMARY);
        verify(f.client, never()).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    @Test
    void aFailedBackupStartedCheckpointAfterPrewriteRefusalCannotRunTheBackup() {
        var f = new Fixture();
        org.mockito.Mockito.doNothing().doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED"))
                .when(f.client).verifyAccount(PRIMARY);
        when(f.client.runTaskNow(any(), eq(PRIMARY))).thenReturn(prewriteRefusal("QUARK_ACCOUNT_NOT_READY"));
        when(f.tasks.updateById(any(QuarkTransferTask.class))).thenAnswer(call -> {
            var updated = (QuarkTransferTask) call.getArgument(0);
            return !(BACKUP.equals(QqTransferMarker.quarkAccountId(updated.getRequestPayload()))
                    && "TRANSFER_STARTED".equals(QqTransferMarker.quarkExecutionState(updated.getRequestPayload())));
        });

        var result = f.run();

        assertFailed(result);
        assertTrue(f.task.getLastError().contains("NOT_PERSISTED"));
        verify(f.client, times(2)).verifyAccount(PRIMARY);
        verify(f.client, times(1)).verifyAccount(BACKUP);
        verify(f.client, times(1)).runTaskNow(any(), eq(PRIMARY));
        verify(f.client, never()).runTaskNow(any(), eq(BACKUP));
    }

    private static String prewriteRefusal(String code) {
        return "data: GYING_QQ_TRANSFER_NOT_STARTED account_bound=true\n\n"
                + "data: GYING_QQ_TRANSFER_ERROR code=" + code + "\n\n"
                + "data: [DONE]\n\n";
    }

    private void assertFailed(QuarkTransferRunResult result) {
        assertEquals(0, result.getSubmitted(), result.getErrors().toString());
        assertEquals(1, result.getFailed(), result.getErrors().toString());
    }

    private static final class Fixture {
        final QuarkAutoSaveClient client = mock(QuarkAutoSaveClient.class);
        final IQuarkShareService shares = mock(IQuarkShareService.class);
        final IQuarkTransferTaskService tasks = mock(IQuarkTransferTaskService.class);
        final IResourceDiscoveryResultService discoveries = mock(IResourceDiscoveryResultService.class);
        final IResourceHubTaskService hub = mock(IResourceHubTaskService.class);
        final IMovieMetadataService movies = mock(IMovieMetadataService.class);
        final QuarkTransferTask task = new QuarkTransferTask();
        final ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        final List<String> persisted = new ArrayList<>();
        final QuarkTransferRunnerServiceImpl service;
        final String path = "/GYing QQ Temp/quark-41";

        Fixture() {
            var properties = new ResourceHubProperties();
            properties.setEnabled(true);
            properties.getQuark().setRunImmediately(true);
            properties.getQuark().setShareEnabled(true);
            service = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries, hub, movies, MAPPER);
            task.setId(41L);
            task.setMovieId("VPL8");
            task.setDiscoveryResultId(77L);
            task.setOriginalUrl("https://pan.quark.cn/s/five-seasons-fixture");
            task.setStatus("PENDING");
            task.setRequestPayload(QqTransferMarker.payload(path));
            discovery.setId(77L);
            discovery.setMovieId("VPL8");
            discovery.setSource("PANSOU");
            discovery.setProvider("QUARK");
            discovery.setTitle("单身即地狱（5季合）4K");
            var movie = new MovieMetadata(); movie.setRegions(java.util.List.of("美国"));
            movie.setId("VPL8");
            movie.setTitleCn("单身即地狱第四季");
            movie.setSeriesName("单身即地狱");
            movie.setCategory("tv");
            movie.setSeason(4);
            when(tasks.getById(task.getId())).thenReturn(task);
            when(discoveries.getById(discovery.getId())).thenReturn(discovery);
            when(movies.getById(movie.getId())).thenReturn(movie);
            when(client.forQqTransfer(anyString())).thenReturn(client);
            when(client.buildQqFilePlan(task.getOriginalUrl(), true)).thenReturn(FILE_PLAN);
            when(client.getConfiguredAccountIds()).thenReturn(List.of(PRIMARY, BACKUP));
            when(tasks.updateById(any(QuarkTransferTask.class))).thenAnswer(call -> {
                QuarkTransferTask updated = call.getArgument(0);
                String state = QqTransferMarker.quarkExecutionState(updated.getRequestPayload());
                if (state != null) {
                    String recordedOwner = MAPPER.readTree(updated.getRequestPayload()).path(QqTransferMarker.QUARK_ACCOUNT_ID).asText(null);
                    persisted.add(state + ":" + recordedOwner);
                }
                return true;
            });
            when(client.buildTaskPayload(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("taskname", call.getArgument(0));
                payload.put("shareurl", call.getArgument(1));
                payload.put("savepath", call.getArgument(2));
                payload.put("update_subdir", call.getArgument(3));
                return payload;
            });
            when(client.runTaskNow(any(), anyString())).thenReturn(COMPLETE_OUTPUT);
            when(shares.ensureShareUrl(any())).thenAnswer(call -> {
                task.setStatus("SUBMITTED");
                task.setShareUrl("https://pan.quark.cn/s/owned-fixture");
                return task.getShareUrl();
            });
        }

        void restore(String owner, String state, String status) throws Exception {
            task.setSavedPath(path);
            task.setStatus(status);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("origin", QqTransferMarker.ORIGIN);
            payload.put("targetPath", path);
            payload.put("taskname", discovery.getTitle());
            payload.put("shareurl", task.getOriginalUrl());
            payload.put("savepath", path);
            payload.put("update_subdir", ".*");
            if (owner != null) payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, owner);
            if (state != null) payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, state);
            task.setRequestPayload(MAPPER.writeValueAsString(payload));
        }
        QuarkTransferRunResult run() { return service.submitOne(task.getId()); }
    }
}
