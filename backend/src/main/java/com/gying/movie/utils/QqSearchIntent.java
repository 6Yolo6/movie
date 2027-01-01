package com.gying.movie.utils;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Text addressed to the bot. Only explicit movie questions need extraction. */
public final class QqSearchIntent {
    public static final String HELP = "@机器人 片名（也可搜/找 片名），例如：星际穿越。\n"
            + "查资料请发：考公 行测、考研 数学、电子书 红楼梦、资料 Python。\n"
            + "资料候选保留 5 分钟，回复序号后仅转存选中项。影视候选可回复序号或按夸克、百度、迅雷筛选。";
    private static final Pattern CHAT = Pattern.compile(
            "(?i)(?:你好啊?|您好|哈[喽啰]|嗨|在吗|谢谢.*|多谢.*|收到|早上好|晚上好|早安|晚安|帮助|菜单|怎么用|如何使用|.*指令|"
            + "你是谁|你能做什么|你在干嘛|聊聊天|测试|普通聊天|hi|hello|help|ok|thanks)[\\s!！。?？~～]*");
    private static final Pattern OPERATION = Pattern.compile(
            "(?i)(?:https?://|magnet:|批量|全部转存|^#?转存资料|删除|发布|执行任务|^/|[\\p{Cc}\\p{Cf}])");
    private static final Pattern QUESTION = Pattern.compile(
            "^(?:帮我|帮忙|请帮|请找|请搜|能不能|可以帮|有没有|有无|想看|我想|麻烦|找一下|搜索一下|搜.*(?:资源|吗)).*");
    private static final Pattern CANDIDATE_SELECTION = Pattern.compile("(?:[1-9]|10)");
    private static final Set<String> NEXT_PAGE = Set.of("下一页", "下页", "更多", "more", "next");
    private static final Set<String> PREVIOUS_PAGE = Set.of("上一页", "上页", "prev", "previous");

    private QqSearchIntent() {}

    public static boolean question(String text) {
        return QUESTION.matcher(text).matches() && text.matches(".*(?:搜|找|看|资源|影片|电影|剧|动漫|有没有|有无|《).*")
                && !OPERATION.matcher(text).find() && !text.matches(".*(?:全部|所有|执行|转存).*");
    }

    public static boolean searchable(String text) {
        if (text == null || text.contains("有没有") || text.contains("有无") || text.contains("吗")
                || text.contains("呢") || text.contains("？") || text.contains("?")) return false;
        return text.length() <= 80 && text.matches(".*[\\p{L}\\p{N}].*")
                && !CHAT.matcher(text).matches() && !OPERATION.matcher(text).find()
                && !isCandidateSelection(text) && pageDirection(text) == 0
                && QqResourcePreferenceParser.parse(text, 1, 1) == null
                && !text.matches("(?:搜|找|搜索|转存|执行|想看|我想|(?:请问|为什么|怎么|帮我|麻烦|能不能).*)");
    }

    public static String command(String input) {
        return input == null ? "" : input.replaceFirst("^(?:搜索|搜|找)[\\s　]+", "");
    }

    public static boolean isCandidateSelection(String text) {
        return text != null && CANDIDATE_SELECTION.matcher(text.trim()).matches();
    }

    public static int pageDirection(String text) {
        String normalized = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if (PREVIOUS_PAGE.contains(normalized)) return -1;
        return NEXT_PAGE.contains(normalized) ? 1 : 0;
    }

    public static String title(String text) {
        if (text.startsWith("《") && text.endsWith("》") && text.length() > 2)
            return text.substring(1, text.length() - 1).strip();
        return text;
    }
}
