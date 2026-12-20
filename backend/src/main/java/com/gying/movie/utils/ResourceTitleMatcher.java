package com.gying.movie.utils;

import com.gying.movie.entity.MovieMetadata;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ResourceTitleMatcher {

    private static final Pattern INTRO_MARKER = Pattern.compile(
            "(?:\\r?\\n|📜\\s*介绍|[【\\[]?简介[】\\]]?\\s*[：:]|[【\\[]?介绍[】\\]]?\\s*[：:])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_NUMBER = Pattern.compile("([0-9]+)$");
    private static final Pattern RESOURCE_METADATA_MARKER = Pattern.compile(
            "\\s*(?:[\\[【]|(?=\\d+\\s*[~\\-至到]\\s*\\d+\\s*季))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RESOURCE_YEAR = Pattern.compile(
            "(?<![a-zA-Z0-9])(?:18|19|20)[0-9]{2}(?![a-zA-Z0-9])");
    private static final Pattern TELEVISION_RESOURCE = Pattern.compile(
            "(?i)(?:[0-9零〇一二两三四五六七八九十]+\\s*季|全季|多季|"
                    + "(?:^|[\\s\\[【#])(?:电视剧|剧集|美剧|英剧|韩剧|日剧|tv\\s*series|television\\s*series)"
                    + "(?=$|[\\s\\]】：:]))");
    private static final Pattern MOVIE_COLLECTION_RESOURCE = Pattern.compile("(?i)(?:合集|全集|\\bcollection\\b)");

    private ResourceTitleMatcher() {
    }

    public static boolean isRelevant(MovieMetadata movie, String resourceTitle, String keyword) {
        String normalizedResourceTitle = normalizeTitle(extractHeadline(resourceTitle));
        String normalizedResourceCoreTitle = normalizeTitle(extractResourceCoreTitle(resourceTitle));
        if (!hasText(normalizedResourceTitle) || movie == null) {
            return false;
        }
        if (SeasonSearchUtils.isUnseasonedProgram(movie)
                && !isCompatibleSeasonResource(movie, resourceTitle)) return false;

        boolean seasonAware = isSeasonAware(movie);
        SeasonSearchUtils.SeasonQuery requestedSeason = seasonAware
                ? SeasonSearchUtils.parse(keyword)
                : null;
        SeasonSearchUtils.SeasonQuery titleSeason = seasonAware
                ? SeasonSearchUtils.parse(movie.getTitleCn())
                : null;
        Integer movieSeason = movie.getSeason() != null
                && seasonAware ? movie.getSeason()
                : titleSeason == null ? null : titleSeason.season();
        if (requestedSeason != null && movieSeason != null
                && movieSeason != requestedSeason.season()) {
            return false;
        }
        int targetSeason = requestedSeason != null
                ? requestedSeason.season()
                : movieSeason == null ? 0 : movieSeason;
        if (!isCompatibleSeasonResource(movie, resourceTitle, targetSeason)) {
            return false;
        }

        String normalizedKeyword = normalizeTitle(keyword);
        String sequelNumber = trailingNumber(normalizedKeyword);
        if (hasText(sequelNumber)
                && !containsSequencedTitle(normalizedResourceTitle, normalizedKeyword, sequelNumber)) {
            return false;
        }

        Set<String> expectedTitles = new LinkedHashSet<>();
        addCandidate(expectedTitles, normalizedKeyword);
        if (requestedSeason != null) {
            addCandidate(expectedTitles, normalizeTitle(requestedSeason.baseTitle()));
        }
        addCandidate(expectedTitles, normalizeTitle(movie.getTitleCn()));
        for (String englishTitle : splitEnglishTitles(movie.getTitleEn())) {
            addCandidate(expectedTitles, normalizeTitle(englishTitle));
        }
        addCandidate(expectedTitles, normalizeTitle(movie.getSeriesName()));
        for (String alias : splitAliases(movie.getAliases())) {
            addCandidate(expectedTitles, normalizeTitle(alias));
        }
        for (String expected : expectedTitles) {
            if (ObfuscatedTitleMatcher.matches(extractHeadline(resourceTitle), expected)) return true;
            if (expected.length() >= 2 && normalizedResourceTitle.contains(expected)) {
                return true;
            }
            if (normalizedResourceTitle.length() >= 4 && expected.contains(normalizedResourceTitle)) {
                return true;
            }
            if (normalizedResourceCoreTitle.length() >= 4 && expected.contains(normalizedResourceCoreTitle)) {
                return true;
            }
        }
        return false;
    }

    /** Also checks cached QQ candidates, which were discovered before the current matching rules. */
    public static boolean isCompatibleSeasonResource(MovieMetadata movie, String resourceTitle) {
        if (isMovieTarget(movie)) return isCompatibleMovieResource(movie, resourceTitle);
        if (SeasonSearchUtils.isUnseasonedProgram(movie)) {
            if (SeasonSearchUtils.hasSeasonMarker(resourceTitle)
                    || SeasonSearchUtils.requiresSeriesCollectionVerification(resourceTitle)) return false;
            Integer sourceYear = resourceYear(movie, resourceTitle);
            return movie.getYear() == null || sourceYear == null || movie.getYear().equals(sourceYear);
        }
        if (!isSeasonAware(movie)) return true;
        SeasonSearchUtils.SeasonQuery titleSeason = SeasonSearchUtils.parse(movie.getTitleCn());
        int season = movie.getSeason() != null ? movie.getSeason()
                : titleSeason == null ? 0 : titleSeason.season();
        return isCompatibleSeasonResource(movie, resourceTitle, season);
    }

    private static boolean isCompatibleSeasonResource(MovieMetadata movie, String resourceTitle, int season) {
        if (isMovieTarget(movie)) return isCompatibleMovieResource(movie, resourceTitle);
        if (season > 0 && SeasonSearchUtils.hasSeasonMarker(resourceTitle)
                && !SeasonSearchUtils.coversSeason(resourceTitle, season)) {
            Integer ordinal = season == 1 ? SeasonSearchUtils.independentSequelOrdinal(movie.getTitleCn()) : null;
            if (ordinal == null || movie.getYear() == null || !movie.getYear().equals(resourceYear(movie, resourceTitle))
                    || !SeasonSearchUtils.namesIndependentTarget(extractHeadline(resourceTitle), movie.getTitleCn())
                    || !SeasonSearchUtils.coversSeason(resourceTitle, ordinal)) return false;
        }
        if (season != 1 || movie.getYear() == null) return true;
        Integer sourceYear = resourceYear(movie, resourceTitle);
        if (sourceYear == null || movie.getYear().equals(sourceYear)) return true;
        // Explicit series sets can use the latest part's year; their scope is verified before transfer.
        return SeasonSearchUtils.isCollectionResource(resourceTitle)
                || SeasonSearchUtils.seriesCollectionSeasons(resourceTitle).contains(season);
    }

    /** A legacy season=1 does not make an explicitly identified movie a television series. */
    public static boolean isMovieTarget(MovieMetadata movie) {
        if (movie == null) return false;
        if (hasText(movie.getTmdbType())) return "movie".equalsIgnoreCase(movie.getTmdbType());
        return "mv".equalsIgnoreCase(movie.getCategory()) || "movie".equalsIgnoreCase(movie.getCategory())
                || "film".equalsIgnoreCase(movie.getCategory());
    }

    private static boolean isCompatibleMovieResource(MovieMetadata movie, String resourceTitle) {
        String headline = extractHeadline(resourceTitle);
        Set<String> primaryTitles = new LinkedHashSet<>();
        addCandidate(primaryTitles, normalizeTitle(movie.getTitleCn()));
        for (String englishTitle : splitEnglishTitles(movie.getTitleEn())) {
            addCandidate(primaryTitles, normalizeTitle(englishTitle));
        }
        String metadata = stripResourceTitles(headline, primaryTitles);
        if (SeasonSearchUtils.hasSeasonMarker(metadata) || TELEVISION_RESOURCE.matcher(metadata).find()) return false;
        Integer sourceYear = resourceYear(movie, headline);
        if (movie.getYear() == null || sourceYear == null || movie.getYear().equals(sourceYear)) return true;
        // A film series can advertise its latest release year; the actual movie directory is still verified.
        return SeasonSearchUtils.seriesCollectionSeasons(headline).size() >= 2
                || MOVIE_COLLECTION_RESOURCE.matcher(headline).find();
    }

    private static Integer resourceYear(MovieMetadata movie, String resourceTitle) {
        String remaining = extractHeadline(resourceTitle);
        Set<String> titles = new LinkedHashSet<>();
        addCandidate(titles, normalizeTitle(movie.getTitleCn()));
        for (String englishTitle : splitEnglishTitles(movie.getTitleEn())) {
            addCandidate(titles, normalizeTitle(englishTitle));
        }
        addCandidate(titles, normalizeTitle(movie.getSeriesName()));
        for (String alias : splitAliases(movie.getAliases())) addCandidate(titles, normalizeTitle(alias));
        remaining = stripResourceTitles(remaining, titles);
        Matcher years = RESOURCE_YEAR.matcher(remaining);
        while (years.find()) {
            String before = remaining.substring(0, years.start()).stripTrailing();
            String after = remaining.substring(years.end()).stripLeading();
            if (after.startsWith("集") || after.matches("^[xX×*]\\s*[0-9]{3,4}.*")
                    || before.matches("(?s).*(?:更新至|更至|第|[0-9]{3,4}\\s*[xX×*])$")) continue;
            return Integer.valueOf(years.group());
        }
        return null;
    }

    private static String stripResourceTitles(String remaining, Set<String> titles) {
        for (String title : titles.stream().sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList()) {
            StringBuilder expression = new StringBuilder();
            if (Character.isDigit(title.charAt(0))) expression.append("(?<![0-9])");
            for (int index = 0; index < title.length(); index++) {
                if (index > 0) expression.append("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]*");
                expression.append(Pattern.quote(title.substring(index, index + 1)));
            }
            if (Character.isDigit(title.charAt(title.length() - 1))) expression.append("(?![0-9])");
            remaining = Pattern.compile(expression.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(remaining).replaceAll(" ");
        }
        return remaining;
    }

    private static boolean isSeasonAware(MovieMetadata movie) {
        return movie != null && ("tv".equalsIgnoreCase(movie.getCategory())
                || "ac".equalsIgnoreCase(movie.getCategory())) && !"movie".equalsIgnoreCase(movie.getTmdbType())
                && !SeasonSearchUtils.isUnseasonedProgram(movie);
    }

    private static String extractResourceCoreTitle(String value) {
        String headline = extractHeadline(value);
        Matcher matcher = RESOURCE_METADATA_MARKER.matcher(headline);
        if (matcher.find() && matcher.start() > 0) {
            return headline.substring(0, matcher.start()).trim();
        }
        return headline;
    }

    static String extractHeadline(String value) {
        if (!hasText(value)) {
            return "";
        }
        String trimmed = value.trim();
        Matcher matcher = INTRO_MARKER.matcher(trimmed);
        if (matcher.find()) {
            trimmed = trimmed.substring(0, matcher.start());
        }
        return trimmed.length() <= 180 ? trimmed : trimmed.substring(0, 180);
    }

    static String normalizeTitle(String value) {
        if (!hasText(value)) {
            return "";
        }
        String normalized = java.text.Normalizer.normalize(
                ObfuscatedTitleMatcher.normalizeIdeographs(value), java.text.Normalizer.Form.NFKC);
        normalized = java.text.Normalizer.normalize(normalized, java.text.Normalizer.Form.NFD)
                .replaceAll("(?<=\\p{IsLatin})\\p{M}+", "");
        return java.text.Normalizer.normalize(normalized, java.text.Normalizer.Form.NFC).toLowerCase()
                .replaceAll("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]+", "");
    }

    private static String trailingNumber(String value) {
        if (!hasText(value)) {
            return null;
        }
        Matcher matcher = TRAILING_NUMBER.matcher(value);
        if (!matcher.find()) {
            return null;
        }
        String number = matcher.group(1);
        return number.length() <= 2 ? number : null;
    }

    private static boolean containsSequencedTitle(String resourceTitle, String keyword, String sequelNumber) {
        if (resourceTitle.contains(keyword)) {
            return true;
        }
        String baseTitle = keyword.substring(0, keyword.length() - sequelNumber.length());
        if (!hasText(baseTitle) || !resourceTitle.contains(baseTitle)) {
            return false;
        }
        int start = resourceTitle.indexOf(baseTitle) + baseTitle.length();
        int end = Math.min(resourceTitle.length(), start + 6);
        return resourceTitle.substring(start, end).contains(sequelNumber);
    }

    private static List<String> splitAliases(String aliases) {
        if (!hasText(aliases)) {
            return List.of();
        }
        return java.util.Arrays.stream(aliases.split("[/|,，;；]+"))
                .map(String::trim)
                .filter(ResourceTitleMatcher::hasText)
                .toList();
    }

    private static List<String> splitEnglishTitles(String titleEn) {
        if (!hasText(titleEn)) {
            return List.of();
        }
        return java.util.Arrays.stream(titleEn.split("[/|]+"))
                .map(String::trim)
                .filter(ResourceTitleMatcher::hasText)
                .toList();
    }

    private static void addCandidate(Set<String> candidates, String value) {
        if (hasText(value)) {
            candidates.add(value);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
