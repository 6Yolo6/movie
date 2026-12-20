package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.TransferFailureDiagnosisClient;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** Interprets errors for display only. Its result must never authorize account switching or drive mutations. */
@Service
public class TransferFailureDiagnosisService {
    private static final int MAX_DIAGNOSTIC_CHARS = 8192;
    private static final ObjectMapper EVIDENCE_MAPPER = new ObjectMapper();
    private static final Pattern CODE = Pattern.compile(
            "(?i)(?:upstream code|返回码|error[_ -]?code|\\bcode|\\bHTTP)\\s*[\"']?\\s*[:=]?\\s*[\"']?\\s*(-?[0-9]{1,10})(?![0-9])");
    private static final Pattern PRIVATE_FIELD = Pattern.compile(
            "(?i)(?:cookie|authorization|(?:access[_-]?)?token|stoken|api[_-]?key|__?uid|\\buid|user[_-]?id|account[_-]?id|"
            + "nickname|username|user[_-]?name|task[_-]?id|resource[_-]?id|pass(?:word|wd)|pwd|passcode|账号昵称|昵称|群号|openid|member_openid)\\s*[\"']?\\s*[:=]");
    private static final Pattern URL = Pattern.compile("(?i)(?:https?|ftp|file)(?::|%3a)(?:/{2}|%2f%2f)[^\\s]+|magnet:[^\\s]+");
    private static final Pattern WINDOWS_PATH = Pattern.compile("(?i)[a-z]:[\\\\/][^;\\r\\n]*");
    private static final Pattern UNIX_PATH = Pattern.compile("(?<![\\p{L}\\p{N}])/(?:[^;\\r\\n]*)");
    private static final Pattern IDENTIFIER = Pattern.compile("(?<![\\p{L}\\p{N}])[0-9]{7,}(?![\\p{L}\\p{N}])|[A-Za-z0-9_-]{24,}");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern IP = Pattern.compile("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])");
    private static final Pattern WRAPPER = Pattern.compile(
            "(?i)^(?:(?:[a-z0-9_.$]+(?:exception|error))\\s*:\\s*|task\\s+[0-9]+(?:\\s+share)?\\s*:\\s*|"
            + "read quark share directory failed\\s*:\\s*|share creation failed\\s*:\\s*|quark-auto-save run failed\\s*:\\s*)");
    private static final Pattern CODE_SUFFIX = Pattern.compile("(?i)[;,]?\\s*(?:upstream code|返回码)\\s*[:=]?\\s*-?[0-9]{1,10}\\s*$");
    private static final String BAIDU_STAGES = "ACCOUNT_INFO|ACCOUNT_TOKEN|SOURCE_PAGE|SOURCE_DIRECTORY|SOURCE_VERIFICATION|"
            + "DESTINATION_LIST|DESTINATION_CREATE|TRANSFER_SUBMISSION|OWN_SHARE_RECORD|OWN_SHARE_CREATE|OWN_SHARE_DETAILS|"
            + "FILE_OPERATION|RECYCLE_LIST|CLEANUP_PURGE|REQUEST";
    private static final Pattern BAIDU_STATUS_CODE = Pattern.compile("BAIDU_" + "HTTP_([1-5][0-9]{2})_(" + BAIDU_STAGES
            + ")(?:_ERRNO_(?:NEG_)?[0-9]{1,10})?(?![A-Z0-9_])");
    private static final Pattern BAIDU_API_CODE = Pattern.compile("BAIDU_API_(NEG_)?([0-9]{1,10})_(" + BAIDU_STAGES + ")(?![A-Z0-9_])");
    private static final Pattern FILE_PLAN_CODE = Pattern.compile(
            "(?<![A-Z0-9_])QUARK_FILE_PLAN_(CHANGED|INVALID|DESTINATION|SAVE_FAILED|SOURCE|FILTERED|LIMIT)(?![A-Z0-9_])");
    private static final Pattern SAFE_CODE = Pattern.compile("(?:BAIDU_" + "HTTP_[1-5][0-9]{2}_(?:" + BAIDU_STAGES
            + ")(?:_ERRNO_(?:NEG_)?[0-9]{1,10})?|BAIDU_API_(?:NEG_)?[0-9]{1,10}_(?:" + BAIDU_STAGES + ")|"
            + FILE_PLAN_CODE.pattern() + "|"
            + "QUARK_(?:BACKUP_)?ACCOUNT_LOGIN_EXPIRED|QUARK_PRIMARY_AND_BACKUP_LOGIN_EXPIRED|QUARK_BACKUP_VERIFICATION_FAILED|"
            + "QUARK_(?:TRANSFER|SHARE)_RESULT_UNCONFIRMED|QQ_QUARK_PROGRESS_NOT_PERSISTED|"
            + "QUARK_ACCOUNT_(?:UNAVAILABLE|OWNER_MISMATCH|OWNER_MISSING|NOT_CONFIGURED|ID_UNAVAILABLE|ID_AMBIGUOUS|ROUTING_UNAVAILABLE|VERIFICATION_FAILED|NOT_READY|NOT_FOUND|AMBIGUOUS|VALIDATION_UNAVAILABLE)|"
            + "QQ_(?:TEMPORARY_)?(?:MARKER|OWNER|PATH)_(?:MISSING|INVALID|MISMATCH|UNAVAILABLE)|"
            + "UPLOAD_[A-Z_]{1,40}_HTTP_[1-5][0-9]{2}(?:_ERRNO_(?:NEG_)?[0-9]{1,10})?)");
    private static final Pattern RELATIVE_PATH = Pattern.compile("(?<![\\p{L}\\p{N}])(?:\\.{1,2}[\\\\/]|[A-Za-z0-9_.-]+[\\\\/])[^;\\r\\n]*");
    private static final Set<String> PROVIDERS = Set.of("QUARK", "XUNLEI", "BAIDU", "UNKNOWN");
    // Only these local scanner errors identify an unusable selection before submission.
    private static final Pattern QUARK_DIRECTORY_ERROR = Pattern.compile(
            "quark (?:source (?:has no explicit season (?<season>[1-9][0-9]?) directory(?: or verified episode scope)?"
                    + "(?:: advertised season conflicts)?|target (?:movie|series) directory could not be identified"
                    + "|program video scope could not be verified|has no video files"
                    + "|has multiple verified directories for season (?<multiple>[1-9][0-9]?)"
                    + "|has no verified direct video scope for requested season in series collection"
                    + "|has no verified series collection scope for the target season and year"
                    + "|movie directory scan limit reached)|season directory (?:scan was incomplete|changed during selection|path changed)"
                    + "|identified title directory has no verified direct video scope)"
                    + "(?:;\\s*scope=(?<scope>empty|identity|conflict|incomplete|changed|unsafe|metadata_unavailable))?\\b");
    private static final Pattern SOURCE_TARGET_YEARS = Pattern.compile(
            "observed\\s*=\\s*((?:18|19|20)[0-9]{2}(?:\\s*,\\s*(?:18|19|20)[0-9]{2}){0,8})(?![0-9])"
                    + "\\s*;\\s*target\\s*=\\s*((?:18|19|20)[0-9]{2})(?![0-9])");

    public enum Category {
        SOURCE_RESTRICTED, SOURCE_EXPIRED, LOGIN_EXPIRED, PASSCODE_REQUIRED, RATE_LIMITED, NETWORK_FAILURE,
        DIRECTORY_UNMATCHED, SHARE_REJECTED, CAPACITY_OR_QUOTA, DESTINATION_UNAVAILABLE, NO_ALLOWED_MEDIA,
        SERVICE_AUTHENTICATION, ACCOUNT_CHALLENGE_REQUIRED, TEMPORARY_CONTEXT_INVALID,
        TRANSFER_UNCONFIRMED, PROGRESS_STORAGE_FAILURE, SERVICE_UNAVAILABLE, UNKNOWN
    }
    public enum Stage { SOURCE_DIRECTORY, ACCOUNT_VERIFICATION, TRANSFER_SUBMISSION, DESTINATION_CHECK, OWN_SHARE, IMAGE_COPY, CLEANUP, UNKNOWN }
    public record FailureEvidence(String provider, Stage stage, String upstreamCode, List<String> upstreamMessages) { }
    public record Diagnosis(Category category, Stage stage, boolean aiAssisted, String evidence, String userMessage,
            TransferFailureDiagnosisClient.Status aiStatus) { }

    private enum FilePlanFailure {
        CHANGED(Category.DIRECTORY_UNMATCHED, Stage.SOURCE_DIRECTORY,
                "原分享目录在核验后发生了变化，请重新搜索获取最新文件清单或改选其他资源。"),
        INVALID(Category.TEMPORARY_CONTEXT_INVALID, Stage.SOURCE_DIRECTORY,
                "夸克转存文件清单或目录路径未通过校验，请重新搜索资源后再试。"),
        DESTINATION(Category.DESTINATION_UNAVAILABLE, Stage.DESTINATION_CHECK,
                "无法核实夸克保存目录或其中的文件是否与转存清单一致，请管理员检查保存目录。"),
        SAVE_FAILED(Category.TRANSFER_UNCONFIRMED, Stage.TRANSFER_SUBMISSION,
                "夸克未能确认清单中的文件全部转存成功，请管理员核对已保存文件后再试。"),
        SOURCE(Category.SERVICE_UNAVAILABLE, Stage.SOURCE_DIRECTORY,
                "无法完整读取夸克原分享的文件信息，请稍后重试或改选其他资源。"),
        FILTERED(Category.NO_ALLOWED_MEDIA, Stage.SOURCE_DIRECTORY,
                "过滤敏感或不支持的文件后没有可转存的视频，请改选其他资源。"),
        LIMIT(Category.DIRECTORY_UNMATCHED, Stage.SOURCE_DIRECTORY,
                "原分享的目录层级或文件数量超出单次核验上限，请改选范围较小的资源。");

        final Category category;
        final Stage stage;
        final String message;

        FilePlanFailure(Category category, Stage stage, String message) {
            this.category = category;
            this.stage = stage;
            this.message = message;
        }
    }

    private final TransferFailureDiagnosisClient client;
    public TransferFailureDiagnosisService(TransferFailureDiagnosisClient client) { this.client = client; }

    public Diagnosis diagnose(String diagnostic) { return diagnose("UNKNOWN", diagnostic); }

    /** Exact persisted scanner failures only. A model suggestion or a remote execution error cannot discard a choice. */
    boolean isRejectedQuarkDirectory(String error) {
        if (error == null || error.isBlank() || error.length() > MAX_DIAGNOSTIC_CHARS) return false;
        String fact = error.strip();
        return Set.of("QUARK_FILE_PLAN_FILTERED", "QUARK_FILE_PLAN_LIMIT", "QUARK_FILE_PLAN_CHANGED").contains(fact)
                || QUARK_DIRECTORY_ERROR.matcher(fact.toLowerCase(Locale.ROOT)).matches();
    }

    /** A confirmed content conflict can exclude the source from future searches. */
    public boolean isConfirmedSourceIdentityMismatch(String diagnostic) {
        String bounded = diagnostic == null ? "" : diagnostic.substring(0, Math.min(diagnostic.length(), MAX_DIAGNOSTIC_CHARS));
        String value = String.join("; ", sanitizedMessages(List.of(bounded))).toLowerCase(Locale.ROOT);
        return sourceIdentityConflict(value);
    }

    private boolean sourceIdentityConflict(String value) {
        return sourceTargetMediaTypeMismatch(value) || sourceTargetYearMismatch(value) || sourceTargetTitleMismatch(value);
    }

    /** Direct, rule-backed upstream evidence that the exact source cannot be used again as-is. */
    public boolean isConfirmedUnavailableSource(String provider, String diagnostic) {
        if (!PROVIDERS.contains(normalizeProvider(provider)) || diagnostic == null || diagnostic.isBlank()) return false;
        String bounded = diagnostic.substring(0, Math.min(diagnostic.length(), MAX_DIAGNOSTIC_CHARS));
        String value = String.join("; ", sanitizedMessages(List.of(bounded))).toLowerCase(Locale.ROOT);
        Category category = ruleCategory(value, inferStage(bounded), extractCode(bounded));
        return category == Category.SOURCE_EXPIRED || category == Category.SOURCE_RESTRICTED;
    }

    public Diagnosis diagnose(String provider, String diagnostic) {
        String bounded = diagnostic == null ? "" : diagnostic.substring(0, Math.min(diagnostic.length(), MAX_DIAGNOSTIC_CHARS));
        return diagnose(new FailureEvidence(provider, inferStage(bounded), extractCode(bounded), extractMessages(bounded)));
    }

    /** Only these four fields become model input; task IDs, paths and credential fields are discarded. */
    public Diagnosis diagnose(FailureEvidence input) {
        Stage stage = input == null || input.stage() == null ? Stage.UNKNOWN : input.stage();
        String provider = input == null ? "UNKNOWN" : normalizeProvider(input.provider());
        String code = input == null || input.upstreamCode() == null || !input.upstreamCode().matches("-?[0-9]{1,10}")
                ? "UNKNOWN" : input.upstreamCode();
        List<String> fullFacts = sanitizedMessages(input == null ? null : input.upstreamMessages());
        String onlyFact = fullFacts.size() == 1 ? fullFacts.get(0) : "";
        boolean baiduCode = ("BAIDU".equals(provider) || "UNKNOWN".equals(provider)) && BaiduWebClient.isSafeDiagnosticCode(onlyFact);
        if (baiduCode && onlyFact.startsWith("BAIDU_API_")) return baiduApiFailure(onlyFact);
        String joined = String.join("; ", fullFacts);
        Matcher planCode = FILE_PLAN_CODE.matcher(joined);
        FilePlanFailure planFailure = planCode.find() ? FilePlanFailure.valueOf(planCode.group(1)) : null;
        if (planFailure != null) stage = planFailure.stage;
        String diagnostic = joined.toLowerCase(Locale.ROOT);
        boolean directoryError = sourceIdentityConflict(diagnostic) || QUARK_DIRECTORY_ERROR.matcher(diagnostic).find();
        if (directoryError) stage = Stage.SOURCE_DIRECTORY;
        List<String> facts = fullFacts.stream().map(fact -> fact.length() <= 240 ? fact
                : fact.substring(fact.length() - 240)).toList();
        Category confirmed = ruleCategory(diagnostic, stage, code);
        // Keep specific provider facts (expired link, quota, login, etc.) ahead of the generic execution phase.
        if (planFailure != null && confirmed == Category.UNKNOWN) {
            return new Diagnosis(planFailure.category, stage, false, planCode.group(), "转存失败：" + planFailure.message
                    + ("UNKNOWN".equals(code) ? "" : " 返回码：" + code + "。"), TransferFailureDiagnosisClient.Status.NOT_NEEDED);
        }
        if (confirmed != Category.UNKNOWN) {
            String suffix = planFailure != null || directoryError
                    ? "UNKNOWN".equals(code) ? "" : " 返回码：" + code + "。"
                    : evidenceSuffix(facts, code);
            return new Diagnosis(confirmed, stage, false, firstFact(facts), confirmedExplanation(confirmed, diagnostic)
                    + suffix, TransferFailureDiagnosisClient.Status.NOT_NEEDED);
        }
        if (baiduCode) {
            return new Diagnosis(Category.UNKNOWN, stage, false, onlyFact, confirmedStage(stage)
                    + evidenceSuffix(facts, code) + " 请管理员核对百度官方页面的提示。", TransferFailureDiagnosisClient.Status.NOT_NEEDED);
        }
        TransferFailureDiagnosisClient.Result proposal = facts.isEmpty()
                ? TransferFailureDiagnosisClient.Result.withoutProposal(TransferFailureDiagnosisClient.Status.REJECTED)
                : client == null ? TransferFailureDiagnosisClient.Result.withoutProposal(TransferFailureDiagnosisClient.Status.DISABLED)
                : client.diagnose(new TransferFailureDiagnosisClient.Evidence(provider, stage.name(), code, facts));
        if (proposal == null) proposal = TransferFailureDiagnosisClient.Result.withoutProposal(TransferFailureDiagnosisClient.Status.UNAVAILABLE);
        Category suggested = category(proposal.category());
        String quotation = proposal.evidence();
        if (proposal.status() == TransferFailureDiagnosisClient.Status.ACCEPTED && suggested != Category.UNKNOWN
                && quotation != null && facts.stream().anyMatch(fact -> fact.contains(quotation))
                && supports(suggested, quotation.toLowerCase(Locale.ROOT), stage)) {
            return new Diagnosis(suggested, stage, true, quotation, confirmedStage(stage) + evidenceSuffix(facts, code)
                    + " AI辅助判断：" + explanation(suggested, true), proposal.status());
        }
        var status = proposal.status() == TransferFailureDiagnosisClient.Status.ACCEPTED
                ? TransferFailureDiagnosisClient.Status.REJECTED : proposal.status();
        String aiResult = switch (status) {
            case TIMED_OUT -> " AI辅助诊断超时。";
            case BUSY -> " AI辅助诊断暂忙。";
            case DISABLED, NOT_NEEDED -> "";
            case UNAVAILABLE, INVALID_CONFIGURATION -> " AI辅助诊断暂不可用。";
            default -> " AI辅助诊断未获得有证据支持的结论。";
        };
        return new Diagnosis(Category.UNKNOWN, stage, false, firstFact(facts), confirmedStage(stage)
                + evidenceSuffix(facts, code) + aiResult + " 请稍后重试或改选其他资源；管理员可根据该阶段和网盘提示继续排查。", status);
    }

    private Diagnosis baiduApiFailure(String fact) {
        Matcher api = BAIDU_API_CODE.matcher(fact);
        if (!api.matches()) throw new IllegalArgumentException("Invalid Baidu API diagnostic");
        String errno = (api.group(1) == null ? "" : "-") + api.group(2);
        String operation = switch (api.group(3)) {
            case "SOURCE_VERIFICATION" -> "校验原分享提取码";
            case "SOURCE_PAGE" -> "打开原分享页面";
            case "SOURCE_DIRECTORY" -> "读取原分享目录";
            case "ACCOUNT_INFO" -> "验证转存账号信息";
            case "ACCOUNT_TOKEN" -> "验证转存账号登录状态";
            case "DESTINATION_LIST" -> "读取保存目录";
            case "DESTINATION_CREATE" -> "创建保存目录";
            case "TRANSFER_SUBMISSION" -> "提交转存";
            case "OWN_SHARE_RECORD" -> "查询转存后的分享记录";
            case "OWN_SHARE_CREATE" -> "创建转存后的分享";
            case "OWN_SHARE_DETAILS" -> "查询转存后的分享详情";
            case "FILE_OPERATION" -> "处理文件";
            case "RECYCLE_LIST" -> "读取回收站";
            case "CLEANUP_PURGE" -> "清理临时文件";
            default -> "处理请求";
        };
        Stage stage = safeCodeStage(fact);
        String advice = switch (stage) {
            case SOURCE_DIRECTORY -> "SOURCE_DIRECTORY".equals(api.group(3)) && "-21".equals(errno)
                    ? "账号检查已通过，但百度未返回该分享的文件列表。请改选其他资源或稍后重试。"
                    : "请管理员在百度官方原分享页面核对提取码和页面提示，或改选其他资源。";
            case ACCOUNT_VERIFICATION -> "请管理员在百度官方页面检查转存账号状态。";
            case OWN_SHARE, TRANSFER_SUBMISSION -> "请管理员在百度网盘核对转存和分享结果，避免重复提交。";
            default -> "请管理员核对百度官方页面的提示。";
        };
        return new Diagnosis(Category.UNKNOWN, stage, false, fact, "百度网盘" + operation + "失败（返回码：" + errno + "）。"
                + advice, TransferFailureDiagnosisClient.Status.NOT_NEEDED);
    }

    private Category ruleCategory(String value, Stage stage, String code) {
        if (sourceIdentityConflict(value)) return Category.DIRECTORY_UNMATCHED;
        Matcher directory = QUARK_DIRECTORY_ERROR.matcher(value);
        if (directory.find()) {
            return "empty".equals(directory.group("scope")) || directory.group().contains("has no video files")
                    ? Category.NO_ALLOWED_MEDIA : Category.DIRECTORY_UNMATCHED;
        }
        // The source owner/link restriction is a provider fact; it is never the destination account's login state.
        if (contains(value, "分享者用户封禁", "链接查看受限", "share owner banned", "source share restricted", "source_restricted")
                || contains(value, "分享者", "原分享", "source owner") && contains(value, "封禁", "受限", "restricted", "banned"))
            return Category.SOURCE_RESTRICTED;
        if (contains(value, "好友已取消", "分享已取消", "分享已失效", "分享地址已失效", "链接已失效", "分享已被删除", "分享不存在", "share expired", "source_expired")
                || stage == Stage.SOURCE_DIRECTORY && !contains(value, "保存目录", "save path", "saved folder")
                        && contains(value, "文件不存在", "目录不存在", "file not found"))
            return Category.SOURCE_EXPIRED;
        if (contains(value, "提取码错误", "提取码不正确", "请输入提取码", "需要提取码", "passcode required", "invalid passcode", "missing passcode"))
            return Category.PASSCODE_REQUIRED;
        if (contains(value, "quark_account_login_expired", "quark_backup_account_login_expired", "quark_primary_and_backup_login_expired",
                "quark_backup_verification_failed", "登录均已失效", "login_required")) return Category.LOGIN_EXPIRED;
        if (contains(value, "quark_transfer_result_unconfirmed", "quark_share_result_unconfirmed")) return Category.TRANSFER_UNCONFIRMED;
        if (contains(value, "qq_quark_progress_not_persisted")) return Category.PROGRESS_STORAGE_FAILURE;
        if (contains(value, "quark_account_routing_unavailable", "quark_account_not_configured", "quark_account_id_unavailable",
                "quark_account_id_ambiguous")) return Category.SERVICE_UNAVAILABLE;
        if (contains(value, "qq quark account owner marker", "qq quark execution owner", "qq quark execution target"))
            return Category.TEMPORARY_CONTEXT_INVALID;
        if (contains(value, "challenge_required")) return Category.ACCOUNT_CHALLENGE_REQUIRED;
        if (stage == Stage.ACCOUNT_VERIFICATION && (contains(value, "auth_error") || Set.of("31004", "50051").contains(code)))
            return Category.LOGIN_EXPIRED;
        if (contains(value, "not marked as qq temporary", "temporary target path does not match marker", "outside qq temporary root")
                || value.matches(".*qq_(?:temporary_)?(?:marker|owner|path)_(?:missing|invalid|mismatch|unavailable).*"))
            return Category.TEMPORARY_CONTEXT_INVALID;
        if (contains(value, "登录失败", "登录失效", "登录已失效", "登录过期", "未登录", "cookie无效", "cookie expired", "invalid cookie",
                "cookie is not configured", "login expired", "login required", "not logged in", "session expired"))
            return Category.LOGIN_EXPIRED;
        if (contains(value, "too many requests", "rate limit", "请求过于频繁", "请求太频繁", "访问频繁", "频率限制", "http 429") || "429".equals(code))
            return Category.RATE_LIMITED;
        if (contains(value, "空间不足", "容量不足", "配额不足", "quota exceeded", "storage full", "insufficient space", "capacity exceeded", "转存次数上限"))
            return Category.CAPACITY_OR_QUOTA;
        if (contains(value, "network_unavailable", "connection refused", "connection reset", "network unreachable", "name resolution", "connect timeout", "timed out", "socket timeout",
                "连接超时", "网络异常", "网络不可达", "请求超时", "http 502", "http 503", "http 504")) return Category.NETWORK_FAILURE;
        if (contains(value, "target movie directory could not be identified", "no explicit season", "no verified direct video scope",
                "movie directory scan limit", "target movie metadata", "未能确认目标影片子目录", "目标影片目录未匹配"))
            return Category.DIRECTORY_UNMATCHED;
        if (contains(value, "has no transferred media", "no new matching", "没有新的转存任务", "source_no_allowed_files",
                "本次未转入视频", "no video files", "没有视频文件"))
            return Category.NO_ALLOWED_MEDIA;
        if (stage == Stage.SOURCE_DIRECTORY && contains(value, "原分享被限制", "source share forbidden", "share link blocked"))
            return Category.SOURCE_RESTRICTED;
        if (contains(value, "share task rejected", "share creation rejected", "分享被拒绝", "禁止分享", "不允许分享")
                || stage == Stage.OWN_SHARE && contains(value, "rejected", "违规", "禁止", "受限")) return Category.SHARE_REJECTED;
        if (contains(value, "saved folder is empty", "quark save path not found", "quark save path does not exist",
                "saved folder not found", "保存目录不存在", "保存目录不可用"))
            return Category.DESTINATION_UNAVAILABLE;
        if (contains(value, "http 401", "service unauthorized", "转存服务认证失败") || "401".equals(code) && stage == Stage.SOURCE_DIRECTORY)
            return Category.SERVICE_AUTHENTICATION;
        return Category.UNKNOWN;
    }

    private boolean supports(Category category, String evidence, Stage stage) {
        return switch (category) {
            case SOURCE_RESTRICTED -> contains(evidence, "分享者", "原分享", "source", "share owner", "link", "链接")
                    && contains(evidence, "受限", "封禁", "限制", "restricted", "denied", "blocked", "banned", "forbidden");
            case SOURCE_EXPIRED -> contains(evidence, "原分享", "分享", "source", "link", "链接", "文件", "目录")
                    && contains(evidence, "失效", "取消", "删除", "停用", "不存在", "expired", "cancelled", "removed", "disabled", "not found");
            case LOGIN_EXPIRED -> contains(evidence, "session", "cookie", "login", "authorization", "账号", "会话", "登录")
                    && contains(evidence, "inactive", "expired", "invalidated", "invalid", "失效", "过期", "未登录");
            case PASSCODE_REQUIRED -> contains(evidence, "passcode", "提取码")
                    && contains(evidence, "required", "missing", "invalid", "需要", "错误", "不正确");
            case RATE_LIMITED -> contains(evidence, "rate", "frequency", "throttl", "频次", "频率", "请求")
                    && contains(evidence, "limit", "guard", "exceed", "频繁", "过于密集", "限制");
            case NETWORK_FAILURE -> contains(evidence, "network", "connection", "connectivity", "request", "网络", "连接", "请求")
                    && contains(evidence, "unreachable", "aborted", "timeout", "reset", "error", "failed", "中断", "超时", "异常");
            case DIRECTORY_UNMATCHED -> contains(evidence, "directory", "folder", "season", "目录", "目标")
                    && contains(evidence, "unmatched", "unidentified", "not found", "match", "未匹配", "无法确认", "找不到");
            case SHARE_REJECTED -> stage == Stage.OWN_SHARE && contains(evidence, "share", "分享")
                    && contains(evidence, "reject", "denied", "refused", "违规", "拒绝", "禁止");
            case CAPACITY_OR_QUOTA -> contains(evidence, "space", "storage", "quota", "capacity", "容量", "空间", "配额", "额度")
                    && contains(evidence, "exceed", "exhaust", "full", "limit", "不足", "耗尽", "已满", "限制");
            case DESTINATION_UNAVAILABLE -> (stage == Stage.DESTINATION_CHECK || stage == Stage.TRANSFER_SUBMISSION)
                    && contains(evidence, "destination", "saved", "target", "保存目录", "目标目录")
                    && contains(evidence, "unavailable", "not found", "missing", "不可用", "不存在", "未找到");
            case NO_ALLOWED_MEDIA -> contains(evidence, "media", "video", "files", "视频")
                    && contains(evidence, "no allowed", "none", "empty", "excluded", "没有", "未转入");
            case SERVICE_AUTHENTICATION -> contains(evidence, "service", "api", "服务", "接口")
                    && contains(evidence, "unauthoriz", "authentication", "401", "认证失败");
            case ACCOUNT_CHALLENGE_REQUIRED -> contains(evidence, "verification", "challenge", "验证")
                    && contains(evidence, "required", "需要", "要求");
            case TEMPORARY_CONTEXT_INVALID, TRANSFER_UNCONFIRMED, PROGRESS_STORAGE_FAILURE, SERVICE_UNAVAILABLE -> false;
            case UNKNOWN -> false;
        };
    }

    private String confirmedExplanation(Category category, String diagnostic) {
        if (category == Category.DIRECTORY_UNMATCHED && sourceTargetMediaTypeMismatch(diagnostic)) {
            Matcher years = SOURCE_TARGET_YEARS.matcher(diagnostic);
            String detail = years.find() ? "（来源：" + years.group(1).replaceAll("\\s*,\\s*", "、")
                    + "年；目标：" + years.group(2) + "年）" : "";
            return "转存失败：所选来源标识为剧集或多季合集，目标影片为电影" + detail
                    + "，已停止转存。请先确认要搜索电影还是剧集，再选择对应资源。";
        }
        if (category == Category.DIRECTORY_UNMATCHED && sourceTargetYearMismatch(diagnostic)) {
            String target = diagnostic.contains("first-season source year") ? "目标第一季" : "目标影片";
            Matcher years = SOURCE_TARGET_YEARS.matcher(diagnostic);
            String detail = years.find() ? "（来源：" + years.group(1).replaceAll("\\s*,\\s*", "、")
                    + "年；目标：" + years.group(2) + "年）" : "";
            return "转存失败：所选来源资源的年份与" + target
                    + "不一致" + detail + "，已停止转存。请改选对应年份的资源，或请管理员核对影片绑定和年份。";
        }
        if (category == Category.DIRECTORY_UNMATCHED && sourceTargetTitleMismatch(diagnostic)
                && diagnostic.contains("evidence=movie_collection"))
            return "转存失败：原分享实际为电影合集，目标为剧集。请改选对应的剧集资源。";
        if (category == Category.DIRECTORY_UNMATCHED && sourceTargetTitleMismatch(diagnostic))
            return "转存失败：所选来源资源的片名与目标影片不一致，已停止转存。请改选对应影片的资源，或请管理员核对影片绑定。";
        Matcher directory = QUARK_DIRECTORY_ERROR.matcher(diagnostic);
        if (directory.find()) return directoryExplanation(directory);
        if (category == Category.LOGIN_EXPIRED && contains(diagnostic, "primary_and_backup", "登录均已失效"))
            return "转存失败：主夸克账号和备用夸克账号的登录均已失效。请管理员重新登录这两个账号后重试。";
        if (category == Category.LOGIN_EXPIRED && contains(diagnostic, "backup_verification_failed"))
            return "转存失败：主夸克账号登录失效，备用账号的验证也未通过。请管理员按网盘提示检查备用账号。";
        if (category == Category.LOGIN_EXPIRED && contains(diagnostic, "backup", "备用", "替补"))
            return "转存失败：替补夸克账号的登录会话已失效。请管理员重新登录替补账号后重试。";
        if (category == Category.NO_ALLOWED_MEDIA && contains(diagnostic, "no video files"))
            return "转存失败：原分享目录未检测到可转存的视频文件。请改选其他资源，或核对原分享目录。";
        if (category == Category.NO_ALLOWED_MEDIA && contains(diagnostic, "no transferred media", "no new matching", "本次未转入视频", "没有新的转存任务"))
            return "转存失败：本次未转入视频。请改选其他资源，或请管理员核对转存范围和执行结果。";
        return explanation(category, false);
    }

    private String explanation(Category category, boolean inferred) {
        String prefix = inferred ? "可能是" : "转存失败：";
        return prefix + switch (category) {
            case SOURCE_RESTRICTED -> "原分享者账号或分享链接被平台限制访问。请改选其他资源，或由分享者处理限制后重试。";
            case SOURCE_EXPIRED -> "原分享已失效或被取消。请改选其他资源，或请分享者重新提供分享。";
            case LOGIN_EXPIRED -> "当前转存账号的登录会话已失效或未配置。请管理员重新登录网盘后重试。";
            case PASSCODE_REQUIRED -> "原分享需要正确的提取码。请核对提取码或改选其他资源。";
            case RATE_LIMITED -> "网盘限制了本次请求频率。请稍后重试，避免连续重复提交。";
            case NETWORK_FAILURE -> "网盘请求出现网络或连接异常。请稍后重试；管理员可检查网盘服务连接。";
            case DIRECTORY_UNMATCHED -> "未能确认目标影片子目录或目标季目录。请改选其他资源，或请管理员核对分享目录。";
            case SHARE_REJECTED -> "自有分享被网盘拒绝。请管理员检查分享限制，或改选其他资源。";
            case CAPACITY_OR_QUOTA -> "网盘存储空间或转存配额不足。请管理员检查容量和配额后重试。";
            case DESTINATION_UNAVAILABLE -> "目标保存目录暂不可用。请管理员检查保存目录后重试。";
            case NO_ALLOWED_MEDIA -> "本次未确认转入可分享的视频。请改选其他资源，或请管理员核对文件范围。";
            case SERVICE_AUTHENTICATION -> "转存服务接口认证失败。请管理员检查服务登录和接口配置。";
            case ACCOUNT_CHALLENGE_REQUIRED -> "网盘要求账号或分享验证。请管理员在网盘官方页面完成验证后重试。";
            case TEMPORARY_CONTEXT_INVALID -> "临时转存的账号或目录标记不一致。已停止处理，请管理员检查临时任务信息。";
            case TRANSFER_UNCONFIRMED -> "转存或分享请求尚未取得完整完成回执。请稍后查询，避免重复提交。";
            case PROGRESS_STORAGE_FAILURE -> "任务进度未能保存。请管理员检查任务存储后再查询。";
            case SERVICE_UNAVAILABLE -> "转存账号或指定账号执行服务尚未就绪。请管理员检查账号配置和服务版本。";
            case UNKNOWN -> "尚无可支持具体原因的证据。";
        };
    }

    private Stage inferStage(String diagnostic) {
        String value = diagnostic.toLowerCase(Locale.ROOT);
        if (sourceIdentityConflict(value) || QUARK_DIRECTORY_ERROR.matcher(value).find()) return Stage.SOURCE_DIRECTORY;
        Stage safeStage = safeCodeStage(diagnostic);
        if (safeStage != Stage.UNKNOWN) return safeStage;
        if (contains(value, "quark_account_", "quark_backup_account_", "quark_primary_and_backup_login_expired", "quark_backup_verification_failed",
                "login_required", "account_verification"))
            return Stage.ACCOUNT_VERIFICATION;
        if (contains(value, "read quark share directory", "get_share_detail", "share detail", "source directory", "no explicit season", "target movie directory"))
            return Stage.SOURCE_DIRECTORY;
        if (contains(value, "quark_transfer_result_unconfirmed", "qq_quark_progress_not_persisted")) return Stage.TRANSFER_SUBMISSION;
        if (contains(value, "quark_share_result_unconfirmed")) return Stage.OWN_SHARE;
        if (contains(value, "transfer image", "转存图片", "copy image")) return Stage.IMAGE_COPY;
        if (contains(value, "share creation", "create quark share", "share task", "submit quark share")) return Stage.OWN_SHARE;
        if (contains(value, "saved quark folder", "saved folder", "save path", "目标保存目录")) return Stage.DESTINATION_CHECK;
        if (contains(value, "delete path", "temporary file deletion", "cleanup refused", "清理")) return Stage.CLEANUP;
        if (contains(value, "account login", "verify account", "cookie is not configured", "cookie无效", "账号登录")) return Stage.ACCOUNT_VERIFICATION;
        if (contains(value, "quark-auto-save run", "run task request", "transfer failed", "转存失败")) return Stage.TRANSFER_SUBMISSION;
        return Stage.UNKNOWN;
    }

    private boolean sourceTargetYearMismatch(String value) {
        return contains(value, "source year does not match the target", "source year does not match target",
                "source movie year does not match the target", "source movie year does not match target",
                "source year does not match movie target year", "source year does not match the movie target year");
    }

    private boolean sourceTargetMediaTypeMismatch(String value) {
        return value.contains("quark source media type does not match the movie target");
    }

    private boolean sourceTargetTitleMismatch(String value) {
        return contains(value, "resource title does not match movie title", "resource title still does not match movie title",
                "source title does not match the target", "source movie title does not match the target",
                "source title does not match target movie title", "source movie title does not match target movie title");
    }

    private String directoryExplanation(Matcher directory) {
        String fact = directory.group();
        String scope = directory.group("scope");
        String season = directory.group("season");
        String target = season != null ? "目标第" + season + "季" : fact.contains("program") ? "目标节目"
                : fact.contains("target series") ? "目标剧集" : "目标影片";
        if ("empty".equals(scope) || fact.contains("has no video files"))
            return "转存失败：原分享目录未检测到可转存的视频文件。请改选其他资源。";
        if ("incomplete".equals(scope) || fact.contains("scan was incomplete"))
            return "转存失败：未能完整扫描原分享的子目录，无法核实全部文件。请改选目录层级较少的资源。";
        if ("metadata_unavailable".equals(scope))
            return "转存失败：原分享使用其他发行名，暂时无法从影片资料服务核对译名。请稍后重试或改选其他资源。";
        if ("unsafe".equals(scope))
            return "转存失败：目录包含不允许转存的文件或路径，无法整目录保存。请改选其他资源。";
        if ("identity".equals(scope) && fact.contains("target series"))
            return "转存失败：原分享的片名、目录或文件名信息不足，无法确认属于目标剧集。当前影片未指定季数，请核对来源片名、年份和实际集号，或改选其他资源。";
        if ("identity".equals(scope))
            return "转存失败：原分享中有视频，但片名、目录或文件名提供的信息不足，无法确认视频属于" + target + "。请改选其他资源。";
        if ("conflict".equals(scope))
            return "转存失败：原分享的目录或视频标记与" + target + "存在冲突，无法确定可转存的范围。请改选其他资源。";
        if (fact.contains("advertised season conflicts"))
            return "转存失败：分享标题标注的季数与" + target + "不一致。请改选对应季的资源。";
        if (directory.group("multiple") != null)
            return "转存失败：有多个目录符合目标第" + directory.group("multiple") + "季，但无法确认能否一起转存。请改选其他资源。";
        if (fact.contains("scan limit reached"))
            return "转存失败：原分享的目录数量超出单次核验上限。请改选目录较少的资源。";
        if ("changed".equals(scope) || fact.contains("changed"))
            return "转存失败：核验期间原分享的目录或文件清单发生了变化。请重新搜索或改选其他资源。";
        if (fact.contains("series collection"))
            return "转存失败：未能确认所选合集包含目标季并符合目标年份，已停止转存。请改选包含目标季的合集，或请管理员核对合集目录、影片绑定和年份。";
        if (fact.contains("program"))
            return "转存失败：未能确认所选分享包含与目标节目匹配的视频，已停止转存。节目按片名、年份和期数校验，请改选对应节目的视频资源，或请管理员核对分享内容。";
        if (season != null)
            return "转存失败：未能确认所选分享的视频属于" + target
                    + "，已停止转存。目录名、视频标记或分享标题都可用于确认季数，请改选匹配的资源，或请管理员核对实际视频内容。";
        if (fact.contains("target series"))
            return "转存失败：未能确认目标剧集目录或对应的集数范围。当前影片未指定季数，请核对来源片名、年份和实际集号，或改选其他资源。";
        return "转存失败：未能确认目标影片子目录或对应的视频范围，已停止转存。请核对来源的实际片名与年份，或改选其他资源。";
    }

    private Stage safeCodeStage(String diagnostic) {
        Matcher http = BAIDU_STATUS_CODE.matcher(diagnostic);
        Matcher api = BAIDU_API_CODE.matcher(diagnostic);
        String name = http.find() ? http.group(2) : api.find() ? api.group(3) : "";
        return switch (name) {
            case "ACCOUNT_INFO", "ACCOUNT_TOKEN" -> Stage.ACCOUNT_VERIFICATION;
            case "SOURCE_PAGE", "SOURCE_DIRECTORY", "SOURCE_VERIFICATION" -> Stage.SOURCE_DIRECTORY;
            case "DESTINATION_LIST", "DESTINATION_CREATE" -> Stage.DESTINATION_CHECK;
            case "TRANSFER_SUBMISSION" -> Stage.TRANSFER_SUBMISSION;
            case "OWN_SHARE_RECORD", "OWN_SHARE_CREATE", "OWN_SHARE_DETAILS" -> Stage.OWN_SHARE;
            case "RECYCLE_LIST", "CLEANUP_PURGE" -> Stage.CLEANUP;
            default -> Stage.UNKNOWN;
        };
    }

    private String extractCode(String diagnostic) {
        Matcher http = BAIDU_STATUS_CODE.matcher(diagnostic);
        if (http.find()) return http.group(1);
        Matcher api = BAIDU_API_CODE.matcher(diagnostic);
        if (api.find()) return (api.group(1) == null ? "" : "-") + api.group(2);
        try {
            JsonNode root = EVIDENCE_MAPPER.readTree(diagnostic);
            for (JsonNode node : List.of(root.path("data"), root)) {
                if (node.path("code").isIntegralNumber() && node.path("code").canConvertToInt()) return node.path("code").asText();
            }
        } catch (Exception ignored) { }
        Matcher matcher = CODE.matcher(diagnostic);
        return matcher.find() ? matcher.group(1) : "UNKNOWN";
    }

    private List<String> extractMessages(String diagnostic) {
        try {
            JsonNode root = EVIDENCE_MAPPER.readTree(diagnostic);
            if (root != null && root.isObject()) {
                List<String> messages = new ArrayList<>();
                for (JsonNode node : List.of(root.path("data").path("error"), root.path("error"), root.path("data"), root)) {
                    if (node.isTextual()) messages.add(node.asText());
                    else if (node.isObject()) for (String field : List.of("message", "msg", "error"))
                        if (node.path(field).isTextual()) messages.add(node.path(field).asText());
                }
                return messages;
            }
        } catch (Exception ignored) { }
        return List.of(diagnostic);
    }

    private List<String> sanitizedMessages(List<String> messages) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (messages == null) return List.of();
        for (String raw : messages) {
            if (raw == null) continue;
            String bounded = raw.substring(0, Math.min(raw.length(), MAX_DIAGNOSTIC_CHARS));
            for (String original : bounded.split("[\\r\\n]+")) {
                String line = Normalizer.normalize(original, Normalizer.Form.NFKC).strip().replaceFirst("^data:\\s*", "");
                Matcher privateField = PRIVATE_FIELD.matcher(line);
                if (privateField.find()) line = line.substring(0, privateField.start());
                line = EMAIL.matcher(URL.matcher(line).replaceAll("[URL]")).replaceAll("[IDENTIFIER]");
                line = WINDOWS_PATH.matcher(line).replaceAll("[PATH]");
                line = UNIX_PATH.matcher(line).replaceAll("[PATH]");
                line = RELATIVE_PATH.matcher(line).replaceAll("[PATH]");
                line = redactIdentifiers(IP.matcher(line).replaceAll("[IDENTIFIER]"));
                line = line.replaceAll("[\\p{Cc}\\p{Cf}]", " ").replaceAll("\\s+", " ").strip();
                for (int i = 0; i < 4; i++) line = WRAPPER.matcher(line).replaceFirst("");
                line = CODE_SUFFIX.matcher(line).replaceFirst("").strip();
                if (line.isBlank() || line.matches("(?:\\[[A-Z]+\\][\\s,;:]*)+")) continue;
                result.add(line);
                if (result.size() >= 6) return List.copyOf(result);
            }
        }
        return List.copyOf(result);
    }

    private String redactIdentifiers(String line) {
        Matcher identifier = IDENTIFIER.matcher(line);
        return identifier.replaceAll(match -> SAFE_CODE.matcher(match.group()).matches() ? match.group() : "[IDENTIFIER]");
    }

    private String evidenceSuffix(List<String> facts, String code) {
        String fact = firstFact(facts);
        if (fact.toLowerCase(Locale.ROOT).contains("saved quark folder has no transferred media")) {
            return " 检查结果：保存目录未检测到本次转入的视频文件。"
                    + ("UNKNOWN".equals(code) ? "" : " 返回码：" + code + "。");
        }
        String text = facts.isEmpty() ? " 网盘未提供可用的错误说明。" : " 网盘提示“" + fact + "”。";
        return text + ("UNKNOWN".equals(code) ? "" : " 返回码：" + code + "。");
    }

    private String confirmedStage(Stage stage) {
        String operation = switch (stage) {
            case SOURCE_DIRECTORY -> "读取原分享目录";
            case ACCOUNT_VERIFICATION -> "验证转存账号";
            case TRANSFER_SUBMISSION -> "提交转存";
            case DESTINATION_CHECK -> "检查目标保存目录";
            case OWN_SHARE -> "创建自有分享";
            case IMAGE_COPY -> "复制转存图片";
            case CLEANUP -> "清理临时文件";
            case UNKNOWN -> "处理所选资源";
        };
        return "转存失败：已确认在" + operation + "阶段遇到异常。";
    }

    private String normalizeProvider(String provider) {
        String normalized = provider == null ? "UNKNOWN" : provider.toUpperCase(Locale.ROOT);
        return PROVIDERS.contains(normalized) ? normalized : "UNKNOWN";
    }
    private Category category(String category) {
        try { return Category.valueOf(category); }
        catch (RuntimeException invalid) { return Category.UNKNOWN; }
    }
    private String firstFact(List<String> facts) { return facts.isEmpty() ? "" : facts.get(0); }
    private boolean contains(String value, String... phrases) {
        for (String phrase : phrases) if (value.contains(phrase)) return true;
        return false;
    }
}
