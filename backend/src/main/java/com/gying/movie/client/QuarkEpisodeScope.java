package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.client.QuarkAutoSaveClient.SeasonDirectorySnapshot;
import com.gying.movie.utils.IcuPool;
import com.gying.movie.utils.ObfuscatedTitleMatcher;
import com.gying.movie.utils.SeasonSearchUtils;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Verifies one advertised episode scope, including editions and same-series earlier seasons. */
final class QuarkEpisodeScope {
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:18|19|20)[0-9]{2}(?![0-9])");
    private static final Pattern COUNT = Pattern.compile(
            "(?:更(?:新)?(?:至|到)?\\s*第?|全|共)\\s*([0-9]{1,3})\\s*集|([0-9]{1,3})\\s*集\\s*(?:全集?|已?完结)");
    private static final Pattern COMPLETE_TAG = Pattern.compile("(?:已?完结|全集)");
    private static final Pattern SE = Pattern.compile("(?i)(?:^|[^a-z0-9])(?:s|season)[. _-]*0*([0-9]{1,2})[. _-]*e(?:p)?[. _-]*0*([0-9]{1,3})(?![0-9])");
    private static final Pattern EP = Pattern.compile("(?i)(?:^|[^a-z0-9])(?:episode|ep|e)[. _-]*0*([0-9]{1,3})(?![0-9])");
    private static final Pattern FANSUB_EP = Pattern.compile("^(.*)\\s+[-–—]\\s+0*([0-9]{1,3})(?:v[0-9])?(?=\\s*(?:\\[|\\(|（|$))");
    private static final Pattern NUMBER = Pattern.compile("^(?:第\\s*)?0*([0-9]{1,3})(?![0-9])(?:\\s*集)?(.*)$");
    private static final Pattern EXTRA = Pattern.compile("(?i)(?:片头尾|片头|片尾|预告|花絮|特辑|幕后|trailer|extras?|opening|ending|credits?)");
    private static final Pattern QUALITY = Pattern.compile("(?i)(?:[0-9]{3,4}[. _-]*[x×][. _-]*[0-9]{3,4}|4320p|2160p|1080[pi]|720p|480p|4k|8k|web[. _-]*(?:dl|rip)|blu[. _-]*ray|bluray|remux|hdtv|uhd|sdr|hdr10\\+?|hdr|dv|dolby[. _-]*vision|hevc|avc|h[. _-]?26[45]|x26[45]|10bit|8bit|aac(?:[. _-]*[257]\\.[01])?|eac3|ac3|ddp?(?:[. _-]*[257]\\.[01])?|dts(?:[. _-]*hd)?(?:[. _-]*ma)?(?:[. _-]*[257]\\.[01])?|[0-9]{1,3}[. _-]*fps|高码率|高码|高清|超清|蓝光|杜比视界|国语|粤语|英语|韩语|日语|中文字幕|中英双字|中英字幕|中字|双语|双字|内封|内嵌|外挂|软字幕|硬字幕|字幕|简体|繁体|原盘|国英|多国|多音轨|2audio|精修|简繁|简日|繁日|简中|繁中|特效|assx[0-9]|sup|srt|ass|5\\.1|7\\.1|2\\.0|dts[. _-]*hd[. _-]*ma|(?<![a-z0-9])[0-9]{1,2}ch(?![a-z0-9]))");
    private static final Pattern LEADING_SUBGROUP = Pattern.compile("^\\s*\\[[^\\]]{1,40}\\]\\s*(.+)$");
    private static final Pattern KANA_RUN = Pattern.compile("[\\p{IsKatakana}\\p{IsHiragana}ー]+");

    record Result(SeasonDirectorySnapshot selected, List<SeasonDirectorySnapshot> verified, String reason) {
        static Result refused(String reason) { return new Result(null, List.of(), reason); }
    }
    record ScopeCandidate(Result verified, List<String> sampleVideos) { }
    private record Episode(int number, Integer season, String prefix, Integer year) { }
    private record PathEvidence(boolean identity, boolean primary, boolean extras, Integer season, Integer year) { }
    private final List<SeasonDirectorySnapshot> directories;
    private final Map<String, SeasonDirectorySnapshot> byUrl = new HashMap<>();
    private final List<String> primary = new ArrayList<>();
    private final List<String> family = new ArrayList<>();
    private final int season;
    private final Integer ordinal;
    private final Integer year;
    private final int declared;
    private final Set<String> englishTitles = new LinkedHashSet<>();
    private final boolean filtered;
    private final boolean torrentAllowed;
    private final boolean sourceSeason;
    private final boolean unscoped;
    private final boolean sourceCollection;
    private final boolean yearMatched;
    private final String assumedScopeUrl;
    private static final java.util.concurrent.ArrayBlockingQueue<com.ibm.icu.text.Transliterator> KOREAN = new java.util.concurrent.ArrayBlockingQueue<>(2);
    private static final java.util.concurrent.ArrayBlockingQueue<com.ibm.icu.text.Transliterator> JAPANESE = new java.util.concurrent.ArrayBlockingQueue<>(2);

    private QuarkEpisodeScope(List<SeasonDirectorySnapshot> directories, int requested, String titleCn,
            String titleEn, String aliases, Integer year, int declared, boolean filtered, boolean torrentAllowed,
            String sourceTitle, boolean yearMatched, String assumedScopeUrl) {
        this.directories = directories;
        for (var directory : directories) byUrl.put(directory.shareUrl(), directory);
        Integer possibleOrdinal = requested <= 1 ? SeasonSearchUtils.independentSequelOrdinal(titleCn) : null;
        this.ordinal = hasIndependentSequelEvidence(directories, possibleOrdinal, titleCn, titleEn, aliases) ? possibleOrdinal : null;
        this.season = ordinal == null ? requested : ordinal;
        this.unscoped = requested < 1 && ordinal == null;
        this.sourceCollection = SeasonSearchUtils.hasSeasonCollection(sourceTitle) || SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle);
        this.year = year;
        this.declared = declared;
        this.filtered = filtered;
        this.torrentAllowed = torrentAllowed;
        this.yearMatched = yearMatched;
        this.assumedScopeUrl = assumedScopeUrl;
        this.sourceSeason = SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, season);
        add(primary, SeasonSearchUtils.baseTitle(titleCn));
        if (titleEn != null) {
            for (String part : titleEn.split("[/|\\n]+")) {
                String trimmed = part.trim();
                if (trimmed.isBlank()) continue;
                add(primary, SeasonSearchUtils.baseTitle(trimmed));
                if (trimmed.matches("[a-zA-Z0-9\\s\\p{Punct}]+")) {
                    String normalized = compact(SeasonSearchUtils.baseTitle(trimmed));
                    if (!normalized.isBlank()) this.englishTitles.add(normalized);
                }
            }
        }
        if (aliases != null) for (String alias : aliases.split("[/,，;；|\\n]")) add(primary, SeasonSearchUtils.baseTitle(alias));
        if (ordinal != null) {
            for (String title : List.copyOf(primary)) {
                add(primary, title.replaceFirst("^第([二三四五六七八九2-9])个", "第$1"));
                add(family, title.replaceFirst("^第[二三四五六七八九2-9]个?", "")
                        .replaceFirst("^(?:두번째|세번째|second|third|the second|the third)\\s*", ""));
            }
        }
    }

    static Result resolve(List<SeasonDirectorySnapshot> directories, int requested, String sourceTitle,
            String titleCn, String titleEn, String aliases, Integer year, boolean filtered, boolean torrentAllowed) {
        if (year == null || sourceTitle == null || sourceTitle.length() > 1200) return Result.refused(null);
        Integer advertisedYear = onlyYear(sourceTitle);
        if (SeasonSearchUtils.hasIndependentTitleConflict(sourceTitle, titleCn)) return Result.refused("CONFLICT");
        if (!SeasonSearchUtils.namesIndependentTarget(sourceTitle, titleCn)) return Result.refused(null);
        boolean yearMatched = year.equals(advertisedYear);
        boolean allowMissingYear = advertisedYear == null && requested <= 1
                && SeasonSearchUtils.independentSequelOrdinal(titleCn) == null
                && (!SeasonSearchUtils.hasSeasonMarker(sourceTitle) || SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, 1));
        if (!yearMatched && !allowMissingYear) return Result.refused(null);
        int declared = declaredCount(sourceTitle);
        if (declared == 0 && requested < 1 && (SeasonSearchUtils.hasSeasonCollection(sourceTitle)
                || SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle))) declared = 300;
        if (declared == 0 && requested <= 1) {
            int dirDeclared = declaredCountInDirectories(directories);
            if (COMPLETE_TAG.matcher(text(sourceTitle)).find() || dirDeclared >= 2) {
                declared = dirDeclared >= 2 && dirDeclared <= 300 ? dirDeclared : 300;
            }
        }
        if (declared < 2 || declared > 300) return Result.refused(null);
        var verifier = new QuarkEpisodeScope(directories, requested, titleCn, titleEn, aliases, year, declared,
                filtered, torrentAllowed, sourceTitle, yearMatched, null);
        Result result = verifier.select();
        if (!yearMatched && result.selected() == null
                && !"UNSAFE".equals(result.reason()) && !"CONFLICT".equals(result.reason())) {
            return Result.refused(null);
        }
        return result;
    }

    /** Collects structurally verified obfuscated-title season scopes whose folder title still needs AI confirmation. */
    static List<ScopeCandidate> collectAiScopeCandidates(List<SeasonDirectorySnapshot> directories, int requested,
            String sourceTitle, String titleCn, String titleEn, String aliases, Integer year,
            boolean filtered, boolean torrentAllowed) {
        if (requested < 1 || requested > 99 || sourceTitle == null || sourceTitle.length() > 1200) return List.of();
        if (SeasonSearchUtils.hasIndependentTitleConflict(sourceTitle, titleCn)
                || !SeasonSearchUtils.namesIndependentTarget(sourceTitle, titleCn)) return List.of();
        Integer advertisedYear = onlyYear(sourceTitle);
        if (advertisedYear != null && (year == null || !year.equals(advertisedYear))) return List.of();
        int declared = declaredCount(sourceTitle);
        if (declared == 0) {
            int dirDeclared = declaredCountInDirectories(directories);
            declared = dirDeclared >= 2 && dirDeclared <= 300 ? dirDeclared : 300;
        }
        if (declared < 2 || declared > 300) return List.of();
        var probe = new QuarkEpisodeScope(directories, requested, titleCn, titleEn, aliases, year, declared,
                filtered, torrentAllowed, sourceTitle, year != null && year.equals(advertisedYear), null);
        List<ScopeCandidate> accepted = new ArrayList<>();
        for (var scope : directories) {
            String name = scope.name();
            if (name == null || name.isBlank() || scope.collectionParent()
                    || SeasonSearchUtils.isCollectionResource(name)
                    || quality(name) || companionFolder(name) || EXTRA.matcher(text(name)).find()) continue;
            if (SeasonSearchUtils.hasIndependentTitleConflict(name, titleCn)) continue;
            if (matches(name, probe.primary) || probe.ordinal != null && matches(name, probe.family)) continue;
            Integer scopeYear = onlyYear(name);
            if (scopeYear != null && (year == null || !year.equals(scopeYear))) continue;
            Integer scopeSeason = singleSeason(name);
            if (scopeSeason != null && scopeSeason != probe.season) continue;
            var verifier = new QuarkEpisodeScope(directories, requested, titleCn, titleEn, aliases, year, declared,
                    filtered, torrentAllowed, sourceTitle, true, scope.shareUrl());
            Result candidate = verifier.verify(scope);
            if (candidate.selected() == null) continue;
            List<String> sampleVideos = sampleVideos(candidate.verified());
            if (sampleVideos.isEmpty()) continue;
            accepted.add(new ScopeCandidate(candidate, sampleVideos));
        }
        var outermost = accepted.stream().filter(candidate -> accepted.stream().noneMatch(other ->
                other != candidate && probe.contains(other.verified().selected(), candidate.verified().selected()))).toList();
        return outermost.size() <= 8 ? outermost : List.of();
    }

    private Result select() {
        List<Result> accepted = new ArrayList<>();
        String reason = null;
        for (var scope : directories) {
            // An unlabeled root is a scope only when it contains episodes itself. Prefer the named common parent.
            boolean identity = matches(scope.name(), primary) || ordinal != null && matches(scope.name(), family);
            if (!identity && !(yearMatched && scope.parentShareUrl() == null && hasDirectEpisodes(scope.list()))) {
                String heading = compact(cleanHeading(scope.name()));
                if (primary.stream().anyMatch(t -> compact(t).length() >= 2 && heading.contains(compact(t)))
                        && directories.stream().anyMatch(child -> contains(scope, child) && hasDirectEpisodes(child.list()))) reason = "IDENTITY";
                continue;
            }
            Result candidate = verify(scope);
            if (candidate.selected() != null) accepted.add(candidate);
            else if (reason == null || "CONFLICT".equals(candidate.reason()) || "UNSAFE".equals(candidate.reason())) reason = candidate.reason();
        }
        var outermost = accepted.stream().filter(candidate -> accepted.stream().noneMatch(other ->
                other != candidate && contains(other.selected(), candidate.selected()))).toList();
        if (outermost.size() == 1) return outermost.get(0);
        if (outermost.size() > 1) return Result.refused("CONFLICT");
        return Result.refused(reason);
    }

    private Result verify(SeasonDirectorySnapshot scope) {
        var observed = directories.stream().filter(directory -> contains(scope, directory)).toList();
        Set<Integer> target = new TreeSet<>();
        Set<String> release = new HashSet<>();
        Set<String> previousRelease = new HashSet<>();
        boolean explicitTarget = false;
        boolean actualTargetSeason = false;
        int media = 0;
        for (var directory : observed) {
            for (JsonNode item : directory.list()) if (!filtered && !QuarkQqFilePlan.permitted(
                    item.path("file_name").asText(""), item.path("dir").asBoolean(false), null, torrentAllowed)) return Result.refused("UNSAFE");
            if (observed.stream().noneMatch(child -> contains(directory, child) && hasDirectEpisodes(child.list()))) continue;
            PathEvidence path = path(directory, scope);
            if (path == null) return Result.refused("CONFLICT");
            Set<Integer> branch = new TreeSet<>();
            for (JsonNode item : directory.list()) {
                String name = item.path("file_name").asText("");
                boolean isDirectory = item.path("dir").asBoolean(false);
                if (!filtered && !QuarkQqFilePlan.permitted(name, isDirectory, null, torrentAllowed)) return Result.refused("UNSAFE");
                if (isDirectory || !QuarkAutoSaveClient.isVideoFile(name)) continue;
                media++;
                if (path.extras() && EXTRA.matcher(text(name)).find()) continue;
                Episode episode = episode(name);
                if (episode == null || !path.identity()) return Result.refused("IDENTITY");
                int part = episode.season() != null ? episode.season() : path.season() != null ? path.season() : unscoped ? 1 : season;
                Integer date = episode.year() == null ? path.year() : episode.year();
                if (episode.season() != null && path.season() != null && !episode.season().equals(path.season())) return Result.refused("CONFLICT");
                if (episode.year() != null && path.year() != null && !episode.year().equals(path.year())) return Result.refused("CONFLICT");
                if (part < 1 || part > 99 || !unscoped && (part > season || part != season && ordinal == null)) return Result.refused("CONFLICT");
                if (year != null && (unscoped && date != null && (date > year || !sourceCollection && date != year)
                        || !unscoped && (part == season && date != null && !date.equals(year)
                                || part < season && date != null && date >= year))) return Result.refused("CONFLICT");
                String prefix = cleanPrefix(episode.prefix());
                boolean known = prefix.isBlank() || matches(prefix, primary) || ordinal != null && matches(prefix, family);
                String releaseStem = known ? "" : foreignReleaseStem(prefix);
                if (releaseStem == null || !englishTitles.isEmpty() && !known && !englishTitles.contains(releaseStem) && !matchesTransliteratedKnown(releaseStem)
                        || !englishTitles.isEmpty() && compact(prefix).matches("[a-z][a-z0-9]{1,100}")
                                && !englishTitles.contains(compact(prefix)) && !matchesTransliteratedKnown(compact(prefix))) return Result.refused("IDENTITY");
                if (unscoped || part == season) {
                    if (episode.number() > declared + 2) return Result.refused("CONFLICT");
                    target.add(episode.number());
                    branch.add(episode.number());
                    if (!known) release.add(releaseStem);
                    explicitTarget |= episode.season() != null || path.season() != null;
                    actualTargetSeason |= episode.season() != null;
                } else {
                    if (!known) previousRelease.add(releaseStem);
                    if (!path.identity()) return Result.refused("IDENTITY");
                }
            }
            if (!branch.isEmpty() && !coherent(branch)) return Result.refused("INCOMPLETE");
        }
        if (target.isEmpty()) return Result.refused(media == 0 ? "EMPTY" : "CONFLICT");
        if (!coherent(target) || release.size() > 1 || previousRelease.size() > 1) return Result.refused("IDENTITY");
        if (!release.isEmpty() && !previousRelease.isEmpty() && !release.equals(previousRelease)) return Result.refused("IDENTITY");
        // A separately catalogued sequel's default season 1 is interpreted only with actual S02/S03 evidence.
        if (ordinal != null && !actualTargetSeason || ordinal == null && season > 1 && !explicitTarget && !sourceSeason) return Result.refused("CONFLICT");
        return new Result(scope, observed, null);
    }

    private PathEvidence path(SeasonDirectorySnapshot leaf, SeasonDirectorySnapshot scope) {
        boolean identity = false, primaryIdentity = false, extras = false;
        Integer part = null, date = null;
        SeasonDirectorySnapshot current = leaf;
        int visited = 0;
        while (current != null && ++visited <= 64) {
            String name = current.name();
            boolean assumed = assumedScopeUrl != null && assumedScopeUrl.equals(current.shareUrl());
            boolean ownPrimary = assumed || matches(name, primary);
            boolean ownFamily = ordinal != null && matches(name, family);
            boolean collection = SeasonSearchUtils.hasSeasonCollection(name);
            Integer observedPart = singleSeason(name);
            Integer observedYear = onlyYear(name);
            if (observedPart != null && part != null && !observedPart.equals(part)
                    && !(ordinal != null && part < season && ownPrimary && observedPart == season)) return null;
            if (observedYear != null && date != null && !observedYear.equals(date)) {
                // Earlier-season directories are allowed under the named sequel's current-year container.
                if (!(year != null && ordinal != null && part != null && part < season && ownPrimary && observedYear.equals(year))) return null;
            } else if (observedYear != null && !(year != null && ordinal != null && part != null && part < season && ownPrimary && observedYear.equals(year))) date = observedYear;
            if (observedPart != null && part == null) part = observedPart;
            if (year != null && ownFamily && !ownPrimary && observedYear != null && observedYear < year && part == null) part = 1;
            boolean extra = EXTRA.matcher(text(name)).find();
            if (!name.isBlank() && !ownPrimary && !ownFamily && !quality(name) && !extra && !companionFolder(name)
                    && !(collection && ownFamily)) return null;
            identity |= ownPrimary || ownFamily;
            primaryIdentity |= ownPrimary;
            extras |= extra;
            if (current.shareUrl().equals(scope.shareUrl())) break;
            current = byUrl.get(current.parentShareUrl());
        }
        if (current == null || visited > 64) return null;
        if (!identity && scope.parentShareUrl() == null) identity = true;
        return new PathEvidence(identity, primaryIdentity, extras, part, date);
    }

    private Episode episode(String original) {
        String name = text(original).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (name.length() > 240 || name.matches("(?s).*[\\r\\n/\\\\].*")) return null;
        Integer date = onlyYear(name);
        Matcher se = SE.matcher(name);
        if (se.find()) {
            int part = Integer.parseInt(se.group(1)), number = Integer.parseInt(se.group(2));
            String prefix = name.substring(0, se.start());
            if (se.find() || part < 1 || number < 1) return null;
            return new Episode(number, part, prefix, date);
        }
        if (SeasonSearchUtils.hasSeasonMarker(name)) return null;
        Matcher ep = EP.matcher(name);
        if (ep.find()) {
            int number = Integer.parseInt(ep.group(1));
            String prefix = name.substring(0, ep.start());
            if (ep.find() || number < 1) return null;
            return new Episode(number, null, prefix, date);
        }
        Matcher fansub = FANSUB_EP.matcher(name);
        if (fansub.find()) {
            int number = Integer.parseInt(fansub.group(2));
            String prefix = fansub.group(1).strip();
            if (!prefix.isBlank() && number >= 1 && number <= 300) {
                return new Episode(number, null, prefix, date);
            }
        }
        Matcher number = NUMBER.matcher(name);
        if (number.matches() && quality(number.group(2))) {
            int value = Integer.parseInt(number.group(1));
            return value > 0 ? new Episode(value, null, "", date) : null;
        }
        return null;
    }

    private boolean contains(SeasonDirectorySnapshot scope, SeasonDirectorySnapshot leaf) {
        SeasonDirectorySnapshot current = leaf;
        for (int n = 0; current != null && n < 64; n++) {
            if (current.shareUrl().equals(scope.shareUrl())) return true;
            current = byUrl.get(current.parentShareUrl());
        }
        return false;
    }

    private static boolean coherent(Set<Integer> numbers) {
        if (numbers.size() < 2) return false;
        var sorted = new TreeSet<>(numbers);
        return sorted.last() - sorted.first() + 1 <= numbers.size() * 2
                && numbers.stream().anyMatch(number -> numbers.contains(number + 1));
    }

    private static boolean hasDirectEpisodes(JsonNode list) {
        for (var item : list) if (!item.path("dir").asBoolean(false) && QuarkAutoSaveClient.isVideoFile(item.path("file_name").asText(""))) return true;
        return false;
    }

    private static int declaredCount(String value) {
        if (value == null || value.isBlank()) return 0;
        Matcher count = COUNT.matcher(text(value));
        int declared = 0;
        while (count.find()) {
            String token = count.group(1) == null ? count.group(2) : count.group(1);
            declared = Math.max(declared, Integer.parseInt(token));
        }
        return declared;
    }

    private static int declaredCountInDirectories(List<SeasonDirectorySnapshot> directories) {
        int declared = 0;
        for (var directory : directories) {
            declared = Math.max(declared, declaredCount(directory.name()));
        }
        return declared;
    }

    private static List<String> sampleVideos(List<SeasonDirectorySnapshot> observed) {
        List<String> videos = new ArrayList<>();
        for (var directory : observed) {
            for (var item : directory.list()) {
                if (!item.path("dir").asBoolean(false) && QuarkAutoSaveClient.isVideoFile(item.path("file_name").asText(""))) {
                    videos.add(item.path("file_name").asText(""));
                    if (videos.size() >= 8) return List.copyOf(videos);
                }
            }
        }
        return List.copyOf(videos);
    }

    private static String cleanPrefix(String value) {
        return YEAR.matcher(text(value).replaceFirst("^\\s*\\[[^\\]]{1,40}]\\s*", "")).replaceAll(" ").strip();
    }

    private static boolean companionFolder(String name) {
        String normalized = text(name).strip();
        return normalized.matches("(?i)(?:sub|subs|subtitles?|字幕|缺[0-9]{1,3}|没字幕的视频，播放时点击屏幕下方的[“\"]字幕[”\"]手动加载一下)");
    }

    private static boolean quality(String name) {
        if (qualityCore(name) || companionFolder(name)) return true;
        Matcher subgroup = LEADING_SUBGROUP.matcher(text(name));
        if (subgroup.matches()) {
            String rest = subgroup.group(1).strip();
            if (!rest.isBlank() && qualityCore(rest)) return true;
        }
        return false;
    }

    private static boolean qualityCore(String name) {
        String remaining = QUALITY.matcher(YEAR.matcher(text(name)).replaceAll(" ")).replaceAll(" ")
                .replaceAll("(?i)(?:season|s)[. _-]*0*[0-9]{1,2}(?![0-9])|第[0-9一二两三四五六七八九十]+季", " ")
                .replaceAll("(?i)(?<![a-z])(?:[257]\\.[01]|[0-9]{1,3}mbps)(?![a-z])", " ");
        remaining = COUNT.matcher(remaining).replaceAll(" ");
        remaining = COMPLETE_TAG.matcher(remaining).replaceAll(" ");
        return compact(remaining).isBlank();
    }

    private static Integer singleSeason(String name) {
        if (!SeasonSearchUtils.hasSeasonMarker(name) || SeasonSearchUtils.hasSeasonCollection(name)) return null;
        Integer found = null;
        for (int n = 1; n <= 99; n++) if (SeasonSearchUtils.explicitlyMatchesSeason(name, n)) {
            if (found != null) return -1;
            found = n;
        }
        return found;
    }

    private static Integer onlyYear(String name) {
        Matcher years = YEAR.matcher(text(name));
        Integer found = null;
        while (years.find()) {
            int value = Integer.parseInt(years.group());
            if (found != null && found != value) return -1;
            found = value;
        }
        return found;
    }

    private static boolean matches(String name, List<String> titles) {
        String normalized = text(name).replaceFirst("^[a-zA-Z]\\s+(?=[\\p{IsHan}])", "")
                .replaceFirst("[（(][0-9]{1,2}[）)]\\s*$", "");
        String core = compact(normalized);
        for (String title : titles) {
            if (title.length() >= 2 && SeasonSearchUtils.independentTitleIdentity(normalized)
                    .equals(SeasonSearchUtils.independentTitleIdentity(title))) return true;
            String heading = cleanHeading(normalized);
            if (com.gying.movie.utils.ObfuscatedTitleMatcher.matchesMixedSpelling(heading, title)
                    || com.gying.movie.utils.ObfuscatedTitleMatcher.matches(heading, title)) return true;
            String remaining = SeasonSearchUtils.independentTitleIdentity(heading);
            boolean removed = false;
            for (String candidate : titles.stream().sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList()) {
                String key = SeasonSearchUtils.independentTitleIdentity(candidate);
                if (key.length() >= 2 && remaining.contains(key)) { remaining = remaining.replace(key, ""); removed = true; }
            }
            if (removed && (remaining.isEmpty() || remaining.matches("[0-9]{1,2}"))) return true;
            String phonetic = compact(IcuPool.toPinyin(heading));
            String han = title.replaceAll("[^\\p{IsHan}]", "");
            if (han.length() < 3 || han.length() > 24) continue;
            var syllables = han.codePoints().mapToObj(c -> compact(IcuPool.toPinyin(new String(Character.toChars(c))))).toList();
            if (phonetic.equals(String.join("", syllables))) return true;
            // At most one syllable may use its initial; two full syllables remain mandatory.
            for (int i = 0; i < syllables.size(); i++) {
                var candidate = new ArrayList<>(syllables);
                if (!candidate.get(i).isBlank()) candidate.set(i, candidate.get(i).substring(0, 1));
                if (phonetic.equals(String.join("", candidate))) return true;
            }
        }
        return false;
    }

    private String foreignReleaseStem(String prefix) {
        String stem = compact(prefix);
        // A release can repeat a known local title beside its Latin release stem (Signal.信号.S01E01).
        List<String> known = new ArrayList<>(primary);
        if (ordinal != null) known.addAll(family);
        for (String title : known.stream().sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList()) {
            String key = compact(title);
            if (key.length() >= 2) stem = stem.replace(key, "");
        }
        if (!stem.matches("[a-z][a-z0-9]{1,100}")) return null;
        if (!englishTitles.isEmpty()) {
            if (englishTitles.contains(stem)) return stem;
            return matchesTransliteratedKnown(stem) ? stem : null;
        }
        for (String title : known) {
            if (compact(title).equals(stem) || compact(IcuPool.toPinyin(title)).equals(stem)
                    || englishNumberTitle(title).equals(stem)) return stem;
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HANGUL)
                    && koreanLoanwordMatches(title, stem)) return stem;
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.KATAKANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HIRAGANA)
                    && japaneseKanaMatches(title, stem)) return stem;
        }
        return null;
    }

    private boolean matchesTransliteratedKnown(String stem) {
        List<String> known = new ArrayList<>(primary);
        if (ordinal != null) known.addAll(family);
        for (String title : known) {
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HANGUL)
                    && koreanLoanwordMatches(title, stem)) return true;
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.KATAKANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HIRAGANA)
                    && japaneseKanaMatches(title, stem)) return true;
        }
        return false;
    }

    static boolean matchesFansubOrTransliteratedEpisode(String videoName, Set<String> normalizedTitles,
            String titleCn, String titleEn, String aliases) {
        if (videoName == null || videoName.isBlank()) return false;
        String name = text(videoName).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (SeasonSearchUtils.hasSeasonMarker(name)) return false;
        String prefix = null;
        Matcher ep = EP.matcher(name);
        if (ep.find()) {
            prefix = name.substring(0, ep.start());
        } else {
            Matcher fansub = FANSUB_EP.matcher(name);
            if (fansub.find()) {
                int number = Integer.parseInt(fansub.group(2));
                if (number >= 1 && number <= 300) prefix = fansub.group(1);
            }
        }
        if (prefix == null || prefix.isBlank()) return false;
        String cleaned = cleanPrefix(prefix);
        String stem = compact(cleaned);
        if (stem.isBlank()) return false;
        if (normalizedTitles.contains(stem)) return true;
        List<String> known = new ArrayList<>();
        add(known, SeasonSearchUtils.baseTitle(titleCn));
        if (titleEn != null) for (String part : titleEn.split("[/|\\n]+")) add(known, SeasonSearchUtils.baseTitle(part));
        if (aliases != null) for (String alias : aliases.split("[/,，;；|\\n]")) add(known, SeasonSearchUtils.baseTitle(alias));
        if (matches(cleaned, known)) return true;
        if (!stem.matches("[a-z][a-z0-9]{1,100}")) return false;
        for (String title : known) {
            if (compact(title).equals(stem) || compact(IcuPool.toPinyin(title)).equals(stem)) return true;
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HANGUL)
                    && koreanLoanwordMatches(title, stem)) return true;
            if (title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.KATAKANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HIRAGANA)
                    && japaneseKanaMatches(title, stem)) return true;
        }
        return false;
    }

    static boolean isQualityDirectory(String name) {
        return name != null && !name.isBlank() && quality(name);
    }

    static boolean hasIndependentSequelEvidence(List<SeasonDirectorySnapshot> directories, Integer ordinal,
            String titleCn, String titleEn, String aliases) {
        if (ordinal == null) return false;
        List<String> identities = new ArrayList<>();
        add(identities, SeasonSearchUtils.baseTitle(titleCn));
        if (titleEn != null) for (String part : titleEn.split("[/|\\n]+")) add(identities, SeasonSearchUtils.baseTitle(part));
        if (aliases != null) for (String alias : aliases.split("[/,，;；|\\n]")) add(identities, alias);
        for (String title : List.copyOf(identities)) {
            add(identities, title.replaceFirst("^第([二三四五六七八九2-9])个", "第$1"));
            add(identities, title.replaceFirst("^第[二三四五六七八九2-9]个?", "")
                    .replaceFirst("^(?:두번째|세번째|second|third|the second|the third)\\s*", ""));
        }
        Map<String, SeasonDirectorySnapshot> paths = new HashMap<>();
        for (var directory : directories) paths.put(directory.shareUrl(), directory);
        for (var directory : directories) {
            boolean actual = false;
            for (var item : directory.list()) if (!item.path("dir").asBoolean(false)
                    && QuarkAutoSaveClient.isVideoFile(item.path("file_name").asText(""))
                    && ordinal.equals(SeasonSearchUtils.explicitVideoSeason(item.path("file_name").asText("")))) actual = true;
            if (!actual) continue;
            SeasonDirectorySnapshot current = directory;
            for (int n = 0; current != null && n < 64; n++) {
                if (matches(current.name(), identities)) return true;
                current = paths.get(current.parentShareUrl());
            }
        }
        return false;
    }

    private static boolean koreanLoanwordMatches(String title, String release) {
        String consonants = release.replaceAll("[aeiouy]", "");
        if (release.length() < 5 || consonants.length() < 4) return false;
        com.ibm.icu.text.Transliterator engine = KOREAN.poll();
        if (engine == null) engine = com.ibm.icu.text.Transliterator.getInstance("Hangul-Latin; NFD; [:Nonspacing Mark:] Remove; NFC");
        try {
            String romanized = compact(engine.transliterate(title)).replaceAll("[aeiouy]", "");
            return romanized.equals(consonants);
        } finally {
            KOREAN.offer(engine);
        }
    }

    private static boolean japaneseKanaMatches(String title, String release) {
        String releaseConsonants = foldJapaneseConsonants(release);
        if (release.length() < 4 || releaseConsonants.length() < 4) return false;
        com.ibm.icu.text.Transliterator engine = JAPANESE.poll();
        if (engine == null) {
            engine = com.ibm.icu.text.Transliterator.getInstance(
                    "Katakana-Latin; Hiragana-Latin; NFD; [:Nonspacing Mark:] Remove; NFC");
        }
        try {
            Matcher runs = KANA_RUN.matcher(title);
            List<String> skeletons = new ArrayList<>();
            int total = 0;
            while (runs.find()) {
                String skeleton = foldJapaneseConsonants(compact(engine.transliterate(runs.group())));
                if (!skeleton.isEmpty()) {
                    skeletons.add(skeleton);
                    total += skeleton.length();
                }
            }
            if (skeletons.isEmpty() || total < 4 || skeletons.get(0).length() < 3) return false;
            if (!releaseConsonants.startsWith(skeletons.get(0))) return false;
            int cursor = skeletons.get(0).length();
            for (int index = 1; index < skeletons.size(); index++) {
                int found = releaseConsonants.indexOf(skeletons.get(index), cursor);
                if (found < 0) return false;
                cursor = found + skeletons.get(index).length();
            }
            return true;
        } finally {
            JAPANESE.offer(engine);
        }
    }

    private static String foldJapaneseConsonants(String value) {
        return value.toLowerCase(Locale.ROOT)
                .replace('l', 'r')
                .replace('v', 'b')
                .replaceAll("[aeiouy]", "");
    }

    private static String englishNumberTitle(String title) {
        if (!title.matches("[一二两三四五六七八九十]{1,3}")) return "";
        String digits = "零一二三四五六七八九";
        String normalized = title.replace('两', '二');
        int tens = normalized.indexOf('十');
        int number = tens < 0 && normalized.length() == 1 ? digits.indexOf(normalized.charAt(0))
                : tens >= 0 ? (tens == 0 ? 1 : digits.indexOf(normalized.charAt(0))) * 10
                    + (tens == normalized.length() - 1 ? 0 : digits.indexOf(normalized.charAt(normalized.length() - 1))) : -1;
        String[] small = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
                "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"};
        String[] decades = {"", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};
        return number < 1 || number > 99 ? "" : number < 20 ? small[number]
                : decades[number / 10] + (number % 10 == 0 ? "" : small[number % 10]);
    }

    private static String cleanHeading(String name) {
        String cleaned = QUALITY.matcher(YEAR.matcher(text(name)).replaceAll(" ")).replaceAll(" ")
                .replaceAll("(?i)(?:全\\s*[0-9一二两三四五六七八九十]+\\s*(?:季|集)|第[0-9一二两三四五六七八九十]+季"
                        + "|(?:season|s)[. _-]*[0-9]{1,2}|韩剧|美剧|英剧|日剧|国剧|电视剧|剧集)", " ");
        cleaned = COUNT.matcher(cleaned).replaceAll(" ");
        return COMPLETE_TAG.matcher(cleaned).replaceAll(" ");
    }

    private static void add(List<String> titles, String title) {
        if (title != null && !title.isBlank() && !titles.contains(text(title))) titles.add(text(title));
    }
    private static String text(String value) {
        if (value == null) return "";
        String normalized = IcuPool.toSimplified(Normalizer.normalize(
                ObfuscatedTitleMatcher.normalizeIdeographs(value), Normalizer.Form.NFKC));
        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFD)
                .replaceAll("(?<=\\p{IsLatin})\\p{M}+", "");
        return Normalizer.normalize(normalized, Normalizer.Form.NFC)
                .replaceAll("[\\p{Cf}]", "").toLowerCase(Locale.ROOT);
    }
    private static String compact(String value) { return text(value).replaceAll("[\\s\\p{P}\\p{S}]+", ""); }
}
