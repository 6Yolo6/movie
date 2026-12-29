package com.gying.movie.service.impl;

import com.gying.movie.client.*;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.service.IUserNotificationService;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** The scheduler owns probes. Admin GETs never start network requests or deliver alerts. */
@Service
public class AccountHealthMonitorService {
    private final QqBotProperties properties;
    private final BaiduWebClient baidu;
    private final QuarkAutoSaveClient quark;
    private final XunleiClient xunlei;
    private final SocialPublisherClient publisher;
    private final GyingSourceClient source;
    private final QqOfficialBotClient officialBot;
    private final NapCatClient napCat;
    private final IUserNotificationService inbox;
    private final GyingSourceWorkflowService workflow;
    private final Map<String, Failure> failures = new HashMap<>();
    private volatile Map<String, Object> snapshot;
    // Only the synchronized probe methods modify this flag or failure counters.
    private boolean manual;
    private LocalDateTime manualAt;
    private LocalDateTime publishedAt;
    private Map<String, Object> published = Map.of("status", "NOT_CHECKED");

    public AccountHealthMonitorService(QqBotProperties properties, BaiduWebClient baidu, QuarkAutoSaveClient quark,
            XunleiClient xunlei, SocialPublisherClient publisher, GyingSourceClient source,
            QqOfficialBotClient officialBot, NapCatClient napCat, IUserNotificationService inbox,
            GyingSourceWorkflowService workflow) {
        this.properties = properties;
        this.baidu = baidu;
        this.quark = quark;
        this.xunlei = xunlei;
        this.publisher = publisher;
        this.source = source;
        this.officialBot = officialBot;
        this.napCat = napCat;
        this.inbox = inbox;
        this.workflow = workflow;
        snapshot = initial();
    }

    private Map<String, Object> initial() {
        boolean enabled = properties.isAccountAlertEnabled();
        return Map.of("enabled", enabled, "accounts", List.of(),
                "gying", Map.of("key", "GYING", "status", "NOT_CHECKED"));
    }

    public Map<String, Object> snapshot() { return snapshot; }

    @Scheduled(fixedDelayString = "${qq-bot.account-alert-interval-ms:300000}", initialDelay = 120000)
    public void scheduledPoll() { pollNow(); }

    /** Explicit checks never send notifications, change alert streaks or run link maintenance. */
    public synchronized Map<String, Object> inspectAccounts() {
        if (manualAt != null && manualAt.plusSeconds(30).isAfter(LocalDateTime.now())) return snapshot;
        manual = true;
        try {
            var result = collect();
            manualAt = LocalDateTime.now();
            return result;
        } finally {
            manual = false;
        }
    }

    synchronized Map<String, Object> pollNow() {
        if (!properties.isAccountAlertEnabled()) {
            failures.clear();
            if (manualAt == null) snapshot = initial();
            return snapshot;
        }
        // Missing accounts interrupt a run of errors. Retain delivery times across brief recoveries.
        long cutoff = System.currentTimeMillis() - cooldown();
        failures.values().removeIf(f -> !f.seen && f.qqAt < cutoff && f.siteAt < cutoff);
        failures.forEach((key, f) -> {
            if (!"GYING_LINKS".equals(key)) {
                if (!f.seen) f.count = 0;
                f.seen = false;
            }
        });
        return collect();
    }

    private Map<String, Object> collect() {
        List<Map<String, Object>> accounts = new ArrayList<>();
        accounts.add(checkBaidu());
        checkQuark(accounts);
        accounts.add(checkXunlei());
        accounts.add(row("GUANGYA", "DISABLED", "PROVIDER_PAUSED"));
        checkPublisher(accounts);
        var bot = properties.getQqbot();
        boolean configured = properties.isEnabled() && "qqbot".equalsIgnoreCase(properties.getReplyProvider())
                && bot != null && bot.getAppId() != null && !bot.getAppId().isBlank()
                && bot.getClientSecret() != null && !bot.getClientSecret().isBlank();
        accounts.add(row("QQ_BOT", configured ? "CONFIGURED" : "DISABLED",
                configured ? "CONFIG_ONLY" : "NOT_CONFIGURED"));
        var gying = checkGying();
        var result = new LinkedHashMap<String, Object>();
        result.put("checkedAt", LocalDateTime.now());
        result.put("enabled", properties.isAccountAlertEnabled());
        result.put("manual", manual);
        result.put("accounts", List.copyOf(accounts));
        result.put("gying", gying);
        if (publishedAt != null) result.put("lastPublishedCheckAt", publishedAt);
        result.put("lastPublishedCheck", published);
        snapshot = Map.copyOf(result);
        return snapshot;
    }

    private Map<String, Object> checkBaidu() {
        try {
            if (!baidu.isConfigured()) return row("BAIDU", "DISABLED", "NOT_CONFIGURED");
            baidu.verifyAccount();
            return row("BAIDU", "READY", "ACCOUNT_VERIFIED");
        } catch (BaiduActionException error) {
            if ("LOGIN_REQUIRED".equals(error.code()) || "ACCOUNT_CHANGED".equals(error.code())) {
                return row("BAIDU", "UNAUTHORIZED", error.code());
            }
            return row("BAIDU", "ERROR", "CHECK_FAILED");
        } catch (RuntimeException error) {
            return row("BAIDU", "ERROR", "CHECK_FAILED");
        }
    }

    private void checkQuark(List<Map<String, Object>> accounts) {
        List<String> ids;
        try {
            ids = quark.getConfiguredAccountIds();
        } catch (QuarkAutoSaveClient.AccountAuthenticationException missing) {
            ids = List.of(); // configuration lookup, not an authenticated drive request
        } catch (RuntimeException error) {
            accounts.add(row("QUARK", "ERROR", "CONFIG_UNAVAILABLE"));
            return;
        }
        recovered("QUARK");
        if (ids.isEmpty()) accounts.add(row("QUARK", "DISABLED", "NOT_CONFIGURED"));
        int index = 0;
        for (String id : ids) {
            index++;
            try {
                quark.verifyAccount(id);
                accounts.add(account("QUARK", id, index, "READY", "ACCOUNT_VERIFIED"));
            } catch (QuarkAutoSaveClient.AccountAuthenticationException expired) {
                accounts.add(account("QUARK", id, index, "EXPIRED", "LOGIN_REQUIRED"));
            } catch (RuntimeException error) {
                accounts.add(account("QUARK", id, index, "ERROR", "CHECK_FAILED"));
            }
        }
    }

    private Map<String, Object> checkXunlei() {
        try {
            if (!xunlei.isConfigured()) return row("XUNLEI", "DISABLED", "NOT_CONFIGURED");
            var auth = xunlei.authorizationStatus();
            if (!auth.configured()) return row("XUNLEI", "NOT_CHECKED", "NO_SESSION");
            if (auth.expired()) return row("XUNLEI", "EXPIRED", "LOGIN_REQUIRED");
            xunlei.verifyAccount();
            return row("XUNLEI", "READY", "ACCOUNT_VERIFIED");
        } catch (org.springframework.web.client.HttpClientErrorException.Unauthorized rejected) {
            return row("XUNLEI", "UNAUTHORIZED", "LOGIN_REQUIRED");
        } catch (RuntimeException error) {
            return row("XUNLEI", "ERROR", "CHECK_FAILED");
        }
    }

    private void checkPublisher(List<Map<String, Object>> accounts) {
        Map<String, Object> health;
        try {
            health = publisher.health();
            if (!Boolean.TRUE.equals(health.get("ok"))) throw new IllegalStateException();
        } catch (RuntimeException error) {
            accounts.add(row("SOCIAL_PUBLISHER", "ERROR", "PUBLISHER_UNAVAILABLE"));
            for (String key : List.of("QQ_CHANNEL", "WEIBO", "TIEBA")) {
                accounts.add(row(key, "NOT_CHECKED", "PUBLISHER_UNAVAILABLE"));
            }
            return;
        }
        recovered("SOCIAL_PUBLISHER");
        if (health.get("qq") instanceof Map<?,?> qq && qq.get("accounts") instanceof List<?> list && !list.isEmpty()) {
            recovered("QQ_CHANNEL");
            int index = 0;
            for (Object item : list) {
                index++;
                if (!(item instanceof Map<?,?> state) || !(state.get("accountKey") instanceof String key) || key.isBlank()) {
                    accounts.add(account("QQ_CHANNEL", "invalid-" + index, index, "ERROR", "HEALTH_RESPONSE_INVALID"));
                    continue;
                }
                String status = Objects.toString(state.get("status"), "");
                accounts.add(switch (status) {
                    case "AUTHORIZED" -> account("QQ_CHANNEL", key, index, "READY", "PUBLISHER_READY");
                    case "WAITING" -> account("QQ_CHANNEL", key, index, "WAITING", "LOGIN_PENDING");
                    case "EXPIRED", "UNAUTHORIZED" -> account("QQ_CHANNEL", key, index, status, "LOGIN_REQUIRED");
                    default -> account("QQ_CHANNEL", key, index, "ERROR", "CHECK_FAILED");
                });
            }
        } else {
            accounts.add(publisherState("QQ_CHANNEL", health.get("qq")));
        }
        accounts.add(publisherState("WEIBO", health.get("weibo")));
        if (health.get("tieba") instanceof Map<?, ?> tieba) {
            accounts.add("BUSY".equals(tieba.get("status")) ? row("TIEBA", "WAITING", "IN_FLIGHT")
                    : publisherState("TIEBA", tieba));
        } else {
            accounts.add(row("TIEBA", "DISABLED", "ADAPTER_NOT_CONFIGURED"));
        }
    }

    private Map<String, Object> publisherState(String platform, Object value) {
        if (!(value instanceof Map<?,?> state)) return row(platform, "ERROR", "HEALTH_RESPONSE_INVALID");
        if ("TIEBA".equals(platform) && Boolean.FALSE.equals(state.get("enabled"))) {
            return row(platform, "DISABLED", "POSTING_DISABLED");
        }
        if (Boolean.TRUE.equals(state.get("authenticationRequired"))) return row(platform, "EXPIRED", "LOGIN_REQUIRED");
        if (Boolean.TRUE.equals(state.get("ready"))) return row(platform, "READY", "PUBLISHER_READY");
        if (Boolean.FALSE.equals(state.get("configured")) && ("WEIBO".equals(platform) || state.get("error") == null)) {
            return row(platform, "DISABLED", "NOT_CONFIGURED");
        }
        return row(platform, "ERROR", "CHECK_FAILED");
    }

    private Map<String, Object> checkGying() {
        try {
            if (!Boolean.TRUE.equals(source.get("/health").get("ok"))) return row("GYING", "ERROR", "SOURCE_UNAVAILABLE");
            Map<String, Object> config = source.get("/account");
            if (!Boolean.TRUE.equals(config.get("passwordConfigured")) && !Boolean.TRUE.equals(config.get("cookieConfigured"))) {
                if (!manual) {
                    publishedAt = null;
                    published = Map.of("status", "NOT_CHECKED");
                }
                recovered("GYING_LINKS");
                return row("GYING", "DISABLED", "NOT_CONFIGURED");
            }
            // /account only reports configuration. The existing /my-resources read is the remote operation.
            if (!manual && (publishedAt == null || !LocalDateTime.now().isBefore(publishedAt.plusMinutes(30)))) {
                checkPublished();
            }
            return row("GYING", "CONFIGURED", "SOURCE_CONNECTED");
        } catch (RuntimeException error) {
            return row("GYING", "ERROR", "SOURCE_UNAVAILABLE");
        }
    }

    private void checkPublished() {
        try {
            var response = workflow.checkPublishedResources(200, false);
            var summary = new LinkedHashMap<String, Object>();
            for (String key : List.of("checked", "valid", "invalid", "unclear")) {
                if (!(response.get(key) instanceof Number count)) throw new IllegalStateException();
                summary.put(key, count.longValue());
            }
            summary.put("status", "CHECKED");
            summary.put("repairFlow", "/api/admin/gying-source/published-resources/repair");
            published = Map.copyOf(summary);
            recovered("GYING_LINKS");
        } catch (RuntimeException error) {
            // Count failed scans, not the intervening polls reading a cached result.
            published = row("GYING_LINKS", "ERROR", "CHECK_FAILED");
        }
        publishedAt = LocalDateTime.now();
    }

    private Map<String, Object> row(String platform, String status, String reason) {
        return account(platform, null, 0, status, reason);
    }

    private Map<String, Object> account(String platform, String id, int index, String status, String reason) {
        String key = id == null ? platform : platform + "/" + id;
        var row = new LinkedHashMap<String, Object>();
        row.put("key", platform);
        if (index > 0) row.put("accountIndex", index);
        row.put("status", status);
        row.put("reason", reason);
        row.put("checkedAt", LocalDateTime.now());
        if (manual) return Map.copyOf(row);
        if (Set.of("ERROR", "EXPIRED", "UNAUTHORIZED").contains(status)) {
            Failure failure = failures.computeIfAbsent(key, ignored -> new Failure());
            failure.seen = true;
            failure.count = status.equals(failure.status) ? failure.count + 1 : 1;
            failure.status = status;
            row.put("consecutiveFailures", failure.count);
            if (!"ERROR".equals(status) || failure.count >= 2) alert(platform, index, status, reason, failure);
        } else {
            recovered(key);
        }
        return Map.copyOf(row);
    }

    private void recovered(String key) {
        if (manual) return;
        Failure previous = failures.get(key);
        if (previous != null) {
            previous.count = 0;
            previous.seen = false;
        }
    }

    private long cooldown() { return Math.max(properties.getAccountAlertCooldownMs(), 60_000L); }

    private void alert(String platform, int index, String status, String reason, Failure failure) {
        long now = System.currentTimeMillis();
        long cooldown = cooldown();
        String label = platform + (index > 0 ? " #" + index : "");
        String message = "GYING 自动化告警\n" + label + " · " + status + " · " + reason + "\n/admin/automation";
        if (now - failure.qqAt >= cooldown && sendPrivate(message)) failure.qqAt = now;
        Long userId = properties.getAlertSiteUserId();
        if (userId != null && userId > 0 && now - failure.siteAt >= cooldown) {
            try {
                inbox.notifyUser(userId, "ACCOUNT_ALERT", "账号或服务需要处理", message, "AUTOMATION", platform);
                failure.siteAt = now;
            } catch (RuntimeException ignored) { /* Retry just this destination at the next poll. */ }
        }
    }

    private boolean sendPrivate(String message) {
        String openid = properties.getAlertUserOpenid();
        if (openid != null && !openid.isBlank()) {
            try {
                officialBot.sendC2CMessage(openid.trim(), message);
                return true;
            } catch (RuntimeException ignored) { /* Never log provider responses. */ }
        }
        Long id = properties.getAlertUserId();
        if (id != null && id > 0) {
            try {
                napCat.sendPrivateMessage(id, message);
                return true;
            } catch (RuntimeException ignored) { /* Site notifications are independent. */ }
        }
        return false;
    }

    private static final class Failure {
        boolean seen;
        String status;
        int count;
        long qqAt;
        long siteAt;
    }
}
