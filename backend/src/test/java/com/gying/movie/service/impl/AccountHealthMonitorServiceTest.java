package com.gying.movie.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gying.movie.client.*;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.service.IUserNotificationService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AccountHealthMonitorServiceTest {
    final QqBotProperties config = new QqBotProperties();
    final BaiduWebClient baidu = mock(BaiduWebClient.class);
    final QuarkAutoSaveClient quark = mock(QuarkAutoSaveClient.class);
    final XunleiClient xunlei = mock(XunleiClient.class);
    final SocialPublisherClient publisher = mock(SocialPublisherClient.class);
    final GyingSourceClient source = mock(GyingSourceClient.class);
    final QqOfficialBotClient qq = mock(QqOfficialBotClient.class);
    final NapCatClient legacy = mock(NapCatClient.class);
    final IUserNotificationService inbox = mock(IUserNotificationService.class);
    final GyingSourceWorkflowService workflow = mock(GyingSourceWorkflowService.class);
    final AccountHealthMonitorService monitor = new AccountHealthMonitorService(config, baidu, quark, xunlei,
            publisher, source, qq, legacy, inbox, workflow);

    @BeforeEach void configure() {
        when(publisher.health()).thenReturn(Map.of("ok", true, "qq", Map.of("configured", false, "accounts", List.of()),
                "weibo", Map.of("configured", false)));
        when(source.get("/health")).thenReturn(Map.of("ok", true));
        when(source.get("/account")).thenReturn(Map.of("passwordConfigured", false, "cookieConfigured", false));
        config.setAlertUserOpenid("test-recipient");
    }

    @Test void manualProbeWorksWithAlertsOffAndDoesNotNotifyOrStartPublishedLinkCheck() {
        when(quark.getConfiguredAccountIds()).thenReturn(List.of("secret-account"));
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("sensitive"))
                .when(quark).verifyAccount("secret-account");
        when(source.get("/account")).thenReturn(Map.of("cookieConfigured", true));
        var state = monitor.inspectAccounts();
        assertThat(state).containsEntry("enabled", false).containsEntry("manual", true);
        assertThat(state.toString()).contains("EXPIRED", "GUANGYA", "BAIDU", "XUNLEI", "QQ_BOT",
                "TIEBA", "QQ_CHANNEL", "WEIBO", "GYING", "CONFIGURED").doesNotContain("sensitive", "secret-account");
        assertThat(monitor.inspectAccounts()).isSameAs(state);
        monitor.scheduledPoll();
        assertThat(monitor.snapshot()).isSameAs(state);
        verify(quark).verifyAccount("secret-account");
        verifyNoInteractions(workflow, legacy, qq, inbox);
    }

    @Test void bootAndDisabledPollHaveNoSideEffects() {
        assertThat(monitor.snapshot()).containsEntry("enabled", false);
        monitor.scheduledPoll();
        assertThat(monitor.snapshot()).containsEntry("enabled", false);
        verifyNoInteractions(baidu, quark, xunlei, publisher, source, qq, legacy, inbox, workflow);
    }

    @Test void explicitExpiryIsImmediateDeduplicatedAndOnlyFixedFieldsLeaveService() {
        config.setAccountAlertEnabled(true);
        config.setAlertSiteUserId(42L);
        when(quark.getConfiguredAccountIds()).thenReturn(List.of("private-first", "private-second"));
        doThrow(new QuarkAutoSaveClient.AccountAuthenticationException("private detail"))
                .when(quark).verifyAccount("private-second");
        monitor.pollNow();
        var state = monitor.pollNow();
        assertThat(state.toString()).contains("EXPIRED", "TIEBA", "ADAPTER_NOT_CONFIGURED").doesNotContain("private");
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(qq).sendC2CMessage(eq("test-recipient"), text.capture());
        assertThat(text.getValue()).contains("QUARK", "EXPIRED", "/admin/automation").doesNotContain("private");
        verify(inbox).notifyUser(eq(42L), eq("ACCOUNT_ALERT"), anyString(), eq(text.getValue()), eq("AUTOMATION"), anyString());
        verifyNoInteractions(legacy);
    }

    @Test void onlyConsecutiveErrorsAlertAndSuccessfulDestinationsHaveIndependentCooldowns() {
        config.setAccountAlertEnabled(true);
        config.setAlertSiteUserId(9L);
        doThrow(new IllegalStateException("raw upstream")).doNothing().when(qq).sendC2CMessage(anyString(), anyString());
        when(baidu.isConfigured()).thenReturn(true);
        var error = new BaiduActionException("SESSION_STORAGE_INVALID", false, true, false);
        doThrow(error).doNothing().doThrow(error).when(baidu).verifyAccount();
        monitor.pollNow();
        monitor.pollNow();
        monitor.pollNow();
        verifyNoInteractions(qq, legacy, inbox);
        monitor.pollNow();
        monitor.pollNow();
        monitor.pollNow();
        verify(qq, times(2)).sendC2CMessage(anyString(), contains("BAIDU"));
        verify(inbox).notifyUser(eq(9L), anyString(), anyString(), contains("BAIDU"), anyString(), anyString());
        verifyNoInteractions(legacy);
    }

    @Test void recoveryResetsStreakWithoutBypassingCooldown() {
        config.setAccountAlertEnabled(true);
        when(baidu.isConfigured()).thenReturn(true);
        var expired = new BaiduActionException("LOGIN_REQUIRED", false, true, false);
        doThrow(expired).doNothing().doThrow(expired).when(baidu).verifyAccount();
        monitor.pollNow();
        monitor.pollNow();
        assertThat(monitor.pollNow().toString()).contains("consecutiveFailures=1");
        verify(qq).sendC2CMessage(anyString(), contains("BAIDU"));
    }

    @Test void explicitFallbackOnlyWhenConfiguredAndSiteOnlyWithoutQqDestination() {
        config.setAccountAlertEnabled(true);
        config.setAlertUserId(7L);
        doThrow(new IllegalStateException("private detail")).when(qq).sendC2CMessage(anyString(), anyString());
        when(baidu.isConfigured()).thenReturn(true);
        doThrow(new BaiduActionException("LOGIN_REQUIRED", false, true, false)).when(baidu).verifyAccount();
        monitor.pollNow();
        verify(legacy).sendPrivateMessage(eq(7L), contains("UNAUTHORIZED"));
        config.setAlertSiteUserId(12L);
        config.setAlertUserOpenid("");
        config.setAlertUserId(null);
        when(xunlei.isConfigured()).thenReturn(true);
        when(xunlei.authorizationStatus()).thenReturn(new XunleiClient.AuthorizationStatus(true, 1, true));
        monitor.pollNow();
        verify(inbox).notifyUser(eq(12L), anyString(), anyString(), contains("XUNLEI"), anyString(), anyString());
        verifyNoInteractionsAfterFirstAlert();
    }

    private void verifyNoInteractionsAfterFirstAlert() {
        verify(qq).sendC2CMessage(anyString(), anyString());
        verifyNoMoreInteractions(legacy, qq);
    }

    @Test void socialChecksIndividualAccountsWithoutTreatingWaitingAsExpired() {
        config.setAccountAlertEnabled(true);
        when(publisher.health()).thenReturn(Map.of("ok", true, "qq", Map.of("configured", true, "ready", true,
                "accounts", List.of(Map.of("accountKey", "private1", "status", "AUTHORIZED"),
                        Map.of("accountKey", "private2", "status", "WAITING"),
                        Map.of("accountKey", "private3", "status", "UNAUTHORIZED"))),
                "weibo", Map.of("configured", true, "authenticationRequired", true)));
        var snapshot = monitor.pollNow();
        assertThat(snapshot.toString()).contains("WAITING", "UNAUTHORIZED", "EXPIRED").doesNotContain("private");
        verify(qq).sendC2CMessage(anyString(), contains("QQ_CHANNEL"));
        verify(qq).sendC2CMessage(anyString(), contains("WEIBO"));
        verifyNoMoreInteractions(qq);
    }

    @Test void publishedSummaryIsReadOnlySanitizedAndKeepsItsRealTimestamp() {
        config.setAccountAlertEnabled(true);
        when(source.get("/account")).thenReturn(Map.of("cookieConfigured", true));
        when(workflow.checkPublishedResources(200, false)).thenReturn(Map.of("checked", 9, "valid", 5,
                "invalid", 3, "unclear", 1, "items", List.of("private-url")));
        var first = monitor.pollNow();
        var next = monitor.pollNow();
        assertThat(first.get("lastPublishedCheckAt")).isNotNull().isEqualTo(next.get("lastPublishedCheckAt"));
        assertThat(next.toString()).contains("valid=5", "invalid=3", "unclear=1").doesNotContain("private-url");
        verify(workflow).checkPublishedResources(200, false);
        verifyNoMoreInteractions(workflow);
        verifyNoInteractions(qq);
    }

    @Test void failedSourceHealthCannotBeReadyAndDoesNotTriggerPublishedScan() {
        config.setAccountAlertEnabled(true);
        when(source.get("/health")).thenReturn(Map.of("ok", false));
        assertThat(monitor.pollNow().get("gying").toString()).contains("ERROR");
        verifyNoInteractions(qq, workflow);
        monitor.pollNow();
        verify(qq).sendC2CMessage(anyString(), contains("GYING"));
        verifyNoInteractions(workflow);
    }
}
