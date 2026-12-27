package com.gying.movie.client;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Applies the same document selection to the actual paths on both drives. */
public record MaterialFiles(String category, String query, String blocked, long deadline) {
    public record Entry(String path, boolean directory, long size) {}
    public record Plan(Map<String, String> selection, List<Entry> entries) {}
    private static final Pattern DOCUMENT = Pattern.compile("(?i).+\\.(pdf|epub|mobi|azw3|txt|docx?|pptx?|xlsx?|md|rtf|odt|ods|odp)$");
    private static final Pattern BOOK = Pattern.compile("(?i).+\\.(pdf|epub|mobi|azw3|txt)$");
    private static final Pattern JUNK = Pattern.compile("(?i)https?[:：]|www\\.|magnet:|提取码|分享码|加群|微信|二维码|泄题|包过|[<>@]|\\p{Cf}|关注公众号|扫码|加我好友");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])");

    public static boolean unsafe(String value) {
        return JUNK.matcher(value).find();
    }

    public static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    void checkBudget(int directories) {
        if (System.currentTimeMillis() >= deadline || directories >= 16) throw new IllegalStateException("MATERIAL_SCAN_LIMIT");
    }

    boolean acceptDirectory(String path) {
        if (unsafe(path)) return false;
        for (String name : path.split("/", -1)) {
            if (!QuarkQqFilePlan.permitted(name, true, blocked, false)) return false;
        }
        return true;
    }

    boolean accept(String path, long size) {
        checkBudget(0);
        if (size <= 0 || !acceptDirectory(path)) return false;
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (!("电子书".equals(category) ? BOOK : DOCUMENT).matcher(name).matches()) return false;
        String normalized = compact(path);
        for (String word : query.split("[\\s　]+")) {
            if (!normalized.contains(compact(word))) return false;
        }
        var requested = YEAR.matcher(query);
        if (requested.find()) {
            String year = requested.group();
            var fileYear = YEAR.matcher(name);
            if (fileYear.find() && !fileYear.group().equals(year)) return false;
        }
        return true;
    }
}
