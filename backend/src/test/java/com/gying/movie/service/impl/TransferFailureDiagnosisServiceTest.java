package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gying.movie.client.TransferFailureDiagnosisClient;
import com.gying.movie.client.TransferFailureDiagnosisClient.Status;
import com.gying.movie.service.impl.TransferFailureDiagnosisService.Category;
import com.gying.movie.service.impl.TransferFailureDiagnosisService.Stage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TransferFailureDiagnosisServiceTest {
    @Test
    void reportedSourceOwnerRestrictionIsAProviderFactAndNeverCallsTheModel() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);

        var diagnosis = service.diagnose("QUARK", "read Quark share directory failed: 分享者用户封禁链接查看受限; upstream code 500");

        assertEquals(Category.SOURCE_RESTRICTED, diagnosis.category());
        assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
        assertFalse(diagnosis.aiAssisted());
        assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
        assertTrue(diagnosis.userMessage().contains("原分享者账号或分享链接"));
        assertTrue(diagnosis.userMessage().contains("分享者用户封禁链接查看受限"));
        assertTrue(diagnosis.userMessage().contains("500"));
        assertFalse(diagnosis.userMessage().contains("登录会话已失效"));
        verifyNoInteractions(client);
    }

    @Test
    void explicitProviderErrorsAreExplainedWithoutModelInference() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        Map<String, Category> cases = Map.ofEntries(
                Map.entry("原分享已失效", Category.SOURCE_EXPIRED),
                Map.entry("read Quark share directory failed: 分享地址已失效", Category.SOURCE_EXPIRED),
                Map.entry("invalid cookie", Category.LOGIN_EXPIRED),
                Map.entry("提取码错误", Category.PASSCODE_REQUIRED),
                Map.entry("too many requests", Category.RATE_LIMITED),
                Map.entry("connection refused", Category.NETWORK_FAILURE),
                Map.entry("Quark source target movie directory could not be identified", Category.DIRECTORY_UNMATCHED),
                Map.entry("share task rejected", Category.SHARE_REJECTED),
                Map.entry("insufficient space", Category.CAPACITY_OR_QUOTA));
        for (var entry : cases.entrySet()) {
            var diagnosis = service.diagnose("QUARK", entry.getKey());
            assertEquals(entry.getValue(), diagnosis.category(), entry.getKey());
            assertFalse(diagnosis.aiAssisted());
        }
        verifyNoInteractions(client);
    }

    @Test
    void firstSeasonSourceYearConflictHasAChineseReasonAndNeverCallsAnUnavailableModel() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.UNAVAILABLE));
        var service = new TransferFailureDiagnosisService(client);

        var diagnosis = service.diagnose("QUARK",
                "task 2642: java.lang.IllegalStateException: Quark first-season source year does not match the target");

        assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category());
        assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
        assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
        assertFalse(diagnosis.aiAssisted());
        assertTrue(diagnosis.userMessage().contains("年份与目标第一季不一致"));
        assertTrue(diagnosis.userMessage().contains("影片绑定和年份"));
        assertFalse(diagnosis.userMessage().contains("does not match"));
        assertFalse(diagnosis.userMessage().contains("AI"));
        assertFalse(diagnosis.userMessage().contains("登录"));
        verifyNoInteractions(client);
    }

    @Test
    void explicitMovieYearAndTitleConflictsKeepTheirOwnReasonAndSkipAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        for (String error : List.of("Quark source year does not match the target movie year",
                "Quark source movie year does not match target year")) {
            var diagnosis = service.diagnose("QUARK", error);
            assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category());
            assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
            assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
            assertTrue(diagnosis.userMessage().contains("年份与目标影片不一致"));
            assertFalse(diagnosis.userMessage().contains("AI"));
        }
        for (String error : List.of("Resource title does not match movie title",
                "Resource title still does not match movie title", "Quark source title does not match the target")) {
            var diagnosis = service.diagnose("QUARK", error);
            assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category());
            assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
            assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
            assertTrue(diagnosis.userMessage().contains("片名与目标影片不一致"));
            assertFalse(diagnosis.userMessage().contains("does not match"));
            assertFalse(diagnosis.userMessage().contains("登录"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void aConfirmedSourceYearConflictCannotBeMaskedByAnAppendedAiFailureOrPrivateFields() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var diagnosis = service.diagnose("QUARK", "Quark first-season source year does not match the target; upstream code 500\n"
                + "AI辅助诊断暂不可用。\nCookie: private-cookie\nAuthorization: private-token");

        assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category());
        assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
        assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
        assertTrue(diagnosis.userMessage().contains("目标第一季不一致"));
        assertTrue(diagnosis.userMessage().contains("500"));
        assertFalse(diagnosis.userMessage().contains("AI"));
        assertFalse(diagnosis.userMessage().contains("private"));
        assertFalse(diagnosis.userMessage().contains("登录"));
        verifyNoInteractions(client);
    }

    @Test
    void structuredSourceYearConflictRetainsTheCodeWithoutEchoingRawEnglish() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var diagnosis = service.diagnose("QUARK", "{\"code\":409,\"data\":{\"error\":\"Quark first-season source year does not match the target\"},"
                + "\"token\":\"private-token\"}");

        assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category());
        assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
        assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
        assertTrue(diagnosis.userMessage().contains("年份与目标第一季不一致"));
        assertTrue(diagnosis.userMessage().contains("409"));
        assertFalse(diagnosis.userMessage().contains("Quark first-season"));
        assertFalse(diagnosis.userMessage().contains("private-token"));
        verifyNoInteractions(client);
    }

    @Test
    void currentAndLegacyUnverifiedCollectionScopesHaveAChineseReasonAndNeverCallAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.UNAVAILABLE));
        var service = new TransferFailureDiagnosisService(client);
        for (String error : List.of(
                "Quark source has no verified direct video scope for requested season in series collection",
                "Quark source has no verified series collection scope for the target season and year")) {
            var wrapped = service.diagnose("QUARK", "quark-auto-save run failed: " + error);
            var explicitStage = service.diagnose(new TransferFailureDiagnosisService.FailureEvidence("QUARK",
                    Stage.TRANSFER_SUBMISSION, "409", List.of(error, "connection refused; AI unavailable; token=private-token")));
            for (var diagnosis : List.of(wrapped, explicitStage)) {
                assertEquals(Category.DIRECTORY_UNMATCHED, diagnosis.category(), error);
                assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage(), error);
                assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus(), error);
                assertFalse(diagnosis.aiAssisted());
                assertTrue(diagnosis.userMessage().contains("未能确认所选合集包含目标季并符合目标年份"));
                assertTrue(diagnosis.userMessage().contains("合集目录、影片绑定和年份"));
                assertFalse(diagnosis.userMessage().contains("Quark source"));
                assertFalse(diagnosis.userMessage().contains("AI"));
                assertFalse(diagnosis.userMessage().contains("private-token"));
                assertFalse(diagnosis.userMessage().contains("登录"));
                assertTrue(diagnosis.evidence().contains("Quark source"));
            }
            assertTrue(explicitStage.userMessage().contains("409"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void anUnrelatedCollectionMismatchDoesNotBecomeAVerifiedScopeFailure() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.UNAVAILABLE));
        var service = new TransferFailureDiagnosisService(client);
        var diagnosis = service.diagnose("QUARK", "Quark source collection does not match requested settings");

        assertEquals(Category.UNKNOWN, diagnosis.category());
        assertEquals(Status.UNAVAILABLE, diagnosis.aiStatus());
        assertFalse(diagnosis.userMessage().contains("未能确认所选合集"));
        verify(client).diagnose(any());
    }

    @Test
    void unrelatedTargetMismatchesAreNotGuessedAsYearOrTitleOrLoginFailures() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.UNAVAILABLE));
        var service = new TransferFailureDiagnosisService(client);
        var diagnosis = service.diagnose("QUARK", "response does not match the target");

        assertEquals(Category.UNKNOWN, diagnosis.category());
        assertEquals(Status.UNAVAILABLE, diagnosis.aiStatus());
        assertFalse(diagnosis.userMessage().contains("年份"));
        assertFalse(diagnosis.userMessage().contains("片名"));
        assertFalse(diagnosis.userMessage().contains("登录会话"));
        verify(client).diagnose(any());
    }

    @Test
    void aGroundedProposalIsMarkedAsAnInferenceAndPreservesTheConfirmedStageAndReturn() {
        var client = mock(TransferFailureDiagnosisClient.class);
        String fact = "directory response rejected the session as inactive";
        when(client.diagnose(any())).thenReturn(new TransferFailureDiagnosisClient.Result(Status.ACCEPTED, "LOGIN_EXPIRED", "session as inactive"));
        var service = new TransferFailureDiagnosisService(client);

        var diagnosis = service.diagnose("QUARK", "read Quark share directory failed: " + fact + "; upstream code 500");

        assertEquals(Category.LOGIN_EXPIRED, diagnosis.category());
        assertTrue(diagnosis.aiAssisted());
        assertEquals("session as inactive", diagnosis.evidence());
        assertTrue(diagnosis.userMessage().contains("AI辅助判断：可能是"));
        assertTrue(diagnosis.userMessage().contains("读取原分享目录"));
        assertTrue(diagnosis.userMessage().contains(fact));
        assertTrue(diagnosis.userMessage().contains("500"));
        verify(client).diagnose(any());
    }

    @Test
    void fabricatedEvidenceAndAnUnsupportedCategoryCannotReplaceTheKnownFacts() {
        String fact = "provider returned an unspecified directory failure";
        for (String quotation : List.of("cookie expired", fact)) {
            var client = mock(TransferFailureDiagnosisClient.class);
            when(client.diagnose(any())).thenReturn(new TransferFailureDiagnosisClient.Result(Status.ACCEPTED, "LOGIN_EXPIRED", quotation));
            var service = new TransferFailureDiagnosisService(client);

            var diagnosis = service.diagnose("QUARK", "read Quark share directory failed: " + fact + "; upstream code 500");

            assertEquals(Category.UNKNOWN, diagnosis.category());
            assertFalse(diagnosis.aiAssisted());
            assertEquals(Status.REJECTED, diagnosis.aiStatus());
            assertTrue(diagnosis.userMessage().contains(fact));
            assertTrue(diagnosis.userMessage().contains("读取原分享目录"));
            assertFalse(diagnosis.userMessage().contains("登录会话已失效"));
        }
    }

    @Test
    void onlySanitizedWhitelistFieldsReachTheModel() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.REJECTED));
        var service = new TransferFailureDiagnosisService(client);
        String diagnostic = "read Quark share directory failed: provider returned an unspecified directory failure; upstream code 500\n"
                + "url=https://pan.quark.cn/s/private-share?pwd=private-code\n"
                + "Cookie: __uid=135791357913; credential=private-session\n"
                + "Authorization: Bearer private-auth\n"
                + "UID: 123456789012; nickname=private-person\n"
                + "sourcePath=D:\\private\\account\\movie; nickname=private-person\n"
                + "savedPath=/GYing QQ Temp/private-folder\n"
                + "Ｃookie: private-wide-secret\n"
                + "contact=private-person@example.invalid\n"
                + "resource_id=123456789012";

        var diagnosis = service.diagnose("QUARK", diagnostic);

        ArgumentCaptor<TransferFailureDiagnosisClient.Evidence> request = ArgumentCaptor.forClass(TransferFailureDiagnosisClient.Evidence.class);
        verify(client).diagnose(request.capture());
        var evidence = request.getValue();
        assertEquals("QUARK", evidence.provider());
        assertEquals("SOURCE_DIRECTORY", evidence.stage());
        assertEquals("500", evidence.upstreamCode());
        String sent = String.join("\n", evidence.upstreamMessages());
        for (String value : List.of("private-share", "private-code", "private-session", "private-auth", "135791357913",
                "123456789012", "private-person", "D:\\", "/GYing", "private-folder", "private-wide-secret", "example.invalid")) {
            assertFalse(sent.contains(value), value);
            assertFalse(diagnosis.userMessage().contains(value), value);
        }
        assertTrue(sent.contains("provider returned an unspecified directory failure"));
    }

    @Test
    void unknownFailuresStillReportTheStageAndCodeWhenTheModelTimesOutOrRefuses() {
        String fact = "provider returned an unspecified directory failure";
        for (Status status : List.of(Status.TIMED_OUT, Status.REJECTED, Status.UNAVAILABLE, Status.DISABLED)) {
            var client = mock(TransferFailureDiagnosisClient.class);
            when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(status));
            var service = new TransferFailureDiagnosisService(client);

            var diagnosis = service.diagnose("QUARK", "read Quark share directory failed: " + fact + "; upstream code 500");

            assertEquals(Category.UNKNOWN, diagnosis.category());
            assertEquals(status, diagnosis.aiStatus());
            assertTrue(diagnosis.userMessage().contains("读取原分享目录"));
            assertTrue(diagnosis.userMessage().contains(fact));
            assertTrue(diagnosis.userMessage().contains("500"));
            if (status == Status.TIMED_OUT) assertTrue(diagnosis.userMessage().contains("诊断超时"));
        }
    }

    @Test
    void aMissingProviderDetailCannotProduceAStageOnlyModelGuess() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var input = new TransferFailureDiagnosisService.FailureEvidence("QUARK", Stage.SOURCE_DIRECTORY, "500", List.of());

        var diagnosis = service.diagnose(input);

        assertEquals(Category.UNKNOWN, diagnosis.category());
        assertTrue(diagnosis.userMessage().contains("读取原分享目录"));
        assertTrue(diagnosis.userMessage().contains("500"));
        assertTrue(diagnosis.userMessage().contains("未提供可用的错误说明"));
        verifyNoInteractions(client);
    }

    @Test
    void accountSpecificQuarkCodesAndBackupSessionFailuresHaveAnExplicitExplanation() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var backup = service.diagnose("QUARK", "QUARK_BACKUP_ACCOUNT_LOGIN_EXPIRED");
        assertEquals(Category.LOGIN_EXPIRED, backup.category());
        assertEquals(Stage.ACCOUNT_VERIFICATION, backup.stage());
        assertTrue(backup.userMessage().contains("替补夸克账号"));
        assertFalse(backup.userMessage().contains("原分享已失效"));
        for (String value : List.of("auth_error", "upstream code 31004", "upstream code 50051")) {
            var input = new TransferFailureDiagnosisService.FailureEvidence("QUARK", Stage.ACCOUNT_VERIFICATION,
                    value.contains("31004") ? "31004" : value.contains("50051") ? "50051" : "UNKNOWN", List.of(value));
            assertEquals(Category.LOGIN_EXPIRED, service.diagnose(input).category());
        }
        verifyNoInteractions(client);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"NEG_12,-12", "NEG_20,-20", "NEG_21,-21", "112,112", "115,115", "9987,9987"})
    void baiduSourceVerificationReportsOnlyKnownFacts(String encoded, String errno) {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var result = service.diagnose("BAIDU", "BAIDU_API_" + encoded + "_SOURCE_VERIFICATION");
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Category.UNKNOWN, result.category());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        String reply = result.userMessage();
        assertTrue(reply.contains("校验原分享提取码失败"));
        assertTrue(reply.contains("返回码：" + errno));
        assertTrue(reply.contains("百度官方原分享页面"));
        assertTrue(reply.contains("改选其他资源"));
        for (String unsupported : List.of("验证码", "失效", "扫码", "提取码错误", "BAIDU_", "AI")) {
            assertFalse(reply.contains(unsupported));
        }
        verifyNoInteractions(client);
    }

    @Test
    void baiduDirectoryMinus21DistinguishesAnUnreadableSourceFromAnUnconfirmedShare() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String diagnostic = "BAIDU_API_NEG_21_SOURCE_DIRECTORY";
        var result = service.diagnose("BAIDU", diagnostic);
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Category.UNKNOWN, result.category());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        assertFalse(service.isConfirmedUnavailableSource("BAIDU", diagnostic));
        String reply = result.userMessage();
        assertTrue(reply.contains("账号检查已通过"));
        assertTrue(reply.contains("返回码：-21"));
        assertTrue(reply.contains("未返回该分享的文件列表"));
        assertTrue(reply.contains("改选其他资源"));
        assertFalse(reply.contains("提取码"));
        assertFalse(reply.contains("扫码"));
        var own = service.diagnose("BAIDU", "BAIDU_API_NEG_21_OWN_SHARE_DETAILS");
        assertEquals(Stage.OWN_SHARE, own.stage());
        assertTrue(own.userMessage().contains("避免重复提交"));
        assertFalse(own.userMessage().contains("改选其他资源"));
        verifyNoInteractions(client);
    }

    @Test
    void baiduErrnoDoesNotOverrideTheOperationThatFailed() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        for (var operation : Map.of("ACCOUNT_INFO", "验证转存账号信息", "ACCOUNT_TOKEN", "验证转存账号登录状态",
                "SOURCE_DIRECTORY", "读取原分享目录", "TRANSFER_SUBMISSION", "提交转存", "OWN_SHARE_CREATE", "创建转存后的分享").entrySet()) {
            var result = service.diagnose("BAIDU", "BAIDU_API_NEG_12_" + operation.getKey());
            assertTrue(result.userMessage().contains(operation.getValue()));
            assertTrue(result.userMessage().contains("-12"));
            assertFalse(result.userMessage().contains("登录已失效"));
            assertFalse(result.userMessage().contains("验证码"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void anAccountErrnoCannotBeReusedAsEvidenceThatTheSourceExpired() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.REJECTED));
        var service = new TransferFailureDiagnosisService(client);
        String accountCode = "BAIDU_" + "HTTP_400_ACCOUNT_INFO_ERRNO_2";
        var account = service.diagnose("BAIDU", accountCode);
        assertEquals(Category.UNKNOWN, account.category());
        assertEquals(Stage.ACCOUNT_VERIFICATION, account.stage());
        assertTrue(account.userMessage().contains(accountCode));
        assertTrue(account.userMessage().contains("400"));
        assertFalse(account.userMessage().contains("原分享已失效"));
        verifyNoInteractions(client);
        var source = service.diagnose("QUARK", "read Quark share directory failed: auth_error; upstream code 50051");
        assertEquals(Stage.SOURCE_DIRECTORY, source.stage());
        assertEquals(Category.UNKNOWN, source.category());
        assertFalse(source.userMessage().contains("登录会话已失效"));
        var baiduLogin = service.diagnose("BAIDU", "LOGIN_REQUIRED");
        assertEquals(Category.LOGIN_EXPIRED, baiduLogin.category());
        assertEquals(Stage.ACCOUNT_VERIFICATION, baiduLogin.stage());
    }

    @Test
    void temporaryMarkerMismatchesStopAtTheirKnownContextWithoutModelGuessing() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var result = service.diagnose("QUARK", "QQ_MARKER_MISMATCH");
        assertEquals(Category.TEMPORARY_CONTEXT_INVALID, result.category());
        assertTrue(result.userMessage().contains("临时转存的账号或目录标记不一致"));
        verifyNoInteractions(client);
    }

    @Test
    void structuredUpstreamErrorsDiscardOtherJsonFields() {
        var client = mock(TransferFailureDiagnosisClient.class);
        when(client.diagnose(any())).thenReturn(TransferFailureDiagnosisClient.Result.withoutProposal(Status.REJECTED));
        var service = new TransferFailureDiagnosisService(client);

        service.diagnose(new TransferFailureDiagnosisService.FailureEvidence("QUARK", Stage.SOURCE_DIRECTORY,
                "500", List.of("provider returned an unspecified directory failure")));
        var diagnosis = service.diagnose("QUARK", "{\"code\":500,\"data\":{\"error\":\"provider returned an unspecified directory failure\"},"
                + "\"token\":\"private-token\",\"url\":\"https://private.example/\",\"nickname\":\"private-person\"}");

        assertTrue(diagnosis.userMessage().contains("provider returned an unspecified directory failure"));
        assertTrue(diagnosis.userMessage().contains("500"));
        assertFalse(diagnosis.userMessage().contains("private-token"));
        assertFalse(diagnosis.userMessage().contains("private-person"));
    }

    @Test
    void missingSeasonScopeExplainsVideoEvidenceWithoutDemandingAFirstSeasonFolder() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        for (int season : List.of(1, 4)) {
            var result = service.diagnose("QUARK", "task 2650: Quark source has no explicit season "
                    + season + " directory or verified episode scope");
            assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
            assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
            assertEquals(Status.NOT_NEEDED, result.aiStatus());
            assertTrue(result.userMessage().contains("视频属于目标第" + season + "季"));
            assertTrue(result.userMessage().contains("视频标记或分享标题"));
            assertFalse(result.userMessage().contains("Quark"));
            assertFalse(result.userMessage().contains("explicit"));
            assertFalse(result.userMessage().contains("AI"));
            assertFalse(result.userMessage().contains("缺少第一季目录"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void aMovieCollectionCannotBeUsedForATvSeriesAndIsAConfirmedConflict() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String error = "Quark source title does not match the target; evidence=movie_collection";
        var result = service.diagnose("QUARK", error);

        assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertTrue(result.userMessage().contains("电影合集，目标为剧集"));
        assertFalse(result.userMessage().contains("evidence"));
        assertFalse(result.userMessage().contains("does not match"));
        assertTrue(service.isConfirmedSourceIdentityMismatch(error));
        verifyNoInteractions(client);
    }

    @Test
    void filePlanFailuresExplainTheCorrectStageWithoutEchoingProtocolCodesOrNames() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        record Failure(String code, Category category, Stage stage, String phrase) { }
        for (var expected : List.of(
                new Failure("CHANGED", Category.DIRECTORY_UNMATCHED, Stage.SOURCE_DIRECTORY, "目录在核验后发生了变化"),
                new Failure("INVALID", Category.TEMPORARY_CONTEXT_INVALID, Stage.SOURCE_DIRECTORY, "清单或目录路径"),
                new Failure("DESTINATION", Category.DESTINATION_UNAVAILABLE, Stage.DESTINATION_CHECK, "保存目录"),
                new Failure("SAVE_FAILED", Category.TRANSFER_UNCONFIRMED, Stage.TRANSFER_SUBMISSION, "全部转存成功"),
                new Failure("SOURCE", Category.SERVICE_UNAVAILABLE, Stage.SOURCE_DIRECTORY, "完整读取"),
                new Failure("FILTERED", Category.NO_ALLOWED_MEDIA, Stage.SOURCE_DIRECTORY, "没有可转存的视频"),
                new Failure("LIMIT", Category.DIRECTORY_UNMATCHED, Stage.SOURCE_DIRECTORY, "核验上限"))) {
            String error = "task 123: quark-auto-save run failed: QUARK_FILE_PLAN_" + expected.code() + " private-name.mkv";
            var result = service.diagnose("QUARK", error);

            assertEquals(expected.category(), result.category(), error);
            assertEquals(expected.stage(), result.stage(), error);
            assertEquals(Status.NOT_NEEDED, result.aiStatus());
            assertTrue(result.userMessage().contains(expected.phrase()), result.userMessage());
            assertFalse(result.userMessage().contains("QUARK_FILE_PLAN_"));
            assertFalse(result.userMessage().contains("private-name"));
            assertFalse(service.isConfirmedSourceIdentityMismatch(error));
            assertFalse(service.isConfirmedUnavailableSource("QUARK", error));
        }
        verifyNoInteractions(client);
    }

    @Test
    void specificDriveRejectionsTakePrecedenceOverFilePlanPhases() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        Map.of("QUARK_FILE_PLAN_SAVE_FAILED 空间不足", Category.CAPACITY_OR_QUOTA,
                "QUARK_FILE_PLAN_SOURCE 分享已取消", Category.SOURCE_EXPIRED,
                "QUARK_FILE_PLAN_SOURCE 登录失效", Category.LOGIN_EXPIRED,
                "QUARK_FILE_PLAN_SOURCE 提取码错误", Category.PASSCODE_REQUIRED).forEach((error, expected) -> {
            var result = service.diagnose("QUARK", error);
            assertEquals(expected, result.category());
            assertFalse(result.userMessage().contains("QUARK_FILE_PLAN_"));
        });
        verifyNoInteractions(client);
    }

    @Test
    void anUnverifiedProgramHasAProgramReasonWithoutAiOrSeasonOne() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        var result = service.diagnose(new TransferFailureDiagnosisService.FailureEvidence("QUARK",
                Stage.TRANSFER_SUBMISSION, "409", List.of("Quark source program video scope could not be verified")));
        assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        assertTrue(result.userMessage().contains("与目标节目匹配的视频"));
        assertTrue(result.userMessage().contains("片名、年份和期数"));
        assertTrue(result.userMessage().contains("409"));
        assertFalse(result.userMessage().contains("第一季"));
        assertFalse(result.userMessage().contains("Quark"));
        assertFalse(result.userMessage().contains("AI"));
        verifyNoInteractions(client);
    }


    @Test
    void aConfirmedMovieTypeMismatchShowsObservedAndTargetYearsInChineseWithoutAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String error = "Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; observed=2009; target=2007; evidence=source_title";
        var result = service.diagnose(new TransferFailureDiagnosisService.FailureEvidence("QUARK",
                Stage.TRANSFER_SUBMISSION, "409", List.of(error)));

        assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        assertFalse(result.aiAssisted());
        assertTrue(result.userMessage().contains("剧集或多季合集"));
        assertTrue(result.userMessage().contains("目标影片为电影"));
        assertTrue(result.userMessage().contains("来源：2009年；目标：2007年"));
        assertTrue(result.userMessage().contains("409"));
        for (String raw : List.of("Quark", "observedType", "TV_SERIES", "source_title", "does not match", "AI"))
            assertFalse(result.userMessage().contains(raw), raw);
        assertTrue(service.isConfirmedSourceIdentityMismatch(error));
        verifyNoInteractions(client);
    }

    @Test
    void structuredMovieYearAndTitleConflictsOverrideTheOuterStageAndNeverCallAi() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        for (String error : List.of(
                "Quark source movie year does not match the target; observed=2015; target=2009; evidence=directory,video",
                "Resource title does not match movie title")) {
            var result = service.diagnose(new TransferFailureDiagnosisService.FailureEvidence("QUARK",
                    Stage.TRANSFER_SUBMISSION, "409", List.of(error)));
            assertEquals(Category.DIRECTORY_UNMATCHED, result.category(), error);
            assertEquals(Stage.SOURCE_DIRECTORY, result.stage(), error);
            assertEquals(Status.NOT_NEEDED, result.aiStatus(), error);
            assertFalse(result.aiAssisted());
            assertTrue(result.userMessage().contains("409"));
            assertFalse(result.userMessage().contains("does not match"));
            assertFalse(result.userMessage().contains("AI"));
            assertTrue(service.isConfirmedSourceIdentityMismatch(error));
            if (error.contains("source movie year")) {
                assertTrue(result.userMessage().contains("年份与目标影片不一致"));
                assertTrue(result.userMessage().contains("来源：2015年；目标：2009年"));
            } else assertTrue(result.userMessage().contains("片名与目标影片不一致"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void observedMovieYearsAreKeptButPrivatePathsAndCredentialsAreNeverEchoed() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String error = "Quark source movie year does not match the target; observed=2015; target=2009; evidence=directory,video\n"
                + "sourcePath=D:\\private\\account\\movie\nCookie: private-cookie\nAuthorization: Bearer private-token\n"
                + "url=https://private.invalid/s/private-share";

        var result = service.diagnose("QUARK", error);

        assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        assertTrue(result.userMessage().contains("来源：2015年；目标：2009年"));
        for (String value : List.of("private", "D:\\", "Cookie", "Authorization", "https://")) {
            assertFalse(result.userMessage().contains(value), value);
            assertFalse(result.evidence().contains(value), value);
        }
        assertFalse(result.userMessage().contains("Quark"));
        assertFalse(result.userMessage().contains("AI"));
        verifyNoInteractions(client);
    }

    @Test
    void anUnresolvedMovieDirectoryHasAChineseNoAiReasonButCannotBecomeAConfirmedIdentityConflict() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String unresolved = "Quark source target movie directory could not be identified";
        var result = service.diagnose("QUARK", unresolved);

        assertEquals(Category.DIRECTORY_UNMATCHED, result.category());
        assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
        assertEquals(Status.NOT_NEEDED, result.aiStatus());
        assertTrue(result.userMessage().contains("未能确认目标影片子目录或对应的视频范围"));
        assertTrue(result.userMessage().contains("实际片名与年份"));
        assertFalse(result.userMessage().contains("Quark"));
        assertFalse(result.userMessage().contains("AI"));
        assertFalse(service.isConfirmedSourceIdentityMismatch(unresolved));
        assertFalse(service.isConfirmedSourceIdentityMismatch("response does not match the target"));
        assertFalse(service.isConfirmedSourceIdentityMismatch("Quark source program video scope could not be verified"));
        verifyNoInteractions(client);
    }

    @Test
    void scopedDirectoryFailuresGiveConcreteChineseReasonsWithoutClaimingTheSourceIsAnotherFilm() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        record Scope(String value, Category category, String phrase) { }
        for (var expected : List.of(
                new Scope("EMPTY", Category.NO_ALLOWED_MEDIA, "未检测到可转存的视频"),
                new Scope("IDENTITY", Category.DIRECTORY_UNMATCHED, "原分享中有视频"),
                new Scope("CONFLICT", Category.DIRECTORY_UNMATCHED, "存在冲突"),
                new Scope("INCOMPLETE", Category.DIRECTORY_UNMATCHED, "未能完整扫描"),
                new Scope("CHANGED", Category.DIRECTORY_UNMATCHED, "文件清单发生了变化"),
                new Scope("UNSAFE", Category.DIRECTORY_UNMATCHED, "不允许转存的文件或路径"),
                new Scope("METADATA_UNAVAILABLE", Category.DIRECTORY_UNMATCHED, "无法从影片资料服务核对译名"))) {
            String fact = "Quark source target movie directory could not be identified; scope=" + expected.value();
            var result = service.diagnose("QUARK", "task 2780: " + fact);
            assertEquals(expected.category(), result.category(), expected.value());
            assertEquals(Stage.SOURCE_DIRECTORY, result.stage(), expected.value());
            assertEquals(Status.NOT_NEEDED, result.aiStatus(), expected.value());
            assertTrue(result.userMessage().contains(expected.phrase()), result.userMessage());
            assertFalse(result.userMessage().contains("Quark"), result.userMessage());
            assertFalse(result.userMessage().contains("scope="), result.userMessage());
            assertFalse(result.userMessage().contains("AI"), result.userMessage());
            assertFalse(service.isConfirmedSourceIdentityMismatch(fact), expected.value());
            assertFalse(service.isConfirmedUnavailableSource("QUARK", fact), expected.value());
            assertTrue(service.isRejectedQuarkDirectory(fact), expected.value());
        }
        verifyNoInteractions(client);
    }

    @Test
    void onlyExactLocalScannerFailuresCanDiscardASelectedCandidate() {
        var service = new TransferFailureDiagnosisService(mock(TransferFailureDiagnosisClient.class));
        for (String fact : List.of(
                "Quark source target movie directory could not be identified",
                "Quark source has no explicit season 4 directory or verified episode scope; scope=IDENTITY",
                "Quark source has no explicit season 1 directory or verified episode scope: advertised season conflicts",
                "Quark season directory changed during selection",
                "Quark source has no video files",
                "QUARK_FILE_PLAN_FILTERED", "QUARK_FILE_PLAN_LIMIT", "QUARK_FILE_PLAN_CHANGED")) {
            assertTrue(service.isRejectedQuarkDirectory(fact), fact);
            assertFalse(service.isRejectedQuarkDirectory("task 2780: " + fact), fact);
            assertFalse(service.isRejectedQuarkDirectory("AI suggestion: " + fact), fact);
            assertFalse(service.isRejectedQuarkDirectory("quark-auto-save run failed: " + fact), fact);
            assertFalse(service.isRejectedQuarkDirectory(fact + "; unknown remote write outcome"), fact);
        }
        for (String fact : List.of("", "does not match the target", "read Quark share directory failed",
                "QUARK_FILE_PLAN_SOURCE", "QUARK_FILE_PLAN_SAVE_FAILED", "QUARK_TRANSFER_RESULT_UNCONFIRMED",
                "Quark source has no explicit season 0 directory", "unverified".repeat(500)))
            assertFalse(service.isRejectedQuarkDirectory(fact), fact.substring(0, Math.min(60, fact.length())));
        assertFalse(service.isRejectedQuarkDirectory(null));
    }

    @Test
    void unseasonedSeriesFailuresExplainTheActualScopeWithoutCallingItAMovieOrForcingSeasonOne() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String prefix = "Quark source target series directory could not be identified";
        for (String scope : List.of("", "EMPTY", "IDENTITY", "CONFLICT", "INCOMPLETE", "CHANGED", "UNSAFE", "METADATA_UNAVAILABLE")) {
            String fact = prefix + (scope.isBlank() ? "" : "; scope=" + scope);
            var result = service.diagnose("QUARK", "task 2780: " + fact);
            assertEquals("EMPTY".equals(scope) ? Category.NO_ALLOWED_MEDIA : Category.DIRECTORY_UNMATCHED, result.category());
            assertEquals(Stage.SOURCE_DIRECTORY, result.stage());
            assertEquals(Status.NOT_NEEDED, result.aiStatus());
            assertFalse(result.userMessage().contains("电影"), result.userMessage());
            assertFalse(result.userMessage().contains("第一季") || result.userMessage().contains("第1季"), result.userMessage());
            assertFalse(result.userMessage().contains("Quark") || result.userMessage().contains("scope="), result.userMessage());
            if (scope.isBlank() || "IDENTITY".equals(scope)) {
                assertTrue(result.userMessage().contains("目标剧集"), result.userMessage());
                assertTrue(result.userMessage().contains("未指定季数"), result.userMessage());
                assertTrue(result.userMessage().contains("实际集号"), result.userMessage());
            }
            assertTrue(service.isRejectedQuarkDirectory(fact), fact);
            assertFalse(service.isRejectedQuarkDirectory("quark-auto-save run failed: " + fact), fact);
            assertFalse(service.isConfirmedSourceIdentityMismatch(fact), fact);
        }
        verifyNoInteractions(client);
    }

    @Test
    void quarkMissingSourceFileIsConfirmedExpiredWithoutAffectingDestinationChecks() {
        var client = mock(TransferFailureDiagnosisClient.class);
        var service = new TransferFailureDiagnosisService(client);
        String missingSource = "read Quark share directory failed: 文件不存在";
        var diagnosis = service.diagnose("QUARK", missingSource);
        assertEquals(Category.SOURCE_EXPIRED, diagnosis.category());
        assertEquals(Stage.SOURCE_DIRECTORY, diagnosis.stage());
        assertEquals(Status.NOT_NEEDED, diagnosis.aiStatus());
        assertTrue(service.isConfirmedUnavailableSource("QUARK", missingSource));

        String missingDestination = "保存目录不存在: /GYing QQ Temp";
        var destDiagnosis = service.diagnose("QUARK", missingDestination);
        assertEquals(Category.DESTINATION_UNAVAILABLE, destDiagnosis.category());
        assertFalse(service.isConfirmedUnavailableSource("QUARK", missingDestination));
        verifyNoInteractions(client);
    }

}
