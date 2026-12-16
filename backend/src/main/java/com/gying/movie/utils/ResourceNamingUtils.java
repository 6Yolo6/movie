package com.gying.movie.utils;

import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceDiscoveryResult;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One display contract for cloud tasks, library resources and external publication. */
public final class ResourceNamingUtils {
    private static final Pattern RESOLUTION = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:4320[pi]?|2160[pi]?|1080[pi]|720[pi]|480[pi]|8k|4k|uhd)(?![a-z0-9])");
    private ResourceNamingUtils() { }

    public static String resourceName(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        String title = contentTitle(movie, discovery);
        String technical = technicalSuffix(discovery);
        String year = movie == null || movie.getYear() == null ? "" : " (" + movie.getYear() + ")";
        return genrePrefix(movie) + title + (technical.isBlank() ? "" : " " + technical) + year;
    }

    /** Metadata identity stays separate from uploader notes and technical labels. */
    public static String contentTitle(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        String source = discovery == null ? null : discovery.getTitle();
        if (movie == null) return first(source, "资源");
        String title = first(movie.getTitleCn(), movie.getTitleEn(), movie.getSeriesName(), movie.getId(), source, "资源");
        if (!SeasonSearchUtils.isSeasonScoped(movie) || ResourceTitleMatcher.isMovieTarget(movie)) return title;
        if (SeasonSearchUtils.isCollectionResource(source) || SeasonSearchUtils.requiresSeriesCollectionVerification(source)) {
            String base = SeasonSearchUtils.baseTitle(first(movie.getSeriesName(), title));
            String label = SeasonSearchUtils.isCollectionResource(source) ? SeasonSearchUtils.collectionLabel(source) : "";
            if (label.isBlank() || "合集".equals(label)) {
                Set<Integer> seasons = SeasonSearchUtils.seriesCollectionSeasons(source);
                if (!seasons.isEmpty()) {
                    List<Integer> values = seasons.stream().sorted().toList();
                    label = "第" + values.get(0) + "-" + values.get(values.size() - 1) + "季合集";
                } else label = "合集";
            }
            return base + " " + label;
        }
        return SeasonSearchUtils.seasonQualifiedTitle(title, movie.getSeason());
    }

    public static String technicalSuffix(ResourceDiscoveryResult discovery) {
        if (discovery == null) return "";
        String fallback = join(discovery.getTitle(), discovery.getVersionNote());
        String resolution = resolutions(discovery.getQuality());
        if (resolution.isBlank()) resolution = resolutions(fallback);
        String subtitle = subtitle(discovery.getSubtitle());
        if (subtitle.isBlank()) subtitle = subtitle(fallback);
        return join(resolution, subtitle);
    }

    private static String resolutions(String text) {
        if (text == null) return "";
        Set<String> values = new LinkedHashSet<>();
        Matcher matcher = RESOLUTION.matcher(text);
        while (matcher.find()) {
            String token = matcher.group().toUpperCase(Locale.ROOT);
            values.add(switch (token) {
                case "2160", "2160P", "2160I", "UHD", "4K" -> "4K";
                case "4320", "4320P", "4320I", "8K" -> "8K";
                default -> token;
            });
        }
        return String.join("/", List.of("8K", "4K", "1080P", "1080I", "720P", "720I", "480P", "480I")
                .stream().filter(values::contains).toList());
    }

    private static String subtitle(String text) {
        if (text == null || text.isBlank()) return "";
        String value = text.toLowerCase(Locale.ROOT);
        if (value.matches("(?s).*(?:无中文字幕|無中文字幕|no\\s+chinese\\s+subtitles?).*")) return "无中文字幕";
        if (value.matches("(?s).*(?:无字幕|無字幕|无字|無字|no\\s+(?:subtitles?|subs)|nosubs?|raw版).*")) return "无字幕";
        if (value.matches("(?:无|無|none)")) return "无字幕";
        if (value.matches("(?s).*(?:中英字幕|中英双字|中英雙字|中英双语字幕|中英雙語字幕|简英双语|簡英雙語|简英字幕|簡英字幕|繁英双语|繁英雙語|繁英字幕).*")) return "中英字幕";
        if (value.matches("(?s).*(?:双语字幕|雙語字幕).*")) return "双语字幕";
        if (value.matches("(?s).*(?:简繁字幕|簡繁字幕|简繁中字|簡繁中字).*")) return "中文字幕";
        if (value.matches("(?s).*(?:简体字幕|簡體字幕|简中|簡中).*")) return "中文字幕";
        if (value.matches("(?s).*(?:繁体字幕|繁體字幕|繁中).*")) return "中文字幕";
        if (value.matches("(?s).*(?:中文字幕|中字|中文内嵌|中文內嵌|chinese\\s+(?:subtitles?|subs)|chs|cht).*")) return "中文字幕";
        if (value.matches("(?s).*(?:英文字幕|英字|english\\s+(?:subtitles?|subs)).*")) return "英文字幕";
        if (value.matches("(?s).*(?:外挂字幕|外掛字幕).*")) return "外挂字幕";
        if (value.matches("(?s).*(?:内封字幕|內封字幕|内嵌字幕|內嵌字幕|硬字幕).*")) return "内嵌字幕";
        return "";
    }

    private static String genrePrefix(MovieMetadata movie) {
        if (movie == null || movie.getGenres() == null) return "";
        String genres = movie.getGenres().stream().filter(Objects::nonNull).map(String::trim)
                .filter(value -> !value.isBlank()).distinct().limit(3).reduce("", String::concat);
        return genres.isBlank() ? "" : "【" + genres + "】";
    }

    private static String join(String... values) {
        List<String> parts = new ArrayList<>();
        for (String value : values) if (value != null && !value.isBlank()) parts.add(value.trim());
        return String.join(" ", parts);
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value.trim();
        return "";
    }
}
