package com.gying.movie.utils;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Full-title alignment only; spelling recognition never selects a collection or transfer scope. */
public final class ObfuscatedTitleMatcher {
    private static final Map<Character, List<String>> PARTS = Map.ofEntries(
        Map.entry('明', List.of("日月")), Map.entry('林', List.of("木木")), Map.entry('森', List.of("木木木")),
        Map.entry('休', List.of("亻木")), Map.entry('好', List.of("女子")), Map.entry('海', List.of("氵每")),
        Map.entry('河', List.of("氵可")), Map.entry('湖', List.of("氵胡")), Map.entry('江', List.of("氵工")),
        Map.entry('说', List.of("讠兑")), Map.entry('诞', List.of("讠延")), Map.entry('语', List.of("讠吾")),
        Map.entry('召', List.of("刀口")), Map.entry('暗', List.of("日音")), Map.entry('师', List.of("丿丨一巾")),
        Map.entry('部', List.of("咅阝")), Map.entry('门', List.of("丶丨𠃍")), Map.entry('爱', List.of("爫冖友")),
        Map.entry('恋', List.of("亦心")), Map.entry('清', List.of("氵青")), Map.entry('情', List.of("忄青")),
        Map.entry('晴', List.of("日青")), Map.entry('请', List.of("讠青")), Map.entry('信', List.of("亻言")),
        Map.entry('侠', List.of("亻夹")), Map.entry('神', List.of("礻申")), Map.entry('仙', List.of("亻山")),
        Map.entry('影', List.of("景彡")), Map.entry('梦', List.of("林夕")), Map.entry('新', List.of("亲斤")),
        Map.entry('战', List.of("占戈")), Map.entry('男', List.of("田力")), Map.entry('怒', List.of("奴心")),
        Map.entry('想', List.of("相心")), Map.entry('忍', List.of("刃心")), Map.entry('思', List.of("田心")),
        Map.entry('体', List.of("亻本")), Map.entry('你', List.of("亻尔")), Map.entry('他', List.of("亻也")),
        Map.entry('她', List.of("女也")), Map.entry('松', List.of("木公")), Map.entry('桥', List.of("木乔")),
        Map.entry('旷', List.of("日广")), Map.entry('野', List.of("里予")), Map.entry('地', List.of("土也")),
        Map.entry('加', List.of("力口")), Map.entry('仇', List.of("亻九")), Map.entry('联', List.of("耳关")),
        Map.entry('盟', List.of("明皿", "日月皿")), Map.entry('城', List.of("土成")), Map.entry('时', List.of("日寸")),
        Map.entry('间', List.of("门日")), Map.entry('国', List.of("囗玉")), Map.entry('红', List.of("纟工")),
        Map.entry('绝', List.of("纟色")), Map.entry('记', List.of("讠己")), Map.entry('话', List.of("讠舌")),
        Map.entry('许', List.of("讠午")), Map.entry('谁', List.of("讠隹")), Map.entry('法', List.of("氵去")),
        Map.entry('波', List.of("氵皮")), Map.entry('洋', List.of("氵羊")), Map.entry('活', List.of("氵舌")),
        Map.entry('铁', List.of("钅失")), Map.entry('银', List.of("钅艮")), Map.entry('灯', List.of("火丁")),
        Map.entry('烧', List.of("火尧")), Map.entry('伙', List.of("亻火")), Map.entry('伴', List.of("亻半")),
        Map.entry('住', List.of("亻主")), Map.entry('位', List.of("亻立")), Map.entry('作', List.of("亻乍")),
        Map.entry('传', List.of("亻专")), Map.entry('机', List.of("木几")), Map.entry('村', List.of("木寸")),
        Map.entry('极', List.of("木及")), Map.entry('权', List.of("木又")), Map.entry('校', List.of("木交")),
        Map.entry('根', List.of("木艮")), Map.entry('格', List.of("木各")), Map.entry('桃', List.of("木兆")),
        Map.entry('枪', List.of("木仓")), Map.entry('动', List.of("云力")), Map.entry('助', List.of("且力")),
        Map.entry('功', List.of("工力")), Map.entry('化', List.of("亻匕")), Map.entry('切', List.of("七刀")),
        Map.entry('别', List.of("另刂")), Map.entry('利', List.of("禾刂")), Map.entry('剑', List.of("佥刂")),
        Map.entry('吃', List.of("口乞")), Map.entry('叫', List.of("口丩")), Map.entry('听', List.of("口斤")),
        Map.entry('味', List.of("口未")), Map.entry('和', List.of("禾口")), Map.entry('唱', List.of("口昌")),
        Map.entry('回', List.of("囗口")), Map.entry('因', List.of("囗大")), Map.entry('团', List.of("囗才")),
        Map.entry('园', List.of("囗元")), Map.entry('围', List.of("囗韦")), Map.entry('坏', List.of("土不")),
        Map.entry('块', List.of("土夬")), Map.entry('坡', List.of("土皮")), Map.entry('境', List.of("土竟")),
        Map.entry('增', List.of("土曾")), Map.entry('如', List.of("女口")), Map.entry('妹', List.of("女未")),
        Map.entry('姐', List.of("女且")), Map.entry('始', List.of("女台")), Map.entry('姑', List.of("女古")),
        Map.entry('婚', List.of("女昏")), Map.entry('妈', List.of("女马")), Map.entry('孩', List.of("子亥")),
        Map.entry('孙', List.of("子小")), Map.entry('晚', List.of("日免")), Map.entry('昨', List.of("日乍")),
        Map.entry('晓', List.of("日尧")), Map.entry('暖', List.of("日爰")), Map.entry('映', List.of("日央")),
        Map.entry('昭', List.of("日召")));
    private static final Map<String, String> IDEOGRAPHS = Map.ofEntries(
        Map.entry("🉐", "得"), Map.entry("🉑", "可"), Map.entry("㊙", "秘"), Map.entry("㊗", "祝"),
        Map.entry("🈴", "合"), Map.entry("🈵", "满"), Map.entry("🈹", "割"), Map.entry("🈲", "禁"),
        Map.entry("🈶", "有"), Map.entry("🈚", "无"), Map.entry("🈸", "申"), Map.entry("🈺", "营"),
        Map.entry("🈷", "月"), Map.entry("🈳", "空"), Map.entry("🈯", "指"), Map.entry("🆚", "vs"));
    private static final Pattern METADATA = Pattern.compile("(?i)(?:[\\[(（【]?(?:18|19|20)\\d{2}[\\])）】]?|\\b(?:1080p|2160p|720p|4k|8k|bluray|web-dl|webdl|hdtv|remux)\\b)");
    private static final Pattern SORTING_INITIAL = Pattern.compile("(?i)^([a-z])(?:[\\s\\p{P}\\p{S}]+(.+)|([\\p{IsHan}].*))$");
    private static final Pattern COLLECTION_TAIL = Pattern.compile(
        "(?i)(?:合集|全集|全\\s*[0-9一二两三四五六七八九十]+\\s*部|[0-9一二三四五六七八九十]+\\s*[-~至到]\\s*[0-9一二三四五六七八九十]+\\s*部|collection).*$");
    private static final Pattern INSTALLMENT_NOISE = Pattern.compile(
        "(?i)(?:\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$|(?:18|19|20)\\d{2}|2160p|1080[pi]|720p|4k|8k|remux|uhd|bluray|web[._ -]*dl|web[._ -]*rip|hdr10\\+?|hdr|sdr|dv|hevc|avc|h[._ -]?26[45]|x26[45]|aac|ddp?5?\\.?1?|dts|atmos|tc版?|ts版?|cam版?|v[0-9]|枪版|抢先版?|尝鲜版?|仅供尝鲜|先行版?|公映版?|中文字幕|中英双字|中英字幕|中字|国语|粤语|双语|高码|高清|超清)");
    private ObfuscatedTitleMatcher() { }

    public static String normalizeIdeographs(String value) {
        if (value == null || value.isEmpty()) return value;
        String normalized = value;
        for (var entry : IDEOGRAPHS.entrySet()) {
            if (normalized.contains(entry.getKey())) normalized = normalized.replace(entry.getKey(), entry.getValue());
        }
        return normalized;
    }

    public static boolean matches(String name, String title) {
        if (name == null || title == null || name.length()>180 || title.length()>80) return false;
        String expected=compact(title);
        int count=(int) expected.codePoints().filter(c -> Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN).count();
        if (count<4) return false;
        String spelling = METADATA.matcher(name).replaceAll("").trim();
        if (alignFull(compact(spelling), expected, Math.max(3, (count + 1) / 2))) return true;
        // Some catalogs prepend the title's sorting initial, e.g. "H 黑暗…", "K【日广…】", "H后会YQ".
        String stripped = stripSortingInitial(spelling, expected);
        return stripped != null && alignFull(compact(stripped), expected, Math.max(3, (count + 1) / 2));
    }
    /** Exact syllable-by-syllable alignment for a scoped directory, with literal Chinese anchors. */
    public static boolean matchesMixedSpelling(String name, String title) {
        if (name == null || title == null || name.length() > 180 || title.length() > 48) return false;
        String expected = compact(title);
        int[] characters = expected.codePoints().toArray();
        if (characters.length < 3 || characters.length > 24
                || Arrays.stream(characters).anyMatch(cp -> Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN)) return false;
        if (alignMixed(compact(name), characters)) return true;
        String stripped = stripSortingInitial(name.trim(), expected);
        return stripped != null && alignMixed(compact(stripped), characters);
    }

    /** Franchise collection header alignment (e.g. "F 复 仇 .Z L M 全4部" -> "复仇者联盟"). */
    public static boolean matchesFranchiseCollectionTitle(String name, String stem) {
        if (name == null || stem == null || name.length() > 180 || stem.length() > 60) return false;
        String expected = compact(stem).replaceFirst("[0-9]{1,2}$", "");
        int count = (int) expected.codePoints().filter(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN).count();
        if (count < 4 || count != expected.codePoints().count()) return false;
        String prefix = COLLECTION_TAIL.matcher(name).replaceFirst("").trim();
        prefix = METADATA.matcher(prefix).replaceAll("").trim();
        if (prefix.isBlank()) return false;
        if (alignFull(compact(prefix), expected, 1)) return true;
        String stripped = stripSortingInitial(prefix, expected);
        return stripped != null && alignFull(compact(stripped), expected, 1);
    }

    /** Franchise installment abbreviation inside a verified franchise collection (e.g. "F-妇·联·5", "复联5", "FCZLM5"). */
    public static boolean matchesInstallmentAbbreviation(String name, String titleCn, int installment) {
        if (name == null || titleCn == null || installment < 2 || installment > 99 || name.length() > 220) return false;
        String stem = compact(titleCn).replaceFirst("[0-9]{1,2}$", "");
        int[] stemChars = stem.codePoints().toArray();
        if (stemChars.length < 4 || stemChars.length > 24
                || Arrays.stream(stemChars).anyMatch(cp -> Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN)) return false;
        List<String> syllables = new ArrayList<>(stemChars.length);
        StringBuilder initials = new StringBuilder();
        for (int cp : stemChars) {
            String syllable = compact(IcuPool.toPinyin(new String(Character.toChars(cp))));
            if (!syllable.matches("[a-z]+")) return false;
            syllables.add(syllable);
            initials.append(syllable.charAt(0));
        }
        String cleaned = INSTALLMENT_NOISE.matcher(normalizeIdeographs(name)).replaceAll(" ").trim();
        if (cleaned.isBlank()) return false;
        if (matchesInstallmentCandidate(cleaned, syllables, initials.toString(), installment)) return true;
        String stripped = stripSortingInitial(cleaned, stem);
        if (stripped != null && matchesInstallmentCandidate(stripped, syllables, initials.toString(), installment)) return true;
        for (String token : cleaned.split("[\\s._\\-/|【】\\[\\]()（）]+")) {
            if (token.isBlank()) continue;
            if (matchesInstallmentCandidate(token, syllables, initials.toString(), installment)) return true;
            String tokenStripped = stripSortingInitial(token, stem);
            if (tokenStripped != null && matchesInstallmentCandidate(tokenStripped, syllables, initials.toString(), installment)) return true;
        }
        return false;
    }

    private static boolean matchesInstallmentCandidate(String raw, List<String> syllables, String initials, int installment) {
        String candidate = compact(raw);
        String suffix = String.valueOf(installment);
        if (!candidate.endsWith(suffix)) return false;
        String head = candidate.substring(0, candidate.length() - suffix.length());
        if (head.isEmpty() || Character.isDigit(head.charAt(head.length() - 1))) return false;
        if (head.equals(initials)) return true;
        int[] headChars = head.codePoints().toArray();
        if (headChars.length < 2 || headChars.length > syllables.size()
                || Arrays.stream(headChars).anyMatch(cp -> Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN)) return false;
        String firstSyllable = compact(IcuPool.toPinyin(new String(Character.toChars(headChars[0]))));
        if (!firstSyllable.equals(syllables.get(0))) return false;
        int cursor = 1;
        for (int index = 1; index < headChars.length; index++) {
            String syllable = compact(IcuPool.toPinyin(new String(Character.toChars(headChars[index]))));
            int found = -1;
            for (int pos = cursor; pos < syllables.size(); pos++) {
                if (syllables.get(pos).equals(syllable)) { found = pos; break; }
            }
            if (found < 0) return false;
            cursor = found + 1;
        }
        return true;
    }

    private static String stripSortingInitial(String value, String expected) {
        if (value == null || value.isEmpty() || expected.isEmpty()) return null;
        var matcher = SORTING_INITIAL.matcher(value);
        if (!matcher.matches()) return null;
        String rest = matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
        if (rest == null || rest.isBlank()) return null;
        String first = new String(Character.toChars(expected.codePointAt(0)));
        String syllable = compact(IcuPool.toPinyin(first));
        return syllable.startsWith(matcher.group(1).toLowerCase(Locale.ROOT)) ? rest : null;
    }

    private static boolean alignFull(String candidate, String expected, int minAnchors) {
        if (candidate.isBlank() || candidate.length() > 160) return false;
        Map<Integer, Integer> positions = new HashMap<>(); positions.put(0, 0);
        for (int offset = 0; offset < expected.length();) {
            int cp = expected.codePointAt(offset); String literal = new String(Character.toChars(cp)); offset += Character.charCount(cp);
            boolean han = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
            Map<String, Integer> variants = new LinkedHashMap<>(); variants.put(literal, han ? 1 : 0);
            if (han) {
                String syllable = compact(IcuPool.toPinyin(literal));
                if (syllable.matches("[a-z]+")) { variants.put(syllable, 0); variants.put(syllable.substring(0, 1), 0); }
                if (cp <= Character.MAX_VALUE) for (String part : PARTS.getOrDefault((char) cp, List.of())) variants.put(compact(part), 1);
            }
            Map<Integer, Integer> next = new HashMap<>();
            for (var entry : positions.entrySet()) for (var variant : variants.entrySet())
                if (candidate.startsWith(variant.getKey(), entry.getKey())) next.merge(entry.getKey() + variant.getKey().length(), entry.getValue() + variant.getValue(), Math::max);
            positions = next;
            if (positions.isEmpty()) return false;
        }
        return positions.getOrDefault(candidate.length(), 0) >= minAnchors;
    }

    private static boolean alignMixed(String candidate, int[] characters) {
        if (!candidate.matches("[\\p{IsHan}a-z]+") || !candidate.matches(".*[a-z].*")) return false;
        long anchors = candidate.codePoints().filter(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN).count();
        if (anchors < 2 || anchors * 2 < characters.length || anchors >= characters.length) return false;
        Map<Integer, Integer> positions = new HashMap<>();
        positions.put(0, 0);
        for (int cp : characters) {
            String literal = new String(Character.toChars(cp));
            String syllable = compact(IcuPool.toPinyin(literal));
            Map<String, Integer> variants = new LinkedHashMap<>();
            variants.put(literal, 1);
            if (syllable.matches("[a-z]{1,8}")) {
                variants.put(syllable, 0);
                variants.put(syllable.substring(0, 1), 0);
            }
            Map<Integer, Integer> next = new HashMap<>();
            for (var position : positions.entrySet()) for (var variant : variants.entrySet()) {
                if (candidate.startsWith(variant.getKey(), position.getKey())) next.merge(
                        position.getKey() + variant.getKey().length(), position.getValue() + variant.getValue(), Math::max);
            }
            if (next.isEmpty()) return false;
            positions = next;
        }
        return positions.getOrDefault(candidate.length(), 0) >= Math.max(2, (characters.length + 1) / 2);
    }

    private static String compact(String value) {
        return IcuPool.toSimplified(Normalizer.normalize(normalizeIdeographs(value), Normalizer.Form.NFKC))
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]", "");
    }
}
