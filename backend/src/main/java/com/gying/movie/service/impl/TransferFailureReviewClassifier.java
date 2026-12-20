package com.gying.movie.service.impl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Rules use persisted evidence only. Unknown stages and ambiguous provider codes stay unknown. */
@Component
public class TransferFailureReviewClassifier {
    public static final Set<String> CATEGORIES = Set.of("DIRECTORY", "YEAR", "MEDIA_TYPE", "SCOPE", "EMPTY_FILES",
            "AUTHENTICATION", "NETWORK", "SHARE", "CLEANUP", "QUOTA", "POLICY", "CONFIGURATION", "UNKNOWN");
    private static final Set<String> ORIGINS = Set.of("QQ_BOT", "GYING_WEEKLY_ONE_SHOT", "GYING_RECENT_ONE_SHOT",
            "GYING_LATEST_ONE_SHOT", "GYING_HOME_LATEST_ONE_SHOT", "RESOURCE_HUB", "GYING_SOURCE", "P2P_ARCHIVE",
            "WEBSITE_SEARCH", "MANUAL");
    private static final Pattern URL = Pattern.compile("(?i)(?:https?|ftp)://[^\\s\\\"<>]+|magnet:\\?[^\\s\\\"<>]+");
    private static final Pattern HEADER = Pattern.compile(
            "(?i)([\\\"']?(?:cookie|set-cookie|authorization)[\\\"']?\\s*[:=]\\s*)[^\\r\\n}]*");
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)([\\\"']?(?:[a-z0-9_.-]*(?:token|secret|password)|bduss|stoken|ptoken|api[_-]?key|"
                    + "(?:access|secret)[_-]?key|signature|sign|csrf|skey|p_skey|session[_-]?id|sid|"
                    + "pwd|passcode|__uid|account[_-]?(?:uid|id)|user|username|user[_-]?(?:key|id|name)|"
                    + "(?:member|sender|recipient)[_-]?id|(?:member|group|user)[_-]?openid|open[_-]?id|group[_-]?id|"
                    + "qq[_-]?(?:id|number)|appid|client[_-]?id|密码|提取码|账号|用户(?:名|ID)|群(?:号|ID))[\\\"']?"
                    + "\\s*[:=]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;}&]+)");
    private static final Pattern IDENTIFIER = Pattern.compile(
            "(?i)\\bBearer\\s+\\S+|\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b|"
                    + "\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b|"
                    + "(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])|(?<![0-9])[0-9]{8,}(?![0-9])");
    private static final Pattern LOCAL_PATH = Pattern.compile("(?i)[a-z]:\\\\Users\\\\[^\\s\\\"]+|/home/[^\\s\\\"]+");
    private static final Pattern SCOPE = Pattern.compile("(?i)scope\\s*[=:]\\s*([a-z_]{1,40})");
    private static final Pattern CODE = Pattern.compile("(?i)(?:code|errno|error[_-]?code)\\s*(?:[=:]\\s*|\\s+)(-?[0-9]{1,8})");
    private static final Pattern NAMED_CODE = Pattern.compile(
            "(?i)\\b(?:QUARK_FILE_PLAN_[A-Z0-9_]+|BAIDU_API_NEG_[0-9]+_[A-Z_]+|GUANGYA_[A-Z_]+|"
                    + "SOURCE_(?:INVALID|NO_ALLOWED_FILES)|SESSION_(?:INVALID|EXPIRED|NOT_CONNECTED)|"
                    + "ACCOUNT_CHANGED|HTTP_REJECTED|CHALLENGE_REQUIRED)\\b");

    public TransferFailureReviewEvent classify(TransferFailureReviewRepository.FailureRow row, LocalDateTime observedAt) {
        String raw = row.failureReason() == null ? "" : row.failureReason();
        String evidence = raw.toLowerCase(Locale.ROOT);
        String explicitCode = recognizedCode(row.failureCode());
        String code = explicitCode == null ? code(raw, evidence) : explicitCode;
        String stage = stage(evidence, row.phase(), code, row.status());
        String category = category(evidence, stage, code);
        String reason = sanitize(raw);
        if (reason.isBlank()) reason = "原记录未保留失败原因，无法确定。";
        String eventId = "failure_" + hash(row.kind() + "|" + row.recordId() + "|" + safe(row.version())
                + "|" + safe(row.phase()) + "|" + safe(row.failureCode()) + "|" + raw).substring(0, 32);
        return new TransferFailureReviewEvent(eventId, row.kind(), row.recordId(),
                safeMovieId(row.movieId()), bounded(row.movieTitle(), 220), provider(row.provider()),
                safeLabel(row.source(), 50), safeRef(row.sourceRef()), origin(row.origin()),
                stage, category, code, reason, row.occurredAt(), observedAt, safeLabel(row.status(), 40),
                row.discoveryId(), row.resourceLinkId(), navigation(row));
    }

    public static String sanitize(String input) {
        String value = input == null ? "" : input;
        if (value.length() > 8000) value = value.substring(0, 8000);
        value = value.replace("\\/", "/").replace("\\\"", "\"").replace("\\\"", "\"");
        value = HEADER.matcher(value).replaceAll("$1[redacted]");
        value = PRIVATE.matcher(value).replaceAll("$1[redacted]");
        value = URL.matcher(value).replaceAll("[source-url]");
        value = LOCAL_PATH.matcher(value).replaceAll("[local-path]");
        value = IDENTIFIER.matcher(value).replaceAll("[redacted]");
        value = value.replaceAll("[\\p{Cntrl}&&[^\\r\\n]]", "").replaceAll("\\s+", " ").trim();
        return value.length() <= 1200 ? value : value.substring(0, 1200) + "…";
    }

    private String stage(String text, String phase, String code, String status) {
        if (contains(text, "cleanup", "清理", "cancel own share", "delete saved", "删除转存")
                || "CLEANUP_FAILED".equalsIgnoreCase(status)) return "CLEANUP";
        if (code.startsWith("BAIDU_API_")) {
            int separator = code.indexOf('_', "BAIDU_API_NEG_".length());
            if (separator > 0) return normalizeStage(code.substring(separator + 1));
        }
        String declared = normalizeStage(phase);
        if (!"UNKNOWN".equals(declared)) return declared;
        if (contains(text, "share creation", "create share", "自有分享创建", "分享创建")) return "OWN_SHARE_CREATE";
        if (contains(text, "share refresh", "re-share", "reshare", "share url invalid", "own share verify",
                "自有分享核验", "分享刷新")) return "OWN_SHARE_VERIFY";
        if (contains(text, "saved directory", "saved folder", "saved path", "已保存目录")) return "SAVED_DIRECTORY_VERIFY";
        if (contains(text, "source has", "source target", "source title", "source year", "source media type", "scope=",
                "does not match the target", "目录识别", "范围识别")) return "SOURCE_SCOPE";
        if (contains(text, "read quark share directory", "read baidu share directory", "read xunlei share directory",
                "source directory", "原分享目录", "directory scan")) return "SOURCE_DIRECTORY";
        if (contains(text, "source share", "invalid share", "分享地址已失效", "取消了分享", "提取码")) return "SOURCE_SHARE_VERIFY";
        if (contains(text, "session expired", "login expired", "not logged", "登录失效", "未登录", "登录过期",
                "account token", "session_invalid", "session_expired", "session_not_connected")) return "ACCOUNT_VERIFICATION";
        if (contains(text, "quark-auto-save run failed", "transfer failed", "transfer submission", "转存失败")) return "TRANSFER";
        if (contains(text, "timeout", "timed out", "http", "connection", "request failed", "网络", "请求失败")) return "API";
        return "UNKNOWN";
    }

    private String normalizeStage(String value) {
        if (value == null) return "UNKNOWN";
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "SOURCE_DIRECTORY", "SOURCE_PAGE" -> "SOURCE_DIRECTORY";
            case "SOURCE_SCOPE" -> "SOURCE_SCOPE";
            case "SOURCE_VERIFY", "SOURCE_VERIFICATION", "SOURCE_SHARE_VERIFY" -> "SOURCE_SHARE_VERIFY";
            case "ACCOUNT_INFO", "ACCOUNT_TOKEN", "ACCOUNT_VERIFICATION", "PRECHECK" -> "ACCOUNT_VERIFICATION";
            case "TRANSFER_INTENT", "TRANSFER_SUBMITTED", "TRANSFERRED", "TRANSFER_SUBMISSION", "TRANSFER" -> "TRANSFER";
            case "OWN_SHARE_CREATE", "OWN_SHARE_RECORD" -> "OWN_SHARE_CREATE";
            case "OWN_SHARE_DETAILS", "OWN_SHARE_VERIFY", "OWN_SHARE" -> "OWN_SHARE_VERIFY";
            case "SAVED_DIRECTORY_VERIFY", "DESTINATION_LIST", "DESTINATION_CREATE" -> "SAVED_DIRECTORY_VERIFY";
            case "CLEANUP", "CLEANUP_PENDING", "CLEANUP_FAILED", "CLEANING" -> "CLEANUP";
            default -> "UNKNOWN";
        };
    }

    private String category(String text, String stage, String code) {
        if ("CLEANUP".equals(stage)) return "CLEANUP";
        if ("BAIDU_API_NEG_6_ACCOUNT_TOKEN".equals(code)) return "AUTHENTICATION";
        if ("CHALLENGE_REQUIRED".equals(code) && "UNKNOWN".equals(stage)) return "UNKNOWN";
        if (contains(text, "year does not match", "year conflict", "year mismatch", "年份冲突", "年份不匹配")) return "YEAR";
        if (contains(text, "media type", "type conflict", "电影与剧集", "类型冲突")) return "MEDIA_TYPE";
        if (contains(text, "quota", "insufficient space", "空间不足", "容量不足", "配额")) return "QUOTA";
        if (contains(text, "session expired", "login expired", "not logged", "invalid cookie", "登录失效", "未登录", "登录过期",
                "session_invalid", "session_expired", "session_not_connected", "account_changed",
                "service unauthorized", "账号验证")) return "AUTHENTICATION";
        if (contains(text, "验证码", "captcha", "challenge")) {
            return "ACCOUNT_VERIFICATION".equals(stage) ? "AUTHENTICATION" : "UNKNOWN";
        }
        if (contains(text, "timeout", "timed out", "http", "connection", "request failed", "网络", "请求失败")) return "NETWORK";
        if (contains(text, "not configured", "missing config", "未配置", "配置缺失")) return "CONFIGURATION";
        if (contains(text, "banned", "blocked by policy", "封禁", "违规", "受网盘策略限制")) return "POLICY";
        if (contains(text, "no video", "no direct video", "no media", "no allowed files", "no_allowed_files", "empty",
                "无视频", "无可转存", "空目录", "没有可分享")) return "EMPTY_FILES";
        if (contains(text, "target movie directory", "target series directory", "directory listing", "directory scan",
                "目录读取", "目录无法识别", "目录识别失败") || "SOURCE_DIRECTORY".equals(stage)) return "DIRECTORY";
        if (contains(text, "season", "episode", "program", "scope=", "does not match the target", "季", "范围")) return "SCOPE";
        if (stage.startsWith("OWN_SHARE") || "SOURCE_SHARE_VERIFY".equals(stage)
                || contains(text, "share creation", "invalid share", "分享失效", "分享取消", "取消了分享", "提取码")) return "SHARE";
        return "UNKNOWN";
    }

    private String code(String raw, String text) {
        var named = NAMED_CODE.matcher(raw);
        if (named.find()) return named.group().toUpperCase(Locale.ROOT);
        var scope = SCOPE.matcher(raw);
        if (scope.find()) return "SCOPE_" + scope.group(1).toUpperCase(Locale.ROOT);
        var numeric = CODE.matcher(raw);
        if (numeric.find()) return "ERR_" + numeric.group(1);
        if (text.contains("-21")) return "ERR_NEG_21_STAGE_UNKNOWN";
        if (contains(text, "no explicit season")) return "SEASON_NOT_EXPLICIT";
        if (contains(text, "target movie directory")) return "MOVIE_DIRECTORY_UNMATCHED";
        if (contains(text, "target series directory")) return "SERIES_DIRECTORY_UNMATCHED";
        if (contains(text, "year does not match")) return "YEAR_CONFLICT";
        if (contains(text, "media type")) return "MEDIA_TYPE_CONFLICT";
        if (raw.isBlank()) return "MISSING_FAILURE_DETAIL";
        return "UNCLASSIFIED";
    }

    private String recognizedCode(String value) {
        if (value == null || value.length() > 100) return null;
        String code = value.trim().toUpperCase(Locale.ROOT);
        if (NAMED_CODE.matcher(code).matches() || code.matches("(?:ERR_|SCOPE_)[A-Z0-9_-]{1,50}")) return code;
        return null;
    }

    private Map<String, Object> navigation(TransferFailureReviewRepository.FailureRow row) {
        if (row.resourceLinkId() != null) return Map.of("type", "RESOURCE_LINK_DETAIL", "path", "/admin/resource-hub",
                "resourceLinkId", row.resourceLinkId());
        if (row.discoveryId() != null) return Map.of("type", "DISCOVERY_DETAIL", "path", "/admin/resource-hub",
                "discoveryId", row.discoveryId());
        if ("HUB_TASK".equals(row.kind())) return Map.of("type", "HUB_TASK_DETAIL", "path", "/admin/resource-hub", "taskId", row.recordId());
        if ("QQ_SEARCH".equals(row.kind())) return Map.of("type", "QQ_SEARCH_LOG", "path", "/admin/monitoring");
        return Map.of("type", "REVIEW_ONLY", "path", "/admin/resource-hub");
    }

    private static String provider(String value) {
        String candidate = safeLabel(value, 30).toUpperCase(Locale.ROOT);
        return Set.of("QUARK", "BAIDU", "XUNLEI", "GUANGYA", "QQ", "ALIYUN", "UC", "UNKNOWN").contains(candidate)
                ? candidate : "UNKNOWN";
    }

    private static String origin(String value) { return ORIGINS.contains(safe(value)) ? value : "UNKNOWN"; }
    private static String safeMovieId(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,100}") ? value : ""; }
    private static String safeRef(String value) { return value != null && value.matches("[A-Za-z0-9_.:-]{1,120}") ? value : ""; }
    private static String safeLabel(String value, int max) { return value != null && value.matches("[A-Za-z0-9_.:-]{1," + max + "}") ? value : "UNKNOWN"; }
    private static String bounded(String value, int max) { String safe = sanitize(value); return safe.length() <= max ? safe : safe.substring(0, max) + "…"; }
    private static String safe(String value) { return value == null ? "" : value; }
    private static boolean contains(String text, String... values) { for (String value : values) if (text.contains(value)) return true; return false; }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception unavailable) { throw new IllegalStateException("Failure event fingerprint unavailable", unavailable); }
    }
}
