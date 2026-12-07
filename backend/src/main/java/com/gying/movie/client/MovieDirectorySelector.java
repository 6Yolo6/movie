package com.gying.movie.client;

import com.gying.movie.entity.MovieMetadata;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class MovieDirectorySelector {
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:18|19|20)[0-9]{2}(?![0-9])");
    private static final Pattern EPISODE = Pattern.compile("(?i)(?:s[0-9]{1,2}e[0-9]{1,3}|第[0-9一二三四五六七八九十]+[季集]|\\bE[0-9]{2,3}\\b)");
    private final QuarkMovieDirectoryAiClient ai;
    public MovieDirectorySelector(MovieDirectoryAiClient ai) { this.ai = ai; }
    public record Directory(String id, String path, List<String> videos) { }

    public String select(MovieMetadata movie, String sourceTitle, List<Directory> directories) {
        if (movie == null || !("mv".equals(movie.getCategory()) || "movie".equals(movie.getCategory())) || directories == null || directories.isEmpty()
                || directories.size() > 2000) throw unidentified();
        Set<String> titles = new LinkedHashSet<>();
        for (String title : List.of(text(movie.getTitleCn()), text(movie.getTitleEn())))
            if (!title.isBlank()) titles.add(normalize(title));
        if (titles.isEmpty()) throw unidentified();
        List<Directory> safe = directories.stream().filter(directory -> safe(movie, directory, titles)).toList();
        List<Directory> exact = safe.stream().filter(directory -> matches(directory.path(), titles)
                && (matches(leaf(directory.path()), titles) || generic(leaf(directory.path())))
                || directory.path().isBlank() && matches(sourceTitle, titles) && !collection(sourceTitle)
                        && !conflicts(sourceTitle, movie.getYear(), titles)
                || directory.videos().stream().allMatch(name -> matches(name, titles))).toList();
        if (exact.size() == 1) return exact.get(0).id();
        if (!exact.isEmpty() || movie.getYear() == null) throw unidentified();
        List<QuarkMovieDirectoryAiClient.Candidate> candidates = new ArrayList<>();
        for (Directory directory : safe) {
            String name = directory.path();
            if (name.isBlank() || !hasYear(name, movie.getYear(), titles) || !abbreviated(leaf(name), movie.getTitleCn())
                    || directory.videos().stream().anyMatch(video -> !hasYear(video, movie.getYear(), titles))
                    || !(matches(sourceTitle, titles) || name.contains("合集") || name.contains("系列"))) continue;
            candidates.add(new QuarkMovieDirectoryAiClient.Candidate(directory.id(), name, directory.videos().stream().limit(8).toList()));
        }
        if (candidates.isEmpty() || candidates.size() > 8 || ai == null) throw unidentified();
        String id = ai.select(movie.getTitleCn(), movie.getTitleEn(), movie.getAliases(), movie.getYear(), installment(movie), candidates);
        if (id == null) throw unidentified();
        return id;
    }

    private boolean safe(MovieMetadata movie, Directory directory, Set<String> titles) {
        if (directory.id() == null || directory.path() == null || directory.videos() == null || directory.videos().isEmpty()) return false;
        if (EPISODE.matcher(directory.path()).find() || collection(leaf(directory.path()))
                || conflicts(directory.path(), movie.getYear(), titles)) return false;
        for (String name : directory.videos()) {
            if (EPISODE.matcher(name).find() || conflicts(name, movie.getYear(), titles)) return false;
            if (!matches(name, titles) && !generic(name)
                    && !(!directory.path().isBlank() && !matches(directory.path(), titles)
                            && normalize(name).startsWith(normalize(leaf(directory.path()))))) return false;
        }
        return true;
    }

    private boolean conflicts(String value, Integer expectedYear, Set<String> titles) {
        String normalized = Normalizer.normalize(text(value), Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        for (String title : titles) {
            if (title.length() < 2) continue;
            if (Pattern.compile(titlePattern(title) + "[\\p{P}\\s_]*(?:[2-9](?![0-9kd])|第[2-9二三四五六七八九十]部)")
                    .matcher(normalized).find()) return true;
        }
        var years = YEAR.matcher(maskTitles(value, titles));
        while (years.find()) if (expectedYear != null && Integer.parseInt(years.group()) != expectedYear) return true;
        return false;
    }
    private String maskTitles(String value, Set<String> titles) {
        String remaining = Normalizer.normalize(text(value), Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        for (String title : titles) remaining = remaining.replaceAll(titlePattern(title), " ");
        return remaining;
    }
    private boolean hasYear(String value, int year, Set<String> titles) {
        var matcher = YEAR.matcher(maskTitles(value, titles));
        while (matcher.find()) if (Integer.parseInt(matcher.group()) == year) return true;
        return false;
    }
    private boolean matches(String value, Set<String> titles) {
        String normalized = Normalizer.normalize(text(value), Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        return titles.stream().anyMatch(title -> title.length() >= 2
                && Pattern.compile("(?<![\\p{L}\\p{N}])" + titlePattern(title) + "(?![\\p{L}])").matcher(normalized).find());
    }
    private String titlePattern(String title) {
        return title.codePoints().mapToObj(code -> Pattern.quote(new String(Character.toChars(code))))
                .collect(java.util.stream.Collectors.joining("[\\p{P}\\s_]*"));
    }
    private String leaf(String path) { return path.substring(path.lastIndexOf('/') + 1); }
    private boolean collection(String value) { return Pattern.compile("(?i)合集|全集|系列|collection|anthology|bundle").matcher(text(value)).find(); }
    private boolean abbreviated(String value, String title) {
        var year = YEAR.matcher(value);
        if (!year.find()) return false;
        String core = normalize(value.substring(0, year.start()));
        if (core.length() > 80 || title == null) return false;
        int[] chinese = core.codePoints().filter(code -> Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN).toArray();
        if (chinese.length < 2) return false;
        String full = normalize(title);
        int position = 0;
        for (int code : chinese) {
            int found = full.indexOf(new String(Character.toChars(code)), position);
            if (found < 0) return false;
            position = found + Character.charCount(code);
        }
        return true;
    }
    private boolean generic(String value) {
        String identity = normalize(value.replaceAll("(?i)\\.(?:mp4|mkv|avi|mov|ts|m2ts|rmvb|wmv|flv|webm)$", ""))
                .replaceAll("(?:18|19|20)[0-9]{2}|(?:480|720|1080|2160)[pi]|[248]k|h26[45]|x26[45]|hevc|avc|bluray|bdrip|webrip|webdl|hdr10|hdr|sdr|dolbyvision|aac|dts|flac|truehd|remux|movie|video|film|国语|粤语|中字|双语|高清|超清|原盘|完整版", "");
        return identity.isBlank() || identity.matches("[0-9]+");
    }
    private int installment(MovieMetadata movie) {
        var matcher = Pattern.compile("(?<![0-9])(?:第)?([2-9])(?:部)?$").matcher(text(movie.getTitleCn()).trim());
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 1;
    }
    private static String normalize(String value) {
        return Normalizer.normalize(text(value), Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }
    private static String text(String value) { return value == null ? "" : value; }
    private IllegalStateException unidentified() { return new IllegalStateException("Source target movie directory could not be identified"); }
}
