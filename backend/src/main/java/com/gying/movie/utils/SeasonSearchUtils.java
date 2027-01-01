package com.gying.movie.utils;

import com.gying.movie.entity.MovieMetadata;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SeasonSearchUtils {

    private static final String NUMBER_TOKEN = "[0-9〇零一二两三四五六七八九十]+";
    // Accept attached S02 and standalone S 2, but keep the final s in titles like Cars 2.
    private static final String ENGLISH_SEASON = "(?:season\\s*|(?<![a-z0-9'’])s\\s+|s)";
    private static final Pattern SEASON_SUFFIX = Pattern.compile(
            "^(.*?)(?:第\\s*(" + NUMBER_TOKEN + ")\\s*季|" + ENGLISH_SEASON + "0*([0-9]{1,2}))\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_SEASON = Pattern.compile(
            "第\\s*(" + NUMBER_TOKEN + ")\\s*季|" + ENGLISH_SEASON + "0*([0-9]{1,2})(?![0-9])"
                    + "(?:e\\s*0*[0-9]{1,3}(?![0-9]))?(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VIDEO_EPISODE_SEASON = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])(?:season\\s*0*|s\\s*0*)([0-9]{1,2})"
                    + "(?:[. _-]*e(?:p)?[. _-]*0*[0-9]{1,3})(?![0-9])(?=$|[^a-z0-9])");
    private static final Pattern AUDIO_CHANNEL_METADATA = Pattern.compile(
            "(?i)(?<![a-z0-9])dts(?:[-. _]*(?:hd|ma|hra|es|x))*[-. _]*"
                    + "[0-9]{1,2}(?:\\.[0-9]{1,2}){1,2}(?:ch)?(?=$|[^a-z0-9])");
    private static final Pattern SEASON_RANGE = Pattern.compile(
            "(?:第\\s*)?(" + NUMBER_TOKEN + ")\\s*(?:[-~～至到])\\s*(" + NUMBER_TOKEN + ")\\s*季",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ENGLISH_SEASON_RANGE = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:seasons?\\s*|s)0*([0-9]{1,2})\\s*[-~～至到]\\s*(?:seasons?\\s*|s)?0*([0-9]{1,2})(?![0-9])");
    private static final Pattern COMPLETE_SEASONS = Pattern.compile(
            "全\\s*(" + NUMBER_TOKEN + ")\\s*季",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COUNTED_SEASON_COLLECTION = Pattern.compile(
            "(?<![0-9〇零一二两三四五六七八九十])(" + NUMBER_TOKEN + ")\\s*季\\s*(?:合(?:集|(?![\\p{IsHan}]))|全(?:集|(?![\\p{IsHan}])))",
            Pattern.CASE_INSENSITIVE);
    // English markers may be attached; a title's final "s" before a spaced count is not a marker.
    private static final Pattern ORDINAL_SEASON_PREFIX = Pattern.compile(
            "(?:第|(?<![a-z0-9])(?:seasons?|s))\\s*$|(?:seasons?|s)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern EPISODE_COLLECTION = Pattern.compile(
            "(?:更(?:新)?至\\s*[0-9]+\\s*集|全\\s*[0-9]+\\s*集|[0-9]+\\s*集\\s*全"
                    + "|第?\\s*[0-9]+\\s*(?:[-~～至到])\\s*[0-9]+\\s*集)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPLETE_SERIES_PARTS = Pattern.compile("全\\s*(" + NUMBER_TOKEN + ")\\s*部");
    private static final Pattern SERIES_PART_RANGE = Pattern.compile(
            "(?<![0-9〇零一二两三四五六七八九十])(?:第\\s*)?(" + NUMBER_TOKEN
                    + ")\\s*[-~～至到]\\s*(" + NUMBER_TOKEN + ")\\s*部");
    private static final Pattern MULTIPLE_SEASONS_HINT = Pattern.compile(
            "(?<![0-9〇零一二两三四五六七八九十])(" + NUMBER_TOKEN + ")\\s*季");

    private SeasonSearchUtils() {
    }

    /** TMDB also classifies reality, talk and news programs as TV and often supplies a default season 1. */
    public static boolean isUnseasonedProgram(MovieMetadata movie) {
        if (movie == null || !"tv".equalsIgnoreCase(movie.getCategory())
                || "movie".equalsIgnoreCase(movie.getTmdbType())
                || movie.getSeason() != null && movie.getSeason() != 1
                || hasSeasonMarker(movie.getTitleCn()) || hasSeasonMarker(movie.getTitleEn())) return false;
        return movie.getGenres() != null && movie.getGenres().stream().anyMatch(genre -> genre != null
                && genre.trim().matches("(?i)(?:真人秀|综艺|脱口秀|访谈|新闻|Reality|Talk|Talk Show|News)"));
    }

    public static boolean isUnseasonedSeries(MovieMetadata movie) {
        return movie != null && (movie.getSeason() == null || movie.getSeason() <= 0)
                && !"movie".equalsIgnoreCase(movie.getTmdbType())
                && ("tv".equalsIgnoreCase(movie.getCategory()) || "ac".equalsIgnoreCase(movie.getCategory()))
                && !isUnseasonedProgram(movie);
    }

    public static boolean isSeasonScoped(MovieMetadata movie) {
        return movie != null && movie.getSeason() != null && movie.getSeason() > 0
                && !"movie".equalsIgnoreCase(movie.getTmdbType())
                && ("tv".equalsIgnoreCase(movie.getCategory()) || "ac".equalsIgnoreCase(movie.getCategory()))
                && !isUnseasonedProgram(movie);
    }

    /** A separately titled sequel can use S02 even when the catalogue supplies default season 1. */
    public static Integer independentSequelOrdinal(String title) {
        if (!hasText(title) || hasSeasonMarker(title)) return null;
        Matcher ordinal = Pattern.compile("^第\\s*([二三四五六七八九2-9])\\s*个[\\p{IsHan}]{2,32}$").matcher(title.trim());
        return ordinal.matches() ? parseNumber(ordinal.group(1)) : null;
    }

    /** Source identity only; transfer must still verify actual season/episode and year evidence. */
    public static boolean namesIndependentTarget(String source, String title) {
        if (!hasText(source) || !hasText(title)) return false;
        String expected = independentTitleIdentity(baseTitle(title));
        String observed = independentTitleIdentity(source);
        return expected.length() >= 2 && observed.contains(expected);
    }

    public static boolean hasIndependentTitleConflict(String source, String title) {
        if (!hasText(source) || !hasText(title)) return false;
        String expected = independentTitleIdentity(baseTitle(title));
        String observed = independentTitleIdentity(source);
        int position = observed.indexOf(expected);
        if (expected.length() < 2 || position < 0) return false;
        String tail = observed.substring(position + expected.length());
        return tail.matches("^(?:外传|前传|后传|续篇|续集|番外|特别篇|之[\\p{IsHan}]).*");
    }

    public static String independentTitleIdentity(String value) {
        String normalized = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[\\s\\p{P}\\p{S}]+", "");
        String numbers = "二三四五六七八九";
        for (int n = 2; n <= 9; n++) normalized = normalized.replace("第" + n + "个", "第" + numbers.charAt(n - 2) + "个")
                .replace("第" + n, "第" + numbers.charAt(n - 2));
        return normalized.replaceAll("^第([二三四五六七八九])个", "第$1")
                .replaceAll("第([二三四五六七八九])个(?=[\\p{IsHan}])", "第$1");
    }

    public static SeasonQuery parse(String value) {
        if (!hasText(value)) {
            return null;
        }
        Matcher matcher = SEASON_SUFFIX.matcher(value.trim());
        if (!matcher.matches() || !hasText(matcher.group(1))) {
            return null;
        }
        String token = firstText(matcher.group(2), matcher.group(3));
        Integer season = parseNumber(token);
        if (season == null || season < 1 || season > 99) {
            return null;
        }
        return new SeasonQuery(matcher.group(1).trim(), season);
    }

    public static String baseTitle(String value) {
        SeasonQuery query = parse(value);
        return query == null ? value : query.baseTitle();
    }

    public static List<String> searchVariants(String canonicalTitle, String requestedKeyword) {
        Set<String> variants = new LinkedHashSet<>();
        SeasonQuery query = parse(requestedKeyword);
        if (query == null) {
            add(variants, requestedKeyword);
            return List.copyOf(variants);
        }

        String title = hasText(canonicalTitle) ? baseTitle(canonicalTitle).trim() : query.baseTitle();
        add(variants, requestedKeyword);
        add(variants, title + " 第" + query.season() + "季");
        add(variants, title + query.season());
        add(variants, title + " S" + String.format("%02d", query.season()));
        return List.copyOf(variants);
    }

    public static String seasonQualifiedTitle(String title, int season) {
        if (!hasText(title) || season < 1 || season > 99) {
            return title;
        }
        SeasonQuery parsed = parse(title);
        String base = parsed == null ? title.trim() : parsed.baseTitle();
        return base + " " + seasonLabel(season);
    }

    public static String seasonLabel(int season) {
        return season < 1 || season > 99 ? "" : "\u7b2c" + season + "\u5b63";
    }

    public static boolean explicitlyMatchesSeason(String value, int season) {
        if (!hasText(value) || season < 1 || season > 99) {
            return false;
        }
        Matcher matcher = EXPLICIT_SEASON.matcher(explicitSeasonEvidence(value));
        while (matcher.find()) {
            Integer candidate = parseNumber(firstText(matcher.group(1), matcher.group(2)));
            if (candidate != null && candidate == season) {
                return true;
            }
        }
        return false;
    }

    /** Returns the explicit SxxEyy season in a video filename, or null when it is absent/ambiguous. */
    public static Integer explicitVideoSeason(String value) {
        if (!hasText(value)) return null;
        Matcher matcher = VIDEO_EPISODE_SEASON.matcher(value);
        Integer found = null;
        while (matcher.find()) {
            try {
                int season = Integer.parseInt(matcher.group(1));
                if (season < 1 || season > 99 || found != null && found != season) return null;
                found = season;
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        return found;
    }

    public static boolean matchesSeasonDirectory(String directoryName, String seriesTitle, int season) {
        if (explicitlyMatchesSeason(directoryName, season)) {
            return true;
        }
        if (!hasText(directoryName) || !hasText(seriesTitle) || season < 1 || season > 99) {
            return false;
        }

        String baseTitle = seasonBaseTitle(seriesTitle, season);
        String titleAnchor = containsHan(baseTitle) ? hanAndDigits(baseTitle) : compact(baseTitle);
        String directory = containsHan(titleAnchor) ? hanAndDigits(directoryName) : compact(directoryName);
        if (!hasText(titleAnchor) || !hasText(directory)) {
            return false;
        }
        return directory.matches(".*" + Pattern.quote(titleAnchor) + "0*" + season + "$");
    }

    public static boolean hasSeasonCollection(String value) {
        return hasText(value)
                && (SEASON_RANGE.matcher(value).find() || ENGLISH_SEASON_RANGE.matcher(value).find()
                        || COMPLETE_SEASONS.matcher(value).find() || hasCountedSeasonCollection(value));
    }

    private static boolean hasCountedSeasonCollection(String value) {
        Matcher matcher = COUNTED_SEASON_COLLECTION.matcher(value);
        while (matcher.find()) {
            if (countedSeasonCount(value, matcher) != null) return true;
        }
        return false;
    }

    private static Integer countedSeasonCount(String value, Matcher matcher) {
        Integer count = parseNumber(matcher.group(1));
        if (count == null || count < 1 || count > 99
                || ORDINAL_SEASON_PREFIX.matcher(value.substring(0, matcher.start())).find()) return null;
        // "2-5季合集" advertises seasons 2 through 5; its end is not a five-season count.
        for (Pattern pattern : List.of(SEASON_RANGE, ENGLISH_SEASON_RANGE)) {
            Matcher range = pattern.matcher(value);
            while (range.find()) {
                if (range.start() <= matcher.start() && matcher.start() < range.end()) return null;
            }
        }
        return count;
    }

    /** A source title explicitly advertises a whole-series or multi-season set. */
    public static boolean isCollectionResource(String value) {
        return hasText(value) && (hasSeasonCollection(value)
                || Pattern.compile("(?:合集|全季|全集|多季|全\\s*[0-9]+\\s*季|[0-9]+\\s*[-~至到]\\s*[0-9]+\\s*季)", Pattern.CASE_INSENSITIVE)
                        .matcher(value).find());
    }

    /** New series wording requires a complete directory proof; it never enters the legacy collection bypass. */
    public static boolean requiresSeriesCollectionVerification(String value) {
        if (!hasText(value)) return false;
        if (!seriesCollectionSeasons(value).isEmpty()) return true;
        if (isCollectionResource(value)) return false;
        Matcher matcher = MULTIPLE_SEASONS_HINT.matcher(value);
        while (matcher.find()) {
            Integer count = parseNumber(matcher.group(1));
            if (count != null && count >= 2 && count <= 99
                    && !ORDINAL_SEASON_PREFIX.matcher(value.substring(0, matcher.start())).find()) return true;
        }
        return false;
    }

    /** Only explicit complete part counts/ranges advertise coverage. A bare "两季" does not mean seasons 1-2. */
    public static Set<Integer> seriesCollectionSeasons(String value) {
        Set<Integer> seasons = new java.util.TreeSet<>();
        if (!hasText(value)) return seasons;
        Matcher complete = COMPLETE_SERIES_PARTS.matcher(value);
        while (complete.find()) {
            Integer count = parseNumber(complete.group(1));
            if (count != null && count >= 2 && count <= 99) addSeasonRange(seasons, 1, count);
        }
        Matcher range = SERIES_PART_RANGE.matcher(value);
        while (range.find()) {
            Integer first = parseNumber(range.group(1));
            Integer last = parseNumber(range.group(2));
            if (first != null && last != null && last > first) addSeasonRange(seasons, first, last);
        }
        return seasons;
    }

    public static boolean canUseRootForFirstSeason(String value) {
        return hasText(value)
                && !hasSeasonMarker(value)
                && EPISODE_COLLECTION.matcher(value).find()
                && (value.contains("合集")
                        || value.contains("全集")
                        || value.contains("更至")
                        || value.contains("更新至")
                        || value.contains("集全"));
    }

    public static String subdirectoryPattern(int season) {
        if (season < 1 || season > 99) {
            return "";
        }
        String number = String.valueOf(season);
        String chinese = chineseNumber(season);
        return "(?i)(?:^|[^0-9])(?:" + ENGLISH_SEASON + "0*" + number
                + "|\u7b2c\\s*(?:" + number + "|" + chinese + ")\\s*\u5b63)(?:[^0-9]|$)";
    }

    /** Explicit advertised coverage only; an unspecified "全集" never invents seasons. */
    public static Set<Integer> collectionSeasons(String title) {
        Set<Integer> seasons = new java.util.TreeSet<>();
        if (!hasText(title)) return seasons;
        for (Pattern pattern : List.of(SEASON_RANGE, ENGLISH_SEASON_RANGE)) {
            Matcher matcher = pattern.matcher(title);
            while (matcher.find()) addSeasonRange(seasons, parseNumber(matcher.group(1)), parseNumber(matcher.group(2)));
        }
        Matcher complete = COMPLETE_SEASONS.matcher(title);
        while (complete.find()) addSeasonRange(seasons, 1, parseNumber(complete.group(1)));
        Matcher counted = COUNTED_SEASON_COLLECTION.matcher(title);
        while (counted.find()) addSeasonRange(seasons, 1, countedSeasonCount(title, counted));
        return seasons;
    }

    private static void addSeasonRange(Set<Integer> seasons, Integer start, Integer end) {
        if (start == null || end == null || start < 1 || end < start || end > 99) return;
        for (int season = start; season <= end; season++) seasons.add(season);
    }

    public static String collectionLabel(String title) {
        Set<Integer> seasons = collectionSeasons(title);
        if (seasons.isEmpty()) return isCollectionResource(title) ? "合集" : "";
        List<Integer> ordered = seasons.stream().sorted().toList();
        String range = ordered.size() == ordered.get(ordered.size() - 1) - ordered.get(0) + 1
                ? ordered.get(0) + (ordered.size() > 1 ? "-" + ordered.get(ordered.size() - 1) : "")
                : ordered.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining("、"));
        return "第" + range + "季合集";
    }

    public static boolean coversSeason(String resourceTitle, int season) {
        if (!hasText(resourceTitle) || season < 1 || season > 99) {
            return false;
        }

        if (collectionSeasons(resourceTitle).contains(season)) return true;
        Matcher rangeMatcher = SEASON_RANGE.matcher(resourceTitle);
        while (rangeMatcher.find()) {
            Integer start = parseNumber(rangeMatcher.group(1));
            Integer end = parseNumber(rangeMatcher.group(2));
            if (start != null && end != null
                    && season >= Math.min(start, end)
                    && season <= Math.max(start, end)) {
                return true;
            }
        }

        Matcher completeMatcher = COMPLETE_SEASONS.matcher(resourceTitle);
        while (completeMatcher.find()) {
            Integer end = parseNumber(completeMatcher.group(1));
            if (end != null && season <= end) {
                return true;
            }
        }

        Matcher seasonMatcher = EXPLICIT_SEASON.matcher(explicitSeasonEvidence(resourceTitle));
        while (seasonMatcher.find()) {
            Integer candidate = parseNumber(firstText(seasonMatcher.group(1), seasonMatcher.group(2)));
            if (candidate != null && candidate == season) {
                return true;
            }
        }
        return false;
    }

    public static boolean matchesRequestedSeason(String resourceTitle, String requestedKeyword) {
        SeasonQuery requested = parse(requestedKeyword);
        if (requested == null) {
            return true;
        }
        if (!hasText(resourceTitle)) {
            return false;
        }

        if (hasSeasonMarker(resourceTitle)) {
            return coversSeason(resourceTitle, requested.season());
        }

        String compactTitle = compact(resourceTitle);
        String compactBase = compact(requested.baseTitle());
        return hasText(compactBase) && compactTitle.contains(compactBase + requested.season());
    }

    public static boolean hasSeasonMarker(String value) {
        if (!hasText(value)) {
            return false;
        }
        return hasSeasonCollection(value) || EXPLICIT_SEASON.matcher(explicitSeasonEvidence(value)).find();
    }

    private static String explicitSeasonEvidence(String value) {
        return AUDIO_CHANNEL_METADATA.matcher(value).replaceAll(" ");
    }

    private static String chineseNumber(int value) {
        String[] digits = {"\u96f6", "\u4e00", "\u4e8c", "\u4e09", "\u56db", "\u4e94", "\u516d", "\u4e03", "\u516b", "\u4e5d"};
        if (value < 10) {
            return digits[value];
        }
        int tens = value / 10;
        int units = value % 10;
        String prefix = tens == 1 ? "" : digits[tens];
        return prefix + "\u5341" + (units == 0 ? "" : digits[units]);
    }

    private static Integer parseNumber(String value) {
        if (!hasText(value)) {
            return null;
        }
        String token = value.trim().replace('〇', '零').replace('两', '二');
        if (token.matches("[0-9]+")) {
            try {
                return Integer.parseInt(token);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        int tenIndex = token.indexOf('十');
        if (tenIndex >= 0) {
            int tens = tenIndex == 0 ? 1 : digit(token.charAt(tenIndex - 1));
            int units = tenIndex + 1 >= token.length() ? 0 : digit(token.charAt(tenIndex + 1));
            return tens < 0 || units < 0 ? null : tens * 10 + units;
        }
        return token.length() == 1 ? nullableDigit(token.charAt(0)) : null;
    }

    private static Integer nullableDigit(char value) {
        int result = digit(value);
        return result < 0 ? null : result;
    }

    private static int digit(char value) {
        return switch (value) {
            case '零' -> 0;
            case '一' -> 1;
            case '二' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    private static String compact(String value) {
        return hasText(value)
                ? value.toLowerCase().replaceAll("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]+", "")
                : "";
    }

    private static String seasonBaseTitle(String value, int season) {
        SeasonQuery parsed = parse(value);
        if (parsed != null && parsed.season() == season) {
            return parsed.baseTitle();
        }
        Matcher suffix = Pattern.compile("(?<![0-9])0*" + season + "\\s*$").matcher(value.trim());
        return suffix.find() && hasText(value.substring(0, suffix.start()))
                ? value.substring(0, suffix.start()).trim()
                : value.trim();
    }

    private static boolean containsHan(String value) {
        return hasText(value) && value.codePoints().anyMatch(codePoint ->
                Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
    }

    private static String hanAndDigits(String value) {
        return hasText(value) ? value.replaceAll("[^\\p{IsHan}0-9]", "") : "";
    }

    private static void add(Set<String> values, String value) {
        if (hasText(value)) {
            values.add(value.trim());
        }
    }

    private static String firstText(String... values) {
        if (values != null) {
            for (String value : values) {
                if (hasText(value)) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public record SeasonQuery(String baseTitle, int season) {
    }
}
