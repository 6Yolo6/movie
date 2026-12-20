package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class TransferFailureReviewClassifierTest {
    private final TransferFailureReviewClassifier classifier = new TransferFailureReviewClassifier();

    @Test
    void classifiesDirectorySeasonFailureWithoutInferringAccountFailure() {
        var row = new TransferFailureReviewRepository.FailureRow(
                "QUARK_TASK", 42L, "tmdb_movie_1003596", "复仇者联盟5", "QUARK", "GYING", "pBjWke",
                "GYING_WEEKLY_ONE_SHOT", null, null,
                "Quark source target movie directory could not be identified; scope=IDENTITY",
                LocalDateTime.of(2026, 12, 20, 10, 0), "FAILED", 88L, null, "1:v1");

        var event = classifier.classify(row, LocalDateTime.of(2026, 12, 20, 10, 1));

        assertEquals("SOURCE_SCOPE", event.stage());
        assertEquals("DIRECTORY", event.category());
        assertEquals("SCOPE_IDENTITY", event.failureCode());
        assertEquals("GYING_WEEKLY_ONE_SHOT", event.origin());
        assertFalse(event.failureReason().contains("http"));
        assertFalse(event.failureReason().contains("登录"));
    }

    @Test
    void preservesUnknownEvidenceAndRemovesSecretsAndUrls() {
        String raw = "request failed https://example.invalid/share?token=abc cookie=secret "
                + "authorization: Bearer abc123; code=500";
        var row = new TransferFailureReviewRepository.FailureRow(
                "BAIDU_TASK", 9L, "tmdb_tv_1", "节目", "BAIDU", "GYING", "x",
                "QQ_BOT", "SOURCE_DIRECTORY", null, raw, LocalDateTime.now(), "FAILED", null, null, "1:v1");

        var event = classifier.classify(row, LocalDateTime.now());

        assertEquals("NETWORK", event.category());
        assertTrue(event.failureReason().contains("[source-url]"));
        assertTrue(event.failureReason().contains("[redacted]"));
        assertFalse(event.failureReason().contains("abc123"));
        assertFalse(event.failureReason().contains("secret"));
    }

    @Test
    void unknownMissingReasonIsExplicitlyMarkedUnknown() {
        var row = new TransferFailureReviewRepository.FailureRow(
                "DISCOVERY", 3L, "tmdb_tv_2", "节目", "UNKNOWN", "GYING", "r",
                null, null, null, null, LocalDateTime.now(), "FAILED", 3L, null, "v1");

        var event = classifier.classify(row, LocalDateTime.now());

        assertEquals("UNKNOWN", event.category());
        assertEquals("UNKNOWN", event.stage());
        assertEquals("MISSING_FAILURE_DETAIL", event.failureCode());
        assertTrue(event.failureReason().contains("无法确定"));
    }

    @Test
    void redactsCredentialFamiliesInJsonKeyValuesAndEscapedJson() {
        String[] keys = {"BDUSS", "api_key", "signature", "csrf", "sign", "skey", "p_skey",
                "access_key", "secret_key", "accessToken", "refresh_token", "user_key", "group_id"};
        for (String key : keys) {
            String value = "privateValueFor" + key;
            for (String input : new String[]{key + "=" + value + "; errno=500",
                    "{\"" + key + "\":\"" + value + "\",\"message\":\"failure\"}",
                    "{\\\"" + key + "\\\":\\\"" + value + "\\\",\\\"message\\\":\\\"failure\\\"}"}) {
                String sanitized = TransferFailureReviewClassifier.sanitize(input);
                assertFalse(sanitized.contains(value), key + " leaked in " + input);
                assertTrue(sanitized.contains("[redacted]"), key);
            }
        }
    }

    @Test
    void sourceCaptchaEvidenceDoesNotEstablishAnAccountAuthenticationFailure() {
        for (String reason : new String[]{"CHALLENGE_REQUIRED", "source directory captcha required", "需要验证码验证"}) {
            var event = classifier.classify(row(reason, "SOURCE_DIRECTORY"), LocalDateTime.now());
            assertEquals("SOURCE_DIRECTORY", event.stage());
            assertEquals("UNKNOWN", event.category());
        }
        var account = classifier.classify(row("captcha required", "ACCOUNT_TOKEN"), LocalDateTime.now());
        assertEquals("ACCOUNT_VERIFICATION", account.stage());
        assertEquals("AUTHENTICATION", account.category());
    }

    @Test
    void preservesWhitespaceSeparatedUpstreamCodeAndDoesNotGuessItsMeaning() {
        var event = classifier.classify(row("upstream code 500", null), LocalDateTime.now());
        assertEquals("ERR_500", event.failureCode());
        assertEquals("UNKNOWN", event.category());
        assertEquals("UNKNOWN", event.stage());
    }

    @Test
    void negativeTwentyOneIsOnlyAKnownDirectoryFailureWhenItsStageIsRecorded() {
        var staged = classifier.classify(row("BAIDU_API_NEG_21_SOURCE_DIRECTORY", null), LocalDateTime.now());
        assertEquals("SOURCE_DIRECTORY", staged.stage());
        assertEquals("DIRECTORY", staged.category());
        var bare = classifier.classify(row("百度错误-21", null), LocalDateTime.now());
        assertEquals("UNKNOWN", bare.stage());
        assertEquals("UNKNOWN", bare.category());
        assertEquals("ERR_NEG_21_STAGE_UNKNOWN", bare.failureCode());
    }

    private TransferFailureReviewRepository.FailureRow row(String reason, String phase) {
        return new TransferFailureReviewRepository.FailureRow("BAIDU_TASK", 3L, "tmdb_movie_1", "片名",
                "BAIDU", "GYING", "abc", "QQ_BOT", phase, null, reason,
                LocalDateTime.of(2026, 12, 20, 10, 0), "FAILED", null, null, "1:v1");
    }
}
