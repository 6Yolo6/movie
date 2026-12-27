package com.gying.movie.service.impl;

import static com.gying.movie.client.MaterialFiles.compact;
import static com.gying.movie.client.MaterialFiles.unsafe;

import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.MaterialFiles;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.service.IQqBotService.SearchReply;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.SearchKeywordPolicy;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class MaterialSearchService {
    private static final Pattern COMMAND = Pattern.compile("^#?(考公|考研|电子书|资料)(?:[\\s　:：]+(.*))?$");
    private static final Pattern FORMAT = Pattern.compile("(?i)(?<![a-z])(pdf|epub|azw3|mobi|txt|docx?|pptx?|xlsx?|md|rtf|odt|ods|odp)(?![a-z])");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])");
    private static final Pattern VIDEO = Pattern.compile("(?i)1080p|2160p|blu.?ray|电视剧|电影版|全\\d+集|第[一二三四五六七八九十0-9]+季|[.](mp4|mkv)");
    private static final Pattern QUARK = Pattern.compile("https?://pan\\.quark\\.cn/s/([a-zA-Z0-9_-]{1,128})/?"
            + "(?:\\?pwd=([a-zA-Z0-9_-]{1,128}))?(#/list/share/[a-zA-Z0-9_-]{1,128}/?)?");
    private static final Set<String> PROVIDERS = Set.of("QUARK", "BAIDU");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));
    private final PanSouClient panSou;
    private final MaterialTransferService transfers;

    record Candidate(String title, String provider, String source, boolean formatKnown) {}

    public MaterialSearchService(PanSouClient panSou, MaterialTransferService transfers) {
        this.panSou = panSou;
        this.transfers = transfers;
    }

    public static boolean isCommand(String input) {
        return input != null && COMMAND.matcher(input).matches();
    }

    SearchReply reply(String input, String user, String blocked) {
        var command = COMMAND.matcher(input);
        if (!command.matches()) throw new IllegalArgumentException("Unknown material command");
        String category = command.group(1);
        String query = command.group(2) == null ? "" : command.group(2).strip();
        if (compact(query).length() < 2 || unsafe(query) || SearchKeywordPolicy.blocked(query, blocked)) {
            return new SearchReply("请补充具体关键词，例如“电子书 红楼梦”“考公 行测”“考研 数学”“资料 Python”。");
        }
        if (user == null || user.isBlank()) return new SearchReply("请在群内 @机器人或登录网站后搜索资料。");
        long deadline = System.currentTimeMillis() + 45_000;
        var policy = new MaterialFiles(category, query, blocked, deadline);
        String request = ResourceHubHashUtils.sha256(user + "\n" + category + "\n" + compact(query));
        var resumed = transfers.resume(request, policy);
        if (resumed != null && resumed.status() != MaterialTransferService.Status.SKIP) return transferReply(resumed, "");
        String search = category.startsWith("考") && !query.contains(category) ? category + " " + query : query;
        Map<String, Candidate> unique = new LinkedHashMap<>();
        boolean partial;
        try {
            var results = panSou.searchWithStatus(search, PROVIDERS, 120);
            collect(unique, results, policy);
            partial = results.partial();
            if (unique.isEmpty() && !partial && !category.equals(search) && System.currentTimeMillis() < deadline) {
                var broader = panSou.searchWithStatus(category, PROVIDERS, 300);
                collect(unique, broader, policy);
                partial = broader.partial();
            }
        } catch (RuntimeException unavailable) {
            return new SearchReply("资料检索暂时不可用，请稍后再试。");
        }
        String notice = partial ? "部分来源暂不可用。\n" : "";
        if (unique.isEmpty()) return new SearchReply(notice + "本次未找到匹配的夸克或百度资料，请换个关键词试试。");
        var ranked = unique.values().stream().sorted(Comparator.comparing(Candidate::formatKnown).reversed()
                .thenComparing(hit -> !"QUARK".equals(hit.provider()))).limit(4).toList();
        for (Candidate candidate : ranked) {
            if (System.currentTimeMillis() >= deadline) break;
            var reply = transferReply(transfers.select(request, candidate, policy), notice);
            if (reply != null) return reply;
        }
        return new SearchReply(notice + "找到了相关标题，暂未核验到可转存的匹配文档，请换个关键词或稍后再试。");
    }

    private SearchReply transferReply(MaterialTransferService.Result result, String notice) {
        if (result.status() == MaterialTransferService.Status.SKIP) return null;
        if (result.status() == MaterialTransferService.Status.DISABLED) return new SearchReply("资料临时分享暂未开启，请稍后再试。");
        if (result.status() != MaterialTransferService.Status.READY || result.expiresAt() <= System.currentTimeMillis()) {
            return new SearchReply("资料转存或分享尚未核验完成，请稍后重发同一条搜索指令。");
        }
        String code = result.code() == null ? "" : "\n提取码：" + result.code();
        String drive = "QUARK".equals(result.provider()) ? "夸克" : "百度";
        Instant expiresAt = Instant.ofEpochMilli(result.expiresAt());
        return new SearchReply(notice + "网盘资源：\n- " + result.title() + " [" + drive + "]\n" + result.url() + code
                + "\n临时分享至北京时间 " + TIME.format(expiresAt) + "，请及时保存。", expiresAt);
    }

    private void collect(Map<String, Candidate> unique, PanSouClient.SearchResult results, MaterialFiles policy) {
        for (var hit : results.items()) {
            Candidate item = candidate(hit, policy);
            if (item != null) unique.putIfAbsent(item.source(), item);
        }
    }

    private Candidate candidate(DiscoveredResource hit, MaterialFiles policy) {
        if (hit == null || hit.getTitle() == null || hit.getUrl() == null || hit.getUrl().isBlank()
                || !"PANSOU".equals(hit.getSource()) || hit.getProvider() == null || !PROVIDERS.contains(hit.getProvider())) return null;
        String title = Normalizer.normalize(hit.getTitle(), Normalizer.Form.NFKC).replaceAll("[\\p{Cc}\\p{Z}]+", " ").strip();
        if (title.isEmpty() || title.length() > 300 || unsafe(title) || VIDEO.matcher(title).find()
                || SearchKeywordPolicy.blocked(title, policy.blocked())) return null;
        String normalized = compact(title);
        for (String word : policy.query().split("[\\s　]+")) if (!normalized.contains(compact(word))) return null;
        boolean known = FORMAT.matcher(title).find();
        boolean matches = switch (policy.category()) {
            case "电子书" -> !known || title.matches("(?i).*(?:pdf|epub|azw3|mobi|txt|电子书|电子版|小说|书籍|书库).*");
            case "考公" -> title.matches(".*(?:考公|公考|公务员|国考|省考|行测|申论).*");
            case "考研" -> title.matches(".*(?:考研|研究生|研招).*");
            default -> known || title.matches(".*(?:资料|教材|教程|文档|课件|真题|讲义|题库|课程|笔记|模板|电子书).*");
        };
        if (!matches) return null;
        var year = YEAR.matcher(policy.query());
        if (year.find() && !YEAR.matcher(title).results().map(m -> m.group()).toList().contains(year.group())) return null;
        try {
            String embeddedCode = BaiduWebClient.extractShareCode(hit.getUrl());
            if ("BAIDU".equals(hit.getProvider()) && hit.getCode() != null && !hit.getCode().isBlank()
                    && embeddedCode != null && !hit.getCode().strip().equals(embeddedCode)) return null;
            String url = normalize(hit.getProvider(), hit.getUrl(), hit.getCode());
            return new Candidate(title.substring(0, Math.min(76, title.length())), hit.getProvider(), url, known);
        } catch (IllegalArgumentException invalid) { return null; }
    }

    static String normalize(String provider, String url, String code) {
        if ("BAIDU".equals(provider)) return BaiduWebClient.normalizeShareUrl(url, code);
        var match = QUARK.matcher(url.strip());
        if (!"QUARK".equals(provider) || !match.matches()) throw new IllegalArgumentException("Invalid material source");
        String password = code == null || code.isBlank() ? match.group(2) : code.strip();
        if (password != null && (!password.matches("[a-zA-Z0-9_-]{1,128}")
                || match.group(2) != null && !password.equals(match.group(2)))) throw new IllegalArgumentException("Invalid share code");
        return "https://pan.quark.cn/s/" + match.group(1) + (password == null ? "" : "?pwd=" + password)
                + (match.group(3) == null ? "" : match.group(3));
    }
}
