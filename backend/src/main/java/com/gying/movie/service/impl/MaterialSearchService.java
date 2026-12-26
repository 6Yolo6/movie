package com.gying.movie.service.impl;

import com.gying.movie.client.GuangyaWebClient;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.utils.GuangyaShareLinks;
import com.gying.movie.utils.SearchKeywordPolicy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class MaterialSearchService {
    private static final Pattern COMMAND = Pattern.compile("^#?(考公|考研|电子书|资料|转存资料)(?:[\\s　:：]+(.*))?$");
    private static final Pattern FORMAT = Pattern.compile("(?i)(?<![a-z])(pdf|epub|azw3|mobi|txt|docx?|pptx?|xlsx?)(?![a-z])");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])");
    private static final Pattern UNSAFE = Pattern.compile("(?i)https?[:：]|www\\.|magnet:|提取码|分享码|加群|微信|二维码|泄题|包过|[<>@]|\\p{Cf}");
    private static final Pattern VIDEO = Pattern.compile("(?i)1080p|2160p|blu.?ray|电视剧|电影版|全\\d+集|第[一二三四五六七八九十0-9]+季|[.](mp4|mkv)");
    private static final Set<String> PROVIDERS = Set.of("QUARK", "BAIDU", "ALIYUN", "UC", "XUNLEI", "115", "123PAN",
            "PIKPAK", "TIANYI", "MOBILE", "GUANGYA");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai"));
    private final PanSouClient panSou;
    private final GuangyaTemporaryTransferService transfers;
    private final MaterialGrantService grants;
    private final Map<String, Map<String, Choice>> menus = new HashMap<>();

    private record Choice(Instant expires, String title, String url, String code, String digest) {}
    private record Candidate(String title, String provider, String format, String year, Choice choice) {}

    public MaterialSearchService(PanSouClient panSou, GuangyaTemporaryTransferService transfers, MaterialGrantService grants) {
        this.panSou = panSou;
        this.transfers = transfers;
        this.grants = grants;
    }

    public static boolean isCommand(String input) {
        return input != null && COMMAND.matcher(input).matches();
    }

    synchronized void clear(String user) {
        menus.remove(user);
    }

    private synchronized void remember(String user, Map<String, Choice> choices) {
        menus.values().removeIf(menu -> menu.values().stream().allMatch(item -> !item.expires().isAfter(Instant.now())));
        if (menus.size() < 1000) menus.put(user, choices);
    }

    private String transfer(String user, String token, String blocked) {
        Choice choice;
        synchronized (this) {
            choice = menus.getOrDefault(user, Map.of()).get(token);
        }
        if (choice == null || !choice.expires().isAfter(Instant.now()) || SearchKeywordPolicy.blocked(choice.title(), blocked)
                || !grants.approved(GuangyaWebClient.shareId(choice.url()), choice.digest())) {
            return "资料选择无效、已过期或授权已变更，请重新搜索。";
        }
        var selected = transfers.selectMaterial(user, choice.url(), choice.code(), choice.digest());
        if (selected == null || selected.resource() == null) return "资料暂未核验成功，请稍后查看。";
        var link = selected.resource();
        return "网盘资源：\n- " + choice.title() + "\n" + link.getUrl()
                + (link.getCode() == null || link.getCode().isBlank() ? "" : "\n提取码：" + link.getCode())
                + "\n临时分享至 " + selected.expiresAt().toLocalTime().withNano(0) + "，请及时保存。";
    }

    String reply(String input, String user, String blocked) {
        var command = COMMAND.matcher(input);
        if (!command.matches()) throw new IllegalArgumentException("Unknown material command");
        String category = command.group(1);
        String query = command.group(2) == null ? "" : command.group(2).strip();
        if (category.equals("转存资料")) return transfer(user, query, blocked);
        clear(user);
        if (compact(query).length() < 2 || UNSAFE.matcher(query).find() || SearchKeywordPolicy.blocked(query, blocked))
            return "请补充具体关键词，例如“电子书 红楼梦”“考公 行测”“考研 数学”“资料 Python”。";
        String search = switch (category) {
            case "考公", "考研" -> query.contains(category) ? query : category + " " + query;
            default -> query;
        };
        StringBuilder reply = new StringBuilder(category).append(" · ").append(TIME.format(Instant.now())).append(" 北京时间\n");
        String year = YEAR.matcher(query).find() ? YEAR.matcher(query).results().findFirst().orElseThrow().group() : "";
        if (year.isEmpty() && category.startsWith("考")) reply.append("未指定年份，按标题标注版本。\n");
        String official = officialSource(category, query);
        PanSouClient.SearchResult results;
        try {
            results = panSou.searchWithStatus(search, PROVIDERS, 120);
        } catch (RuntimeException failure) {
            return reply + "网盘检索超时或暂时不可用，请稍后再试。" + official;
        }
        Map<String, Candidate> unique = new LinkedHashMap<>();
        collect(unique, results, category, query, year, blocked);
        boolean partial = results.partial();
        if (unique.isEmpty() && !partial) {
            try {
                var broader = panSou.searchWithStatus(category, PROVIDERS, 300);
                collect(unique, broader, category, query, year, blocked);
                partial = broader.partial();
            } catch (RuntimeException unavailable) {
                partial = true;
            }
        }
        if (partial) reply.append("部分来源暂不可用，仅展示已返回的结果。\n");
        if (unique.isEmpty()) return reply + "本次返回的标题中未找到匹配资料，试试更短的关键词。" + official;
        reply.append("PanSou · 标题提示，文件可用性待核验\n");
        Map<String, Choice> choices = new HashMap<>();
        List<Candidate> ranked = new ArrayList<>(unique.values());
        ranked.sort(Comparator.comparing((Candidate c) -> c.choice() == null).thenComparing(c -> c.format().equals("格式未知")));
        for (Candidate item : ranked.stream().limit(8).toList()) {
            reply.append("\n• ").append(item.title()).append("\n  ").append(item.provider()).append(" · ")
                    .append(item.format()).append(" · ").append(item.year());
            if (item.choice() != null && user != null && !user.isBlank()) {
                String token = UUID.randomUUID().toString().substring(0, 8);
                choices.put(token, item.choice());
                reply.append(" · 已授权\n转存资料 ").append(token);
            } else reply.append(" · 授权待核验");
        }
        if (!choices.isEmpty()) remember(user, choices);
        return reply + official;
    }

    private void collect(Map<String, Candidate> unique, PanSouClient.SearchResult results,
                         String category, String query, String year, String blocked) {
        for (var hit : results.items()) {
            Candidate item = candidate(hit, category, query, year, blocked);
            if (item == null) continue;
            String key = item.provider() + ":" + compact(item.title());
            if (item.choice() != null) unique.put(key, item);
            else unique.putIfAbsent(key, item);
        }
    }

    private Candidate candidate(DiscoveredResource hit, String category, String query, String year, String blocked) {
        if (hit == null || hit.getTitle() == null || hit.getUrl() == null || hit.getUrl().isBlank()
                || !"PANSOU".equals(hit.getSource()) || hit.getProvider() == null || !PROVIDERS.contains(hit.getProvider())) return null;
        String title = Normalizer.normalize(hit.getTitle(), Normalizer.Form.NFKC).replaceAll("[\\p{Cc}\\p{Z}]+", " ").strip();
        if (title.isEmpty() || title.length() > 300 || UNSAFE.matcher(title).find() || VIDEO.matcher(title).find()
                || SearchKeywordPolicy.blocked(title, blocked)) return null;
        String normalized = compact(title);
        for (String word : query.split("[\\s　]+")) if (!normalized.contains(compact(word))) return null;
        var formatMatch = FORMAT.matcher(title);
        String format = formatMatch.find() ? formatMatch.group().toUpperCase(Locale.ROOT) : "格式未知";
        boolean matches = switch (category) {
            case "电子书" -> format.matches("PDF|EPUB|AZW3|MOBI|TXT") || title.matches(".*(?:电子书|电子版|小说|书籍|书库).*" );
            case "考公" -> title.matches(".*(?:考公|公考|公务员|国考|省考|行测|申论).*" );
            case "考研" -> title.matches(".*(?:考研|研究生|研招).*" );
            default -> !format.equals("格式未知") || title.matches(".*(?:资料|教材|教程|文档|课件|真题|讲义|题库|课程|笔记|模板).*" );
        };
        if (!matches) return null;
        var years = YEAR.matcher(title).results().map(m -> m.group()).distinct().toList();
        if (!year.isEmpty() && !years.contains(year)) return null;
        Choice choice = null;
        if ("GUANGYA".equals(hit.getProvider()) && GuangyaShareLinks.valid(hit.getUrl())) {
            String digest = grants.digest(GuangyaWebClient.shareId(hit.getUrl()));
            if (digest != null && transfers.isReady())
                choice = new Choice(Instant.now().plusSeconds(300), title, hit.getUrl(), hit.getCode(), digest);
        }
        return new Candidate(title.substring(0, Math.min(76, title.length())), hit.getProvider(), format,
                years.isEmpty() ? "年份未知" : String.join("/", years.stream().limit(3).toList()), choice);
    }

    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static String officialSource(String category, String query) {
        String link = switch (category) {
            case "考研" -> "研招网\nhttps://yz.chsi.com.cn/";
            case "考公" -> "国家公务员局\nhttps://www.scs.gov.cn/";
            case "电子书" -> "维基文库检索\nhttps://zh.wikisource.org/w/index.php?search=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
            default -> query.toLowerCase(Locale.ROOT).contains("python") ? "Python 官方文档\nhttps://docs.python.org/zh-cn/3/" : "";
        };
        return link.isEmpty() ? "" : "\n\n在线资源：\n- " + link;
    }
}
