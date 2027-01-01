package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.config.SharedHttpClients;
import com.gying.movie.utils.SeasonSearchUtils;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.text.Normalizer;
import com.gying.movie.utils.IcuPool;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.regex.Pattern;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class QuarkAutoSaveClient {

    public static final String MOVIE_COLLECTION_MISMATCH =
            "Quark source title does not match the target; evidence=movie_collection";
    private static final int CONFIG_CHECK_ATTEMPTS = 3;
    private static final long CONFIG_CHECK_RETRY_INTERVAL_MS = 200;
    private static final long CONFIG_CACHE_TTL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
    private static final int MOVIE_DIRECTORY_MAX_DEPTH = 6;
    private static final int MOVIE_DIRECTORY_MAX_COUNT = 64;
    private static final int SEASON_DIRECTORY_MAX_DEPTH = 3;
    private static final int SEASON_DIRECTORY_MAX_COUNT = 64;
    private static final Pattern SEASON_VIDEO_MARKER = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])(?:season\\s*0*|s\\s*0*)[0-9]{1,2}"
                    + "(?:[. _-]*e(?:p)?[. _-]*0*[0-9]{1,3})(?![0-9])(?=$|[^a-z0-9])");
    private static final Pattern MOVIE_COLLECTION_PATTERN = Pattern.compile(
            "(?i)(?:合集|全集|全\\s*[0-9一二两三四五六七八九十]+\\s*部|[0-9一二三四五六七八九十]+\\s*[-~至到]\\s*[0-9一二三四五六七八九十]+\\s*部|collection)");
    private static final Pattern MULTIPLE_FILMS = Pattern.compile("(?:全\\s*(?:[2-9]|[1-9][0-9]|[二两三四五六七八九十]+)\\s*部|电影合集)");
    private static final Pattern COMPLETE_EPISODE_COUNT = Pattern.compile(
            "全\\s*([0-9]{1,3})\\s*集|(?<![0-9])([0-9]{1,3})\\s*集\\s*全");
    private static final Pattern RELEASE_EPISODE = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])(?:season\\s*0*|s\\s*0*)[0-9]{1,2}[. _-]*e(?:p)?[. _-]*0*([0-9]{1,3})(?![a-z0-9])");
    private static final Pattern NUMBERED_RELEASE = Pattern.compile(
            "^([\\p{IsHan}]{2,32})[ ._-]*(?:第\\s*)?([0-9]{1,3})(?:集|[ ._-])");
    private static final int MOVIE_DIRECTORY_MIN_SCORE = 200;
    private static final Pattern DIRECTORY_YEAR_PATTERN = Pattern.compile("(?<!\\d)(?:18|19|20)\\d{2}(?!\\d)");
    private static final Pattern VIDEO_FILE_PATTERN = Pattern.compile(
            "(?i).*\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$");
    private static final Pattern ACCOUNT_UID_FIELD_PATTERN = Pattern.compile("(?:^|;) *__uid *=([^;]*)");
    // Keep opaque Cookie values and this RFC 6265 cookie-octet rule identical to the QQ execution helper.
    private static final Pattern ACCOUNT_UID_VALUE_PATTERN = Pattern.compile(
            "[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]{1,256}");

    private final RestTemplate restTemplate;
    private final RestTemplate accountVerificationTemplate;
    private final QuarkQqFilePlan qqFilePlan;
    private final ObjectMapper objectMapper;
    private final ResourceHubProperties properties;
    private final QuarkMovieDirectoryAiClient directoryAi;
    private final TmdbClient tmdb;
    private final java.util.concurrent.atomic.AtomicReference<CachedConfigData> configCache;

    private record CachedConfigData(String cacheKey, JsonNode data, long expiresAtNanos) { }

    public QuarkAutoSaveClient(RestTemplateBuilder restTemplateBuilder, ObjectMapper objectMapper,
            ResourceHubProperties properties) {
        this(restTemplateBuilder, objectMapper, properties, null);
    }

    public QuarkAutoSaveClient(RestTemplateBuilder restTemplateBuilder, ObjectMapper objectMapper,
            ResourceHubProperties properties, QuarkMovieDirectoryAiClient directoryAi) {
        this(restTemplateBuilder, objectMapper, properties, directoryAi, null);
    }

    @Autowired
    public QuarkAutoSaveClient(RestTemplateBuilder restTemplateBuilder, ObjectMapper objectMapper,
            ResourceHubProperties properties, QuarkMovieDirectoryAiClient directoryAi, TmdbClient tmdb) {
        this.tmdb = tmdb;
        this.restTemplate = buildRestTemplate(restTemplateBuilder, Duration.ofSeconds(10), Duration.ofSeconds(30));
        this.accountVerificationTemplate = new RestTemplate(
                SharedHttpClients.requestFactory(Duration.ofSeconds(5), Duration.ofSeconds(8)));
        this.qqFilePlan = null;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.directoryAi = directoryAi;
        this.configCache = null;
    }

    private static RestTemplate buildRestTemplate(RestTemplateBuilder builder, Duration connectTimeout, Duration readTimeout) {
        RestTemplateBuilder configured = builder.setConnectTimeout(connectTimeout);
        if (configured != null) {
            RestTemplateBuilder withRead = configured.setReadTimeout(readTimeout);
            if (withRead != null) {
                RestTemplate built = withRead.build();
                if (built != null) return built;
            }
        }
        return builder.build();
    }

    // Keep the filtered view and original inventories scoped to one temporary transfer.
    private QuarkAutoSaveClient(QuarkAutoSaveClient base, String blockedKeywords) {
        this.restTemplate = base.restTemplate;
        this.accountVerificationTemplate = base.accountVerificationTemplate;
        this.objectMapper = base.objectMapper;
        this.properties = base.properties;
        this.directoryAi = base.directoryAi;
        this.tmdb = base.tmdb;
        this.configCache = new java.util.concurrent.atomic.AtomicReference<>();
        this.qqFilePlan = new QuarkQqFilePlan(base::loadShareDetailData, blockedKeywords,
                properties.isDriveTorrentEnabled("QUARK"));
    }

    public QuarkAutoSaveClient forQqTransfer(String blockedKeywords) {
        requireConfigured();
        return new QuarkAutoSaveClient(this, blockedKeywords);
    }

    public Map<String, String> buildQqFilePlan(String selectedShareUrl, boolean recursive) {
        if (qqFilePlan == null) throw new IllegalStateException("QUARK_FILE_PLAN_INVALID");
        return qqFilePlan.build(selectedShareUrl, recursive);
    }

    public MaterialFiles.Plan planMaterials(String shareUrl, MaterialFiles files) {
        requireConfigured();
        return new QuarkQqFilePlan(this::loadShareDetailData, files.blocked(), false, files).buildMaterials(shareUrl);
    }

    private void checkFilteredVideos() {
        if (qqFilePlan != null && qqFilePlan.allVideosFiltered()) {
            throw new IllegalStateException("QUARK_FILE_PLAN_FILTERED");
        }
    }

    public void deletePath(String path) {
        requireConfigured();
        if (path == null || path.isBlank() || "/".equals(path.trim())) {
            throw new IllegalArgumentException("Quark delete path is required");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/delete_file")
                .queryParam("token", properties.getQuark().getToken())
                .toUriString();
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(
                    url, new HttpEntity<>(Map.of("path", path.trim()), headers), String.class);
            JsonNode body = objectMapper.readTree(response.getBody());
            if (!body.path("success").asBoolean(false)) {
                String message = body.path("message").asText("Quark temporary file deletion failed");
                if (message.contains("未找到文件")) {
                    return;
                }
                throw new IllegalStateException(message);
            }
        } catch (RestClientException error) {
            throw new IllegalStateException("quark-auto-save delete request failed", error);
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("quark-auto-save delete response parse failed", error);
        }
    }

    public Map<String, Object> buildTaskPayload(String taskName, String shareUrl, String savePath) {
        return buildTaskPayload(taskName, shareUrl, savePath, null);
    }

    public Map<String, Object> buildTaskPayload(
            String taskName,
            String shareUrl,
            String savePath,
            String updateSubdir) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskname", taskName);
        payload.put("shareurl", shareUrl);
        payload.put("savepath", savePath);
        payload.put("pattern", properties.getQuark().getPattern());
        payload.put("replace", properties.getQuark().getReplace());
        payload.put("update_subdir", updateSubdir == null ? "" : updateSubdir.trim());
        payload.put("ignore_extension", false);
        return payload;
    }

    public String resolveSeasonShareUrl(String shareUrl, int season, String sourceTitle) {
        return resolveSeasonShareUrl(shareUrl, season, sourceTitle, sourceTitle);
    }

    public String resolveSeasonShareUrl(
            String shareUrl,
            int season,
            String sourceTitle,
            String seriesTitle) {
        if (season < 1 || season > 99) {
            return shareUrl;
        }
        requireConfigured();
        String baseShareUrl = stripDirectoryFragment(shareUrl);
        String resolved = findSeasonDirectory(
                baseShareUrl,
                shareUrl,
                season,
                seriesTitle,
                0,
                new HashSet<>());
        if (resolved != null) {
            return resolved;
        }
        if (SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, season)
                && !SeasonSearchUtils.hasSeasonCollection(sourceTitle)) {
            return shareUrl;
        }
        if (season == 1 && SeasonSearchUtils.canUseRootForFirstSeason(sourceTitle)) {
            return shareUrl;
        }
        if (season == 1) {
            String rootSeason = resolveUnmarkedFirstSeasonRoot(baseShareUrl, shareUrl, sourceTitle);
            if (rootSeason != null) {
                return rootSeason;
            }
        }
        throw new IllegalStateException("Quark source has no explicit season " + season + " directory");
    }

    public String resolveSeasonShareUrl(String shareUrl, int season, String sourceTitle, String seriesTitle,
            String titleCn, String titleEn, String aliases, Integer year) {
        if (season < 1) return resolveSeriesShareUrl(shareUrl, sourceTitle, seriesTitle, titleCn, titleEn, aliases, year).shareUrl();
        if (season > 99) throw new IllegalArgumentException("Invalid Quark target season");
        if (SeasonSearchUtils.isCollectionResource(sourceTitle)
                && !SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle)) return shareUrl;
        if (shareUrl == null || shareUrl.isBlank()) {
            throw new IllegalStateException("Quark source season share URL is missing");
        }
        Set<String> titles = movieDirectoryTitles(SeasonSearchUtils.baseTitle(titleCn), SeasonSearchUtils.baseTitle(titleEn), aliases);
        addNormalizedTitle(titles, SeasonSearchUtils.baseTitle(seriesTitle));
        if (titles.isEmpty()) throw new IllegalStateException("Quark season target metadata is missing");
        AnnualEpisodeRange annualRange = annualEpisodeRange(seriesTitle, titleCn, titleEn, aliases, season);
        if (annualRange != null) {
            return resolveAnnualAnimeCollection(shareUrl, sourceTitle, aliases, year, season, annualRange);
        }
        if (SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle)) {
            return verifySeriesCollection(shareUrl, season, sourceTitle, seriesTitle, titleCn, titleEn, aliases, year);
        }
        Integer independentOrdinal = season == 1 ? SeasonSearchUtils.independentSequelOrdinal(titleCn) : null;
        boolean ordinalSource = independentOrdinal != null && SeasonSearchUtils.namesIndependentTarget(sourceTitle, titleCn);
        if (SeasonSearchUtils.hasSeasonMarker(sourceTitle) && !SeasonSearchUtils.coversSeason(sourceTitle, season)
                && !(ordinalSource && SeasonSearchUtils.coversSeason(sourceTitle, independentOrdinal))) {
            throw new IllegalStateException("Quark source has no explicit season " + season + " directory: advertised season conflicts; scope=CONFLICT");
        }
        Integer sourceYear = extractDirectoryYear(sourceTitle, titles);
        if (season == 1 && year != null && sourceYear != null && !year.equals(sourceYear)) {
            throw new IllegalStateException("Quark first-season source year does not match the target");
        }
        if (SeasonSearchUtils.hasIndependentTitleConflict(sourceTitle, titleCn)) throw new IllegalStateException(
                "Quark source has no explicit season " + season + " directory or verified episode scope; scope=CONFLICT");
        requireConfigured();
        String baseShareUrl = stripDirectoryFragment(shareUrl);
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scanSeasonDirectories(baseShareUrl, shareUrl, "", "/", null, false, 0, new HashSet<>(), scan);
        if (!scan.complete) throw scan.failure("Quark season directory scan was incomplete; scope=INCOMPLETE", "INCOMPLETE");
        checkFilteredVideos();
        QuarkEpisodeScope.Result episodeScope = QuarkEpisodeScope.resolve(scan.directories, season, sourceTitle,
                titleCn, titleEn, aliases, year, qqFilePlan != null, properties.isDriveTorrentEnabled("QUARK"));
        if (episodeScope.selected() == null && "IDENTITY".equals(episodeScope.reason()) && directoryAi != null) {
            episodeScope = episodeScopeWithAi(scan, season, sourceTitle, titleCn, titleEn, aliases, year, titles, episodeScope);
            if (episodeScope.selected() == null) {
                episodeScope = obfuscatedEpisodeScopeWithAi(scan, season, sourceTitle, titleCn, titleEn, aliases, year, titles, episodeScope);
            }
        }
        if (episodeScope.selected() != null) {
            verifyEpisodeScopeUnchanged(scan, episodeScope);
            return episodeScope.selected().shareUrl();
        }
        String multiSeason = selectMultiSeasonCollection(scan, season, sourceTitle, titles, year);
        if (multiSeason != null) {
            return multiSeason;
        }
        if (Set.of("UNSAFE", "IDENTITY", "CONFLICT").contains(episodeScope.reason() == null ? "" : episodeScope.reason())) throw scan.failure(
                "Quark source has no explicit season " + season + " directory or verified episode scope; scope=" + episodeScope.reason(), episodeScope.reason());
        // Do not fall through and select the predecessor's S01 for an independently catalogued sequel.
        if (ordinalSource && QuarkEpisodeScope.hasIndependentSequelEvidence(scan.directories, independentOrdinal,
                titleCn, titleEn, aliases)) throw new IllegalStateException("Quark source has no explicit season " + season
                + " directory or verified episode scope; scope=" + (episodeScope.reason() == null ? "IDENTITY" : episodeScope.reason()));

        List<SeasonDirectorySnapshot> deterministic = scan.directories.stream()
                .filter(snapshot -> !snapshot.collectionParent())
                .filter(snapshot -> !SeasonSearchUtils.isCollectionResource(snapshot.name()))
                .filter(snapshot -> !seasonPathHasConflict(scan, snapshot, season, titles, year))
                .filter(snapshot -> hasSafeSeasonVideoScope(snapshot.list(), season))
                .filter(snapshot -> seasonVideoDatesMatch(snapshot.list(), titles, year))
                .filter(snapshot -> seasonPathMatchesTitle(scan, snapshot, titles) || snapshot.parentShareUrl() == null
                        && hasTargetTitle(sourceTitle, titles)
                        || hasTargetTitle(sourceTitle, titles) && QuarkEpisodeScope.isQualityDirectory(snapshot.name())
                                && hasDirectTransliteratedOrTitledVideo(snapshot.list(), titles, titleCn, titleEn, aliases)
                        || hasVerifiedProgramSeasonPath(scan, snapshot, sourceTitle, season, titles, year))
                .filter(snapshot -> videosAreTargetOrGeneric(snapshot.list(), titles, titleCn, titleEn, aliases, year, season))
                .filter(snapshot -> hasExplicitSeasonVideos(snapshot.list(), season)
                        || season == 1 || seasonPathHasMarker(scan, snapshot, season, titles)
                        || snapshot.parentShareUrl() == null && SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, season)
                        || hasVerifiedProgramSeasonPath(scan, snapshot, sourceTitle, season, titles, year))
                .filter(snapshot -> !hasNestedDirectories(snapshot.list()))
                .toList();
        if (qqFilePlan != null && hasTargetTitle(sourceTitle, titles)) {
            String programme = nestedProgramSeason(scan, deterministic, sourceTitle, season, titles, year);
            if (programme != null) return programme;
            if (!deterministic.isEmpty()) {
                String combined = completeSeasonFolder(scan, deterministic, season, titles, year);
                if (combined != null) return combined;
            }
        }
        if (deterministic.size() == 1) {
            SeasonDirectorySnapshot selected = deterministic.get(0);
            verifySeasonPathUnchanged(scan, selected);
            return selected.shareUrl();
        }
        if (deterministic.size() > 1) {
            throw scan.failure("Quark source has multiple verified directories for season " + season, "MULTIPLE");
        }

        if (season == 1 && unrelatedMovieCollection(scan, year)) {
            throw new IllegalStateException(MOVIE_COLLECTION_MISMATCH);
        }
        if (season == 1 && qqFilePlan != null && hasTargetTitle(sourceTitle, titles)) {
            String scope = translatedEpisodeScope(scan, sourceTitle, titles, titleCn, titleEn, year);
            if (scope != null) return scope;
        }

        if (directoryAi != null) {
            List<SeasonDirectorySnapshot> eligible = scan.directories.stream()
                    .filter(snapshot -> !snapshot.collectionParent())
                    .filter(snapshot -> !SeasonSearchUtils.isCollectionResource(snapshot.name()))
                    .filter(snapshot -> !seasonPathHasConflict(scan, snapshot, season, titles, year))
                    .filter(snapshot -> seasonVideoDatesMatch(snapshot.list(), titles, year))
                    .filter(snapshot -> hasExplicitSeasonVideos(snapshot.list(), season))
                    .filter(snapshot -> !hasAnySeasonVideoTitleMatch(snapshot.list(), titles))
                    .filter(snapshot -> hasConsistentSeasonVideoTitle(snapshot.list()))
                    .filter(snapshot -> hasPlausibleSeasonIdentity(snapshot, titles, titleEn, sourceTitle))
                    .filter(snapshot -> !hasNestedDirectories(snapshot.list()))
                    .toList();
            if (!eligible.isEmpty() && eligible.size() <= 8) {
                List<QuarkMovieDirectoryAiClient.SeasonCandidate> candidates = new ArrayList<>();
                for (int index = 0; index < eligible.size(); index++) {
                    SeasonDirectorySnapshot snapshot = eligible.get(index);
                    List<String> videos = directVideoNames(snapshot.list()).stream().limit(8).toList();
                    candidates.add(new QuarkMovieDirectoryAiClient.SeasonCandidate(
                            "s" + index, snapshot.path(), List.copyOf(videos)));
                }
                String selectedId = directoryAi.selectSeason(titleCn, titleEn, aliases, year, season, List.copyOf(candidates));
                scan.ai = selectedId == null ? "NO_SELECTION" : "SELECTED";
                if (selectedId != null) {
                    for (int index = 0; index < candidates.size(); index++) {
                        if (!selectedId.equals(candidates.get(index).id())) continue;
                        SeasonDirectorySnapshot selected = eligible.get(index);
                        if (!hasExplicitSeasonVideos(selected.list(), season) || hasNestedDirectories(selected.list())) break;
                        verifySeasonPathUnchanged(scan, selected);
                        return selected.shareUrl();
                    }
                }
            }
            QuarkEpisodeScope.Result obfuscated = obfuscatedEpisodeScopeWithAi(
                    scan, season, sourceTitle, titleCn, titleEn, aliases, year, titles, QuarkEpisodeScope.Result.refused(null));
            if (obfuscated.selected() != null) {
                verifyEpisodeScopeUnchanged(scan, obfuscated);
                return obfuscated.selected().shareUrl();
            }
        }
        String reason = episodeScope.reason();
        if (reason == null) reason = scan.directories.stream().noneMatch(d -> !directVideoNames(d.list()).isEmpty()) ? "EMPTY" : "IDENTITY";
        throw scan.failure("Quark source has no explicit season " + season + " directory or verified episode scope; scope=" + reason, reason);
    }

    public MovieShareSelection resolveSeriesShareUrl(String shareUrl, String sourceTitle, String seriesTitle,
            String titleCn, String titleEn, String aliases, Integer year) {
        SeasonSearchUtils.SeasonQuery canonical = SeasonSearchUtils.parse(titleCn);
        int inferred = canonical == null ? 0 : canonical.season();
        if (inferred == 0 && !SeasonSearchUtils.hasSeasonCollection(sourceTitle)
                && !SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle)) {
            for (int n = 1; n <= 99; n++) if (SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, n)) {
                if (inferred != 0) { inferred = 0; break; }
                inferred = n;
            }
        }
        if (inferred > 0) return new MovieShareSelection(resolveSeasonShareUrl(shareUrl, inferred, sourceTitle,
                seriesTitle, titleCn, titleEn, aliases, year), true);
        if (shareUrl == null || shareUrl.isBlank() || SeasonSearchUtils.hasIndependentTitleConflict(sourceTitle, titleCn))
            throw new IllegalStateException("Quark source target series directory could not be identified; scope=IDENTITY");
        requireConfigured();
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scanSeasonDirectories(stripDirectoryFragment(shareUrl), shareUrl, "", "/", null, false, 0, new HashSet<>(), scan);
        if (!scan.complete) throw new IllegalStateException("Quark season directory scan was incomplete; scope=INCOMPLETE");
        checkFilteredVideos();
        QuarkEpisodeScope.Result scope = QuarkEpisodeScope.resolve(scan.directories, 0, sourceTitle,
                titleCn, titleEn, aliases, year, qqFilePlan != null, properties.isDriveTorrentEnabled("QUARK"));
        if (scope.selected() != null) {
            verifyEpisodeScopeUnchanged(scan, scope);
            return new MovieShareSelection(scope.selected().shareUrl(), true);
        }
        Set<String> seriesTitles = movieDirectoryTitles(SeasonSearchUtils.baseTitle(titleCn), SeasonSearchUtils.baseTitle(titleEn), aliases);
        addNormalizedTitle(seriesTitles, SeasonSearchUtils.baseTitle(seriesTitle));
        String multiSeason = selectMultiSeasonCollection(scan, 0, sourceTitle, seriesTitles, year);
        if (multiSeason != null) {
            return new MovieShareSelection(multiSeason, true);
        }
        String reason = scope.reason() == null ? scan.directories.stream().noneMatch(d -> !directVideoNames(d.list()).isEmpty())
                ? "EMPTY" : "IDENTITY" : scope.reason();
        throw new IllegalStateException("Quark source target series directory could not be identified; scope=" + reason);
    }

    private String selectMultiSeasonCollection(SeasonDirectoryScan scan, int season, String sourceTitle,
            Set<String> titles, Integer year) {
        if (!scan.complete || titles.isEmpty() || unrelatedMovieCollection(scan, year)) return null;
        boolean sourceAdvertisesCollection = SeasonSearchUtils.isCollectionResource(sourceTitle)
                || SeasonSearchUtils.requiresSeriesCollectionVerification(sourceTitle);
        List<SeasonDirectorySnapshot> candidates = new ArrayList<>();
        for (SeasonDirectorySnapshot scope : scan.directories) {
            if (!hasSubtreeVideos(scan, scope)) continue;
            boolean anchored = hasTargetTitleOrPinyin(scope.name(), titles)
                    || seasonPathMatchesTitle(scan, scope, titles)
                    || scope.parentShareUrl() == null && hasTargetTitle(sourceTitle, titles);
            if (!anchored) continue;
            boolean explicitCollectionDir = !scope.name().isBlank()
                    && (SeasonSearchUtils.isCollectionResource(scope.name())
                            || SeasonSearchUtils.requiresSeriesCollectionVerification(scope.name()));
            if (!explicitCollectionDir && !scope.name().isBlank()
                    && SeasonSearchUtils.hasSeasonMarker(scope.name())
                    && !SeasonSearchUtils.hasSeasonCollection(scope.name())) {
                continue;
            }
            Set<Integer> distinctSeasons = distinctSubtreeSeasons(scan, scope);
            boolean multiSeasonTree = distinctSeasons.size() >= 2;
            if (!explicitCollectionDir && !multiSeasonTree && !(scope.parentShareUrl() == null && sourceAdvertisesCollection)) {
                continue;
            }
            if (season > 0) {
                Set<Integer> advertised = new LinkedHashSet<>();
                advertised.addAll(SeasonSearchUtils.collectionSeasons(scope.name()));
                advertised.addAll(SeasonSearchUtils.seriesCollectionSeasons(scope.name()));
                if (!advertised.isEmpty() && !advertised.contains(season)) continue;
                if (!distinctSeasons.isEmpty() && !distinctSeasons.contains(season) && distinctSeasons.size() == 1) continue;
                if (multiSeasonTree && !explicitCollectionDir && !distinctSeasons.contains(season)) continue;
            }
            candidates.add(scope);
        }
        List<SeasonDirectorySnapshot> outermost = candidates.stream()
                .filter(candidate -> candidates.stream().noneMatch(other ->
                        other != candidate && scopeContains(scan, other.shareUrl(), candidate.shareUrl())))
                .toList();
        if (outermost.size() != 1) return null;
        SeasonDirectorySnapshot selected = outermost.get(0);
        verifySeasonPathUnchanged(scan, selected);
        return selected.shareUrl();
    }

    private boolean hasSubtreeVideos(SeasonDirectoryScan scan, SeasonDirectorySnapshot scope) {
        for (SeasonDirectorySnapshot dir : scan.directories) {
            if (scopeContains(scan, scope.shareUrl(), dir.shareUrl()) && !directVideoNames(dir.list()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private Set<Integer> distinctSubtreeSeasons(SeasonDirectoryScan scan, SeasonDirectorySnapshot scope) {
        Set<Integer> seasons = new LinkedHashSet<>();
        for (SeasonDirectorySnapshot dir : scan.directories) {
            if (dir.shareUrl().equals(scope.shareUrl()) || !scopeContains(scan, scope.shareUrl(), dir.shareUrl())) continue;
            if (!hasSubtreeVideos(scan, dir)) continue;
            if (hasSingleSeasonAncestorBetween(scan, scope, dir)) continue;
            if (SeasonSearchUtils.hasSeasonMarker(dir.name()) && !SeasonSearchUtils.hasSeasonCollection(dir.name())) {
                for (int n = 1; n <= 99; n++) {
                    if (SeasonSearchUtils.explicitlyMatchesSeason(dir.name(), n)) {
                        seasons.add(n);
                        break;
                    }
                }
            }
        }
        return seasons;
    }

    private boolean hasSingleSeasonAncestorBetween(SeasonDirectoryScan scan, SeasonDirectorySnapshot scope,
            SeasonDirectorySnapshot leaf) {
        String parentUrl = leaf.parentShareUrl();
        int depth = 0;
        while (parentUrl != null && !parentUrl.equals(scope.shareUrl()) && ++depth <= 64) {
            String lookup = parentUrl;
            SeasonDirectorySnapshot parent = scan.directories.stream()
                    .filter(d -> lookup.equals(d.shareUrl())).findFirst().orElse(null);
            if (parent == null) return true;
            if (!parent.name().isBlank() && SeasonSearchUtils.hasSeasonMarker(parent.name())
                    && !SeasonSearchUtils.hasSeasonCollection(parent.name())) {
                return true;
            }
            parentUrl = parent.parentShareUrl();
        }
        return false;
    }

    private record AnnualEpisodeRange(int firstEpisode, int lastEpisode, String titleCn,
            String titleEn, Set<String> titles) { }

    private record AnnualEpisodeEvidence(String shareUrl, int episode, String name) { }

    private AnnualEpisodeRange annualEpisodeRange(String seriesTitle, String titleCn, String titleEn,
            String aliases, int season) {
        Pattern annual = Pattern.compile("年番\\s*(?:第\\s*)?([0-9〇零一二两三四五六七八九十]{1,3})(?:年|季)?");
        boolean annualLabel = false;
        for (String value : new String[] {titleCn, titleEn, seriesTitle}) {
            if (value == null) continue;
            Matcher marker = annual.matcher(mediaText(value));
            while (marker.find()) {
                if (!SeasonSearchUtils.explicitlyMatchesSeason("第" + marker.group(1) + "季", season)) {
                    throw unverifiedAnnualSeason(season);
                }
                annualLabel = true;
            }
        }
        if (!annualLabel) return null;
        Pattern range = Pattern.compile("(?:第\\s*)?([0-9]{1,4})\\s*[-~～至到]\\s*([0-9]{1,4})\\s*集");
        Set<String> ranges = new LinkedHashSet<>();
        for (String value : new String[] {titleCn, titleEn}) {
            if (value == null) continue;
            Matcher marker = range.matcher(mediaText(value));
            while (marker.find()) ranges.add(marker.group(1) + ":" + marker.group(2));
        }
        if (ranges.isEmpty()) return null;
        if (ranges.size() != 1) throw unverifiedAnnualSeason(season);
        String[] numbers = ranges.iterator().next().split(":");
        int first = Integer.parseInt(numbers[0]);
        int last = Integer.parseInt(numbers[1]);
        if (first < 1 || last < first || last > 9999) throw unverifiedAnnualSeason(season);
        String baseCn = annualBaseTitle(titleCn, season);
        String baseEn = null;
        if (titleEn != null) {
            for (String part : titleEn.split("[/|]+")) {
                String candidate = annualBaseTitle(part, season);
                if (candidate != null && candidate.matches("(?s).*[a-zA-Z].*")) baseEn = candidate;
            }
        }
        Set<String> titles = movieDirectoryTitles(baseCn, baseEn, aliases);
        addNormalizedTitle(titles, annualBaseTitle(seriesTitle, season));
        if (titles.isEmpty()) throw unverifiedAnnualSeason(season);
        return new AnnualEpisodeRange(first, last, baseCn, baseEn, Set.copyOf(titles));
    }

    private String annualBaseTitle(String value, int season) {
        if (value == null) return null;
        return mediaText(value)
                .replaceAll("(?:第\\s*)?[0-9]{1,4}\\s*[-~～至到]\\s*[0-9]{1,4}\\s*集", " ")
                .replaceAll("\\s*年番\\s*(?:第\\s*)?[0-9〇零一二两三四五六七八九十]*(?:年|季)?\\s*$", "")
                .replaceFirst("(?i)\\s+(?:season\\s*)?0*" + season + "\\s*$", "")
                .replaceAll("^[\\s\\p{P}\\p{S}]+|[\\s\\p{P}\\p{S}]+$", "").trim();
    }

    private String resolveAnnualAnimeCollection(String shareUrl, String sourceTitle, String aliases, Integer year,
            int season, AnnualEpisodeRange target) {
        if (year == null || sourceTitle == null || !hasTargetTitle(sourceTitle, target.titles())
                || SeasonSearchUtils.hasSeasonMarker(sourceTitle) && !SeasonSearchUtils.coversSeason(sourceTitle, season)) {
            throw unverifiedAnnualSeason(season);
        }
        Integer sourceYear = extractDirectoryYear(sourceTitle, target.titles());
        if (sourceYear != null && sourceYear > year) throw unverifiedAnnualSeason(season);
        requireConfigured();
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scanAnnualDirectoryTree(stripDirectoryFragment(shareUrl), shareUrl, "", "/", null,
                0, new HashSet<>(), scan);
        if (!scan.complete) throw unverifiedAnnualSeason(season);
        checkFilteredVideos();
        List<AnnualEpisodeEvidence> episodes = new ArrayList<>();
        List<SeasonDirectorySnapshot> encrypted = new ArrayList<>();
        for (SeasonDirectorySnapshot directory : scan.directories) {
            if (!directory.name().isBlank()) {
                if (SeasonSearchUtils.hasSeasonMarker(directory.name())
                        && !SeasonSearchUtils.coversSeason(directory.name(), season)) throw unverifiedAnnualSeason(season);
                Integer directoryYear = extractDirectoryYear(directory.name(), target.titles());
                if (directoryYear != null && directoryYear > year) throw unverifiedAnnualSeason(season);
                if (!isAnnualEpisodeDirectory(directory.name(), target.lastEpisode(), year)) {
                    if (!hasTargetTitle(directory.name(), target.titles())) {
                        if (!hasPlausibleEncryptedLabel(directory.name(), target.titleCn())) throw unverifiedAnnualSeason(season);
                        encrypted.add(directory);
                    }
                }
            }
            for (JsonNode item : directory.list()) {
                if (item.path("dir").asBoolean(false)) continue;
                String name = item.path("file_name").asText("");
                if (!isVideoFile(name)) continue;
                Integer episode = annualEpisodeNumber(name, target, year, season);
                if (episode == null || episode < 1 || episode > target.lastEpisode()) throw unverifiedAnnualSeason(season);
                episodes.add(new AnnualEpisodeEvidence(directory.shareUrl(), episode, name));
            }
        }
        if (episodes.isEmpty() || episodes.stream().noneMatch(video -> video.episode() >= target.firstEpisode())) {
            throw unverifiedAnnualSeason(season);
        }
        // The original scope is retained only after every archive branch has been accounted for.
        if (encrypted.size() > 1) throw unverifiedAnnualSeason(season);
        if (!encrypted.isEmpty()) {
            SeasonDirectorySnapshot candidate = encrypted.get(0);
            if (directoryAi == null || candidate.path().length() > 600) throw unverifiedAnnualSeason(season);
            List<String> samples = episodes.stream()
                    .filter(video -> video.episode() >= target.firstEpisode())
                    .filter(video -> scopeContains(scan, candidate.shareUrl(), video.shareUrl()))
                    .sorted(Comparator.comparingInt(AnnualEpisodeEvidence::episode).thenComparing(AnnualEpisodeEvidence::name))
                    .map(AnnualEpisodeEvidence::name).distinct().limit(8).toList();
            if (samples.isEmpty()) throw unverifiedAnnualSeason(season);
            String selected = directoryAi.selectAnnualAnimeSeries(target.titleCn(), target.titleEn(), aliases, year,
                    season, target.firstEpisode(), target.lastEpisode(), List.of(
                            new QuarkMovieDirectoryAiClient.SeasonCandidate("a0", candidate.path(), samples)));
            if (!"a0".equals(selected)) throw unverifiedAnnualSeason(season);
        }
        for (SeasonDirectorySnapshot observed : scan.directories) {
            JsonNode fresh = getShareDetailData(observed.shareUrl()).path("list");
            if (!fresh.isArray() || !directoryInventory(observed.list()).equals(directoryInventory(fresh))) {
                throw unverifiedAnnualSeason(season);
            }
        }
        return shareUrl;
    }

    private void scanAnnualDirectoryTree(String baseShareUrl, String currentShareUrl, String name, String path,
            String parentShareUrl, int depth, Set<String> visited, SeasonDirectoryScan scan) {
        if (!visited.add(currentShareUrl) || visited.size() > SEASON_DIRECTORY_MAX_COUNT) {
            scan.complete = false;
            return;
        }
        JsonNode list = getShareDetailData(currentShareUrl).path("list");
        if (!list.isArray() || list.size() > 256 || scan.annualItems + list.size() > 2048) {
            scan.complete = false;
            return;
        }
        scan.annualItems += list.size();
        scan.directories.add(new SeasonDirectorySnapshot(currentShareUrl, parentShareUrl, name, path,
                list.deepCopy(), false));
        for (JsonNode item : list) {
            if (!item.path("dir").asBoolean(false)) continue;
            String fid = item.path("fid").asText("");
            if (depth >= SEASON_DIRECTORY_MAX_DEPTH || !fid.matches("[A-Za-z0-9_-]{1,128}")) {
                scan.complete = false;
                return;
            }
            String childName = item.path("file_name").asText("");
            scanAnnualDirectoryTree(baseShareUrl, baseShareUrl + "#/list/share/" + fid, childName,
                    "/".equals(path) ? path + childName : path + "/" + childName,
                    currentShareUrl, depth + 1, visited, scan);
            if (!scan.complete) return;
        }
    }

    private boolean isAnnualEpisodeDirectory(String name, int lastEpisode, int year) {
        String text = mediaText(name).replaceAll("^[\\s\\p{P}\\p{S}]+|[\\s\\p{P}\\p{S}]+$", "");
        Matcher range = Pattern.compile("^([0-9]{1,4})\\s*[-~～至到]\\s*([0-9]{1,4})(?:\\s*集)?(.*)$").matcher(text);
        if (range.matches()) {
            int first = Integer.parseInt(range.group(1));
            int last = Integer.parseInt(range.group(2));
            return first >= 1 && first <= last && last <= lastEpisode && isQualityDescription(range.group(3));
        }
        if (text.matches("[0-9]{1,4}")) {
            int episode = Integer.parseInt(text);
            return episode >= 1 && episode <= lastEpisode;
        }
        return isPureQualityMovieVideo(text + ".mkv", year);
    }

    private Integer annualEpisodeNumber(String name, AnnualEpisodeRange target, int year, int season) {
        if (name == null || name.length() > 220 || !isVideoFile(name)) return null;
        String text = mediaText(name).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (text.matches("(?s).*[\\r\\n/\\\\].*")
                || SeasonSearchUtils.hasSeasonMarker(text) && !SeasonSearchUtils.coversSeason(text, season)) return null;
        Integer videoSeason = SeasonSearchUtils.explicitVideoSeason(text);
        if (SEASON_VIDEO_MARKER.matcher(text).find() && (videoSeason == null || videoSeason != season)) return null;
        text = stripMediaTitles(text, target.titles()).replaceFirst("^[\\s\\p{P}\\p{S}]+", "");
        Matcher episode = Pattern.compile("(?i)^(?:(?:s|season)\\s*0*[0-9]{1,2}[. _-]*e(?:p)?[. _-]*"
                + "|(?:episode|ep|e)[. _-]*|第\\s*)?0*([0-9]{1,4})(?![0-9])(?:\\s*集)?(.*)$").matcher(text);
        if (!episode.matches()) return null;
        int number = Integer.parseInt(episode.group(1));
        String tail = episode.group(2).replaceFirst("\\s*[（(][0-9]{1,2}[）)]\\s*$", "");
        Matcher years = DIRECTORY_YEAR_PATTERN.matcher(tail);
        while (years.find()) {
            int observed = Integer.parseInt(years.group());
            if (observed > year || number >= target.firstEpisode() && observed != year) return null;
        }
        tail = DIRECTORY_YEAR_PATTERN.matcher(tail).replaceAll(" ");
        return isQualityDescription(tail) ? number : null;
    }

    private boolean scopeContains(SeasonDirectoryScan scan, String scope, String leaf) {
        String current = leaf;
        while (current != null) {
            if (scope.equals(current)) return true;
            String value = current;
            SeasonDirectorySnapshot directory = scan.directories.stream()
                    .filter(snapshot -> value.equals(snapshot.shareUrl())).findFirst().orElse(null);
            current = directory == null ? null : directory.parentShareUrl();
        }
        return false;
    }

    private boolean isQualityDescription(String value) {
        return stripMediaTechnicalTokens(value)
                .replaceAll("(?i)(?<![a-z])(?:dv|dolby[. _-]*vision|hq|[0-9]{1,3}fps)(?![a-z])", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "").isBlank();
    }

    private IllegalStateException unverifiedAnnualSeason(int season) {
        return new IllegalStateException("Quark source has no explicit season " + season + " directory or verified episode scope");
    }

    public MovieShareSelection resolveProgramShareUrl(String shareUrl, String sourceTitle, String seriesTitle,
            String titleCn, String titleEn, String aliases, Integer year) {
        Set<String> titles = movieDirectoryTitles(SeasonSearchUtils.baseTitle(titleCn), SeasonSearchUtils.baseTitle(titleEn), aliases);
        addNormalizedTitle(titles, SeasonSearchUtils.baseTitle(seriesTitle));
        if (shareUrl == null || shareUrl.isBlank() || year == null || year < 1800 || year > 2099 || titles.isEmpty()
                || !hasProgramSourceIdentity(sourceTitle, titles)
                || SeasonSearchUtils.hasSeasonMarker(sourceTitle)
                || !mediaHeaderYearMatches(sourceTitle, titles, year)) throw unverifiedProgramScope();
        requireConfigured();
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scanSeasonDirectories(stripDirectoryFragment(shareUrl), shareUrl, "", "/", null, false, 0, new HashSet<>(), scan);
        if (!scan.complete) throw unverifiedProgramScope();
        checkFilteredVideos();
        int items = 0;
        int videos = 0;
        for (SeasonDirectorySnapshot directory : scan.directories) {
            items += directory.list().size();
            if (directory.list().size() > 256 || items > 2048
                    || !mediaHeaderYearMatches(directory.name(), titles, year)
                    || SeasonSearchUtils.hasSeasonMarker(directory.name())
                    || !directory.name().isBlank() && !isProgramDirectoryName(directory.name(), titles, year)) {
                throw unverifiedProgramScope();
            }
            int dirMainVideos = 0;
            List<String> companionVideos = new ArrayList<>();
            for (String video : directVideoNames(directory.list())) {
                if (isProgramEpisodeName(video, titles, year, 0, false)) {
                    dirMainVideos++;
                    videos++;
                } else {
                    companionVideos.add(video);
                }
            }
            if (!companionVideos.isEmpty()) {
                if (dirMainVideos == 0 || !hasNamedProgramAncestor(scan, directory, titles)) throw unverifiedProgramScope();
                for (String companion : companionVideos) {
                    if (!isDatedProgramCompanionVideo(companion, titles, year)) throw unverifiedProgramScope();
                    videos++;
                }
            }
        }
        if (videos == 0) throw unverifiedProgramScope();
        for (SeasonDirectorySnapshot directory : scan.directories) {
            JsonNode fresh = getShareDetailData(directory.shareUrl()).path("list");
            if (!directoryInventory(directory.list()).equals(directoryInventory(fresh))) throw unverifiedProgramScope();
        }
        // Recursion is enabled only after every directory and video in the original scope was verified.
        return new MovieShareSelection(shareUrl, true);
    }

    private IllegalStateException unverifiedProgramScope() {
        return new IllegalStateException("Quark source program video scope could not be verified");
    }

    private boolean hasProgramSourceIdentity(String value, Set<String> titles) {
        if (value == null || value.isBlank()) return false;
        String heading = mediaText(value).trim()
                .replaceFirst("^[\\p{S}\\s]*(?:\\[|【)(?:综艺|综艺节目|真人秀|节目)(?:\\]|】)\\s*", "")
                .replaceFirst("^[\\p{P}\\p{S}\\s]+", "")
                .replaceFirst("^[0-9]{1,3}[.、 _-]+", "");
        String normalized = normalizeDirectoryTitle(heading).replaceAll("[\\p{S}]", "");
        for (String title : titles.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            if (!normalized.startsWith(title)) continue;
            String tail = normalized.substring(title.length());
            if (tail.isBlank() || tail.matches("(?i)(?:(?:18|19|20)[0-9]{2}|第|season|s[0-9]|全[0-9一二两三四五六七八九十]"
                    + "|更新|更|4k|8k|1080p|2160p|芒臻|臻彩|高清|高码|国语|中字|综艺|真人秀).*")) return true;
        }
        return false;
    }

    private boolean isProgramDirectoryName(String value, Set<String> titles, Integer year) {
        if (value == null || value.isBlank()) return true;
        String name = mediaText(value).trim();
        if (name.length() > 512 || name.matches("(?s).*[\\r\\n/\\\\].*")) return false;
        if (hasProgramSourceIdentity(name, titles) || hasPlausibleProgramLabel(name, titles)) return true;
        MediaDateEvidence dates = stripMediaDates(name, year);
        if (!dates.valid()) return false;
        String qualityLabel = dates.remaining().replaceFirst("[（(]\\s*(?:戳|点我|点击)\\s*[）)]\\s*$", "")
                .replace("超高清", "高清");
        String transparent = stripMediaTechnicalTokens(qualityLabel)
                .replaceAll("(?i)(?:第\\s*[0-9〇零一二两三四五六七八九十]{1,6}\\s*(?:期|集)|字幕|subtitles?|subs|正片|视频)", "")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return transparent.isBlank() || transparent.matches("[0-9]{1,8}");
    }

    private boolean hasPlausibleProgramLabel(String value, Set<String> titles) {
        String name = mediaText(value).replaceAll("第\\s*[0-9〇零一二两三四五六七八九十]+\\s*季", "")
                .replaceAll("(?i)(?<![a-z0-9])(?:season|s)\\s*0*[0-9]{1,2}(?![a-z0-9])", "")
                .replaceAll("(?<![0-9])(?:18|19|20)[0-9]{2}(?![0-9])", "");
        String spelling = stripMediaTechnicalTokens(name).replaceAll("(?i)(?:dv|[0-9]{1,3}fps|软字幕|硬字幕|字幕|正片)", "")
                .replaceFirst("[（(][0-9]{1,2}[）)]\\s*$", "");
        if (titles.stream().anyMatch(title -> com.gying.movie.utils.ObfuscatedTitleMatcher.matchesMixedSpelling(spelling, title)
                || com.gying.movie.utils.ObfuscatedTitleMatcher.matches(spelling, title))) return true;
        String han = name.replaceAll("[^\\p{IsHan}]", "");
        if (han.length() < 2) return false;
        String latin = name.replaceAll("[^a-zA-Z]", "");
        if (latin.length() > 12 || !latin.matches("[A-Z]*")) return false;
        boolean splitHan = Pattern.compile("\\p{IsHan}[^\\p{IsHan}a-zA-Z0-9]{1,8}\\p{IsHan}").matcher(name).find();
        for (String title : titles) {
            String target = title.replaceAll("[^\\p{IsHan}]", "");
            if (target.length() < 3) continue;
            if (target.startsWith(han) && !name.matches("[\\p{IsHan}\\s]+")) return true;
            if (splitHan && han.startsWith(target.substring(0, target.length() - 1))
                    && han.length() <= target.length() + 1) return true;
        }
        return false;
    }

    private boolean hasVerifiedProgramSeasonPath(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf,
            String sourceTitle, int season, Set<String> titles, Integer year) {
        List<String> videos = directVideoNames(leaf.list());
        return !videos.isEmpty() && hasProgramSeasonIdentity(scan, leaf, sourceTitle, season, titles, year)
                && videos.stream().allMatch(video -> isProgramEpisodeName(video, titles, year, season, true));
    }

    private boolean hasProgramSeasonIdentity(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf,
            String sourceTitle, int season, Set<String> titles, Integer year) {
        if (!hasProgramSourceIdentity(sourceTitle, titles) || !mediaHeaderYearMatches(sourceTitle, titles, year)) return false;
        boolean sourceSeason = false;
        for (int candidate = 1; candidate <= 99; candidate++) {
            if (!SeasonSearchUtils.explicitlyMatchesSeason(sourceTitle, candidate)) continue;
            if (candidate != season) return false;
            sourceSeason = true;
        }
        if (!sourceSeason && !seasonPathHasMarker(scan, leaf, season, titles)) return false;
        boolean identity = leaf.parentShareUrl() == null;
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (!current.name().isBlank()) {
                if (!mediaHeaderYearMatches(current.name(), titles, year)
                        || !isProgramDirectoryName(current.name(), titles, year)) return false;
                identity |= hasProgramSourceIdentity(current.name(), titles) || hasPlausibleProgramLabel(current.name(), titles);
            }
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
            if (parent != null && current == null) return false;
        }
        return identity;
    }

    private boolean mediaHeaderYearMatches(String value, Set<String> titles, Integer year) {
        if (value == null || value.isBlank()) return true;
        String text = stripMediaTechnicalTokens(stripMediaTitles(mediaText(value), titles));
        MediaDateEvidence dates = stripMediaDates(text, year);
        if (!dates.valid()) return false;
        Matcher years = DIRECTORY_YEAR_PATTERN.matcher(dates.remaining());
        while (years.find()) if (year != null && Integer.parseInt(years.group()) != year) return false;
        return true;
    }

    private boolean seasonVideoDatesMatch(JsonNode list, Set<String> titles, Integer year) {
        for (String video : directVideoNames(list)) {
            if (!mediaHeaderYearMatches(video, titles, year)) return false;
        }
        return true;
    }

    private boolean isProgramEpisodeName(String video, Set<String> titles, Integer year, Integer season, boolean requirePeriod) {
        if (video == null || video.length() > 512 || !isVideoFile(video)) return false;
        String name = mediaText(video).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "")
                .replaceFirst("\\s*[（(][1-9][0-9]?[）)]\\s*$", "");
        if (name.matches("(?s).*[\\r\\n/\\\\].*")) return false;
        Integer explicit = SeasonSearchUtils.explicitVideoSeason(name);
        if (SEASON_VIDEO_MARKER.matcher(name).find() && explicit == null) return false;
        if (season != null && (season == 0 && SeasonSearchUtils.hasSeasonMarker(name)
                || season > 0 && SeasonSearchUtils.hasSeasonMarker(name) && !SeasonSearchUtils.coversSeason(name, season))) return false;
        for (int candidate = 1; candidate <= 99; candidate++) {
            if (season != null && season > 0 && candidate != season
                    && SeasonSearchUtils.explicitlyMatchesSeason(name, candidate)) return false;
        }
        String withoutTitle = stripMediaTitles(name, titles);
        boolean named = !withoutTitle.equals(name);
        withoutTitle = SEASON_VIDEO_MARKER.matcher(withoutTitle).replaceAll(" ")
                .replaceAll("第\\s*[0-9〇零一二两三四五六七八九十]+\\s*季", " ")
                .replaceAll("(?i)(?<![a-z0-9])(?:season|s)\\s*0*[0-9]{1,2}(?![a-z0-9])", " ");
        MediaDateEvidence dates = stripMediaDates(withoutTitle, year);
        if (!dates.valid()) return false;
        String content = dates.remaining();
        int colon = content.indexOf(':');
        String head = colon < 0 ? content : content.substring(0, colon);
        if (head.contains("真心话")) {
            if (!dates.present()) return false;
            head = head.replaceFirst("(?<![\\p{IsHan}])真心话\\s+[\\p{IsHan}]{2,4}(?=$|[\\s\\p{P}\\p{S}])", "真心话");
        }
        Matcher periods = MEDIA_PERIOD_MARKER.matcher(head);
        boolean period = periods.find() || MEDIA_PROGRAM_EDITION.matcher(head).find();
        if (colon >= 0) {
            String description = content.substring(colon + 1).trim();
            if (!period || !hasSafeProgramDescription(description, titles)) return false;
        }
        head = stripMediaTechnicalTokens(head);
        Matcher literalYears = DIRECTORY_YEAR_PATTERN.matcher(head);
        while (literalYears.find()) if (year != null && Integer.parseInt(literalYears.group()) != year) return false;
        head = DIRECTORY_YEAR_PATTERN.matcher(head).replaceAll(" ");
        boolean englishEpisode = Pattern.compile("(?i)(?<![a-z0-9])(?:episode|ep|e)\\s*0*[0-9]{1,3}(?![0-9])").matcher(head).find();
        head = MEDIA_PERIOD_MARKER.matcher(head).replaceAll(" ");
        head = MEDIA_PROGRAM_EDITION.matcher(head).replaceAll(" ")
                .replaceAll("(?i)(?<![a-z0-9])(?:episode|ep|e)\\s*0*[0-9]{1,3}(?![0-9])", " ")
                .replaceAll("(?:上|下|中)(?:半集|集|期|篇)?", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        boolean evidence = dates.present() || period || englishEpisode || explicit != null;
        String remainingTitle = head;
        if (evidence && titles.stream().anyMatch(title -> com.gying.movie.utils.ObfuscatedTitleMatcher.matchesMixedSpelling(remainingTitle, title))) {
            head = "";
            named = true;
        }
        return head.isBlank() && (evidence || named) && (!requirePeriod || evidence);
    }

    private boolean hasSafeProgramDescription(String description, Set<String> titles) {
        if (description.isBlank() || description.length() > 240
                || !description.matches("[\\p{IsHan}a-zA-Z0-9\\s\\p{P}\\p{S}]+")
                || !Pattern.compile("\\p{IsHan}").matcher(description).find()
                || SeasonSearchUtils.hasSeasonMarker(description)) return false;
        Set<String> allowedWords = Set.of("pk", "ktv", "ai", "vip", "cp", "vlog", "mv", "dj", "mc", "npc", "mbti", "bgm");
        Matcher words = Pattern.compile("[a-zA-Z]+").matcher(description);
        while (words.find()) if (!allowedWords.contains(words.group().toLowerCase(java.util.Locale.ROOT))) return false;
        Matcher namedShows = Pattern.compile("《([^》]+)》").matcher(description);
        while (namedShows.find()) if (!titles.contains(normalizeDirectoryTitle(namedShows.group(1)))) return false;
        return true;
    }

    private String mediaText(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).replaceAll("[\\p{Cf}]", "");
    }

    private String stripMediaTitles(String value, Set<String> titles) {
        String result = value;
        for (String title : titles.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            StringBuilder expression = new StringBuilder();
            for (int index = 0; index < title.length(); index++) {
                if (index > 0) expression.append("[\\s\\p{P}\\p{S}]*");
                expression.append(Pattern.quote(title.substring(index, index + 1)));
            }
            result = Pattern.compile(expression.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(result).replaceAll(" ");
        }
        return result;
    }

    private static final String MEDIA_TECHNICAL_TOKENS = "(?:[0-9]{3,4}\\s*[x×]\\s*[0-9]{3,4}|4320p|2160p|1080[pi]|720p|480p|4k|8k"
            + "|web[. _-]*dl|web[. _-]*rip|bluray|blu[. _-]*ray|remux|hdtv|uhd|sdr|hdr10\\+?|hdr|hevc|avc|h[. _-]?26[45]|x26[45]"
            + "|aac(?:[. _-]*[257]\\.[01])?|eac3|ac3|ddp?(?:[. _-]*[257]\\.[01])?|dts(?:[. _-]*hd)?(?:[. _-]*ma)?(?:[. _-]*[257]\\.[01])?"
            + "|高码率|高码|高清|超清|蓝光|芒臻|臻彩max|臻彩|杜比视界|国语|粤语|英语|韩语|日语|中字|中文字幕|中英双字|中英字幕|双语|内封字幕|软字幕|硬字幕|简体|繁体)";
    private static final Pattern MEDIA_TECHNICAL = Pattern.compile(MEDIA_TECHNICAL_TOKENS, Pattern.CASE_INSENSITIVE);
    // Do not consume an audio token inside a movie name, e.g. DD in Maddy.
    private static final Pattern MOVIE_RELEASE_TECHNICAL = Pattern.compile("(?i)(?<![a-z])(?:" + MEDIA_TECHNICAL_TOKENS
            + "|atmos|truehd|dv|dolby[. _-]*vision|hq|[0-9]{1,3}fps|[0-9]{1,2}bit)(?![a-z])");

    private String stripMediaTechnicalTokens(String value) {
        return MEDIA_TECHNICAL.matcher(value).replaceAll(" ");
    }

    private MediaDateEvidence stripMediaDates(String value, Integer expectedYear) {
        String remaining = value;
        boolean present = false;
        for (Pattern pattern : List.of(MEDIA_FULL_DATE, MEDIA_COMPACT_DATE, MEDIA_SHORT_PERIOD_DATE)) {
            Matcher dates = pattern.matcher(remaining);
            StringBuilder replaced = new StringBuilder();
            while (dates.find()) {
                int dateYear;
                int month;
                int day;
                if (pattern == MEDIA_SHORT_PERIOD_DATE) {
                    if (expectedYear == null) return new MediaDateEvidence(value, true, false);
                    dateYear = expectedYear;
                    month = Integer.parseInt(dates.group(1));
                    day = Integer.parseInt(dates.group(2));
                } else {
                    dateYear = Integer.parseInt(dates.group(1));
                    month = Integer.parseInt(dates.group(2));
                    day = Integer.parseInt(dates.group(3));
                }
                try {
                    java.time.LocalDate.of(dateYear, month, day);
                } catch (java.time.DateTimeException invalid) {
                    return new MediaDateEvidence(value, true, false);
                }
                if (expectedYear != null && dateYear != expectedYear) return new MediaDateEvidence(value, true, false);
                present = true;
                dates.appendReplacement(replaced, " ");
            }
            dates.appendTail(replaced);
            remaining = replaced.toString();
        }
        return new MediaDateEvidence(remaining, present, true);
    }

    private boolean hasNamedProgramAncestor(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf, Set<String> titles) {
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (!current.name().isBlank() && (hasProgramSourceIdentity(current.name(), titles)
                    || hasPlausibleProgramLabel(current.name(), titles))) return true;
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
        }
        return false;
    }

    private boolean isDatedProgramCompanionVideo(String video, Set<String> titles, Integer year) {
        if (video == null || video.isBlank() || year == null || video.length() > 360) return false;
        String name = mediaText(video).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "").trim();
        if (name.isBlank() || SeasonSearchUtils.hasSeasonMarker(name) || SEASON_VIDEO_MARKER.matcher(name).find()) return false;
        if (MEDIA_PERIOD_MARKER.matcher(name).find() || MEDIA_PROGRAM_EDITION.matcher(name).find()
                || Pattern.compile("[（(][0-9]+[）)]").matcher(name).find()) return false;
        String withoutTitle = stripMediaTitles(name, titles);
        MediaDateEvidence dates = stripMediaDates(withoutTitle, year);
        if (!dates.present() || !dates.valid()) return false;
        String remaining = stripMediaTechnicalTokens(dates.remaining()).trim();
        Matcher years = DIRECTORY_YEAR_PATTERN.matcher(remaining);
        while (years.find()) if (Integer.parseInt(years.group()) != year) return false;
        remaining = DIRECTORY_YEAR_PATTERN.matcher(remaining).replaceAll(" ").trim();
        return hasSafeProgramDescription(remaining, titles);
    }

    private static final Pattern MEDIA_FULL_DATE = Pattern.compile(
            "(?<![0-9])((?:18|19|20)[0-9]{2})[. _-]+([0-9]{1,2})[. _-]+([0-9]{1,2})(?![0-9])(?:\\s*期)?");
    private static final Pattern MEDIA_COMPACT_DATE = Pattern.compile(
            "(?<![0-9])((?:18|19|20)[0-9]{2})[. _-]?([0-9]{2})([0-9]{2})(?![0-9])(?:[. _-]*期)?");
    private static final Pattern MEDIA_SHORT_PERIOD_DATE = Pattern.compile(
            "(?<![0-9])([0-9]{2})([0-9]{2})\\s*期");
    private static final Pattern MEDIA_PERIOD_MARKER = Pattern.compile(
            "(?<![0-9〇零一二两三四五六七八九十])(?:第\\s*)?(?:[0-9]{1,3}|[〇零一二两三四五六七八九十]{1,6})\\s*(?:期|集)");
    private static final Pattern MEDIA_PROGRAM_EDITION = Pattern.compile(
            "(?:还有加更|超前彩蛋|沉浸版|正片加码|加码版|加更版|抢鲜版|纯享版|会员版|超前版|展演版|超长版|完整版|先导片|花絮特辑|真心话|加码|加更|抢鲜|纯享|衍生|番外|未播|花絮|彩蛋|正片)");
    private static final Pattern SERIES_COMPANION_MARKER = Pattern.compile(
            "(?i)(?:大?电影|剧场版|番外篇?|特别篇|纪录片|制作记录|制作特辑|花絮|(?<![a-z0-9])(?:movie|film|special|documentary|ova)(?![a-z0-9]))");
    private static final Pattern SERIES_EPISODE_NUMBER_MARKER = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])(?:episode|ep|e)[. _-]*[0-9]{1,3}(?![0-9])|第?\\s*[0-9]{1,3}\\s*集");
    private record MediaDateEvidence(String remaining, boolean present, boolean valid) { }

    private String verifySeriesCollection(String shareUrl, int season, String sourceTitle, String seriesTitle,
            String titleCn, String titleEn, String aliases, Integer year) {
        Set<Integer> coverage = SeasonSearchUtils.seriesCollectionSeasons(sourceTitle);
        if (year == null || !coverage.isEmpty() && !coverage.contains(season)) throw unverifiedSeriesCollection();
        Set<String> primary = movieDirectoryTitles(SeasonSearchUtils.baseTitle(titleCn), SeasonSearchUtils.baseTitle(titleEn), null);
        Set<String> family = movieDirectoryTitles(SeasonSearchUtils.baseTitle(titleCn), SeasonSearchUtils.baseTitle(titleEn), aliases);
        addNormalizedTitle(family, SeasonSearchUtils.baseTitle(seriesTitle));
        if (primary.isEmpty() || seriesIdentity(sourceTitle, family, primary) == null) throw unverifiedSeriesCollection();
        requireConfigured();
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scanSeasonDirectories(stripDirectoryFragment(shareUrl), shareUrl, "", "/", null, false, 0, new HashSet<>(), scan);
        if (!scan.complete) throw unverifiedSeriesCollection();
        checkFilteredVideos();
        Set<String> parts = new HashSet<>();
        boolean target = false;
        int videos = 0;
        for (SeasonDirectorySnapshot snapshot : scan.directories) {
            SeriesPathEvidence path = seriesPathEvidence(scan, snapshot, family, primary);
            for (String video : directVideoNames(snapshot.list())) {
                videos++;
                Matcher episode = SEASON_VIDEO_MARKER.matcher(video);
                boolean explicitEpisode = episode.find();
                Integer videoSeason = SeasonSearchUtils.explicitVideoSeason(video);
                if (explicitEpisode && videoSeason == null) throw unverifiedSeriesCollection();
                String prefix = explicitEpisode ? video.substring(0, episode.start()) : seriesVideoPrefix(video);
                Integer videoYear = seriesEvidenceYear(video, family);
                if (videoYear != null && path.year() != null && !videoYear.equals(path.year())) throw unverifiedSeriesCollection();
                Integer observedYear = videoYear == null ? path.year() : videoYear;
                if (path.companion() || !explicitEpisode && videoSeason == null && isSeriesCompanionMedia(video, primary)) {
                    if (explicitEpisode || videoSeason != null || SERIES_EPISODE_NUMBER_MARKER.matcher(video).find())
                        throw unverifiedSeriesCollection();
                    if (!isSeriesCompanionMedia(video, primary) && seriesIdentity(prefix, family, primary) == null)
                        throw unverifiedSeriesCollection();
                    if (!mediaHeaderYearMatches(video, family, observedYear)) throw unverifiedSeriesCollection();
                    if (season == 1 && observedYear != null && observedYear < year) throw unverifiedSeriesCollection();
                    continue;
                }
                boolean generic = prefix.isBlank() || isGenericEpisodeName(video);
                SeriesIdentity identity = generic ? null : seriesIdentity(prefix, family, primary);
                if (!generic && identity == null || identity == null && path.identity() == null) throw unverifiedSeriesCollection();
                Integer part = path.part() == null ? videoSeason : path.part();
                if (path.part() != null && videoSeason != null && !path.part().equals(videoSeason)
                        && !(videoSeason == 1 && path.identity() != null && !path.identity().primary())) throw unverifiedSeriesCollection();
                boolean primaryIdentity = (identity == null || identity.primary())
                        && (path.identity() == null || path.identity().primary());
                if (observedYear == null && primaryIdentity && Integer.valueOf(1).equals(part)
                        && path.premiereYear() != null) {
                    observedYear = path.premiereYear();
                }
                if (!mediaHeaderYearMatches(video, family, observedYear)) throw unverifiedSeriesCollection();
                if (part == null && primaryIdentity && year.equals(observedYear)) part = season;
                if (part == null && observedYear == null) throw unverifiedSeriesCollection();
                if (season == 1 && observedYear != null && observedYear < year) throw unverifiedSeriesCollection();
                if (season == 1 && primaryIdentity && (part == null || part == 1)
                        && observedYear != null && !year.equals(observedYear)) throw unverifiedSeriesCollection();
                target |= primaryIdentity && Integer.valueOf(season).equals(part) && year.equals(observedYear);
                if (part != null && (part > 1 || primaryIdentity)) {
                    parts.add("season-" + part);
                } else {
                    if (observedYear == null) throw unverifiedSeriesCollection();
                    parts.add("variant-year-" + observedYear);
                }
            }
        }
        if (!target || videos == 0 || parts.size() < 2) throw unverifiedSeriesCollection();
        // The whole share is saved: every observed branch, including empty directories, must remain unchanged.
        for (SeasonDirectorySnapshot snapshot : scan.directories) {
            JsonNode fresh = getShareDetailData(snapshot.shareUrl()).path("list");
            if (!directoryInventory(snapshot.list()).equals(directoryInventory(fresh))) throw unverifiedSeriesCollection();
        }
        return shareUrl;
    }

    private SeriesPathEvidence seriesPathEvidence(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf,
            Set<String> family, Set<String> primary) {
        SeriesIdentity identity = null;
        Integer year = null;
        Integer part = null;
        SeriesIdentity containerIdentity = null;
        Integer containerPremiereYear = null;
        boolean companion = false;
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (!current.name().isBlank()) {
                SeriesIdentity observed = seriesIdentity(current.name(), family, primary);
                boolean container = isSeriesCollectionContainer(current, family);
                if (observed == null && !isSeriesWrapper(current.name())) {
                    if (!container && part == null && isSeriesCompanionMedia(current.name(), primary)) {
                        companion = true;
                    } else {
                        throw unverifiedSeriesCollection();
                    }
                }
                if (observed != null && !container && identity == null) identity = observed;
                if (container) {
                    Integer observedYear = seriesEvidenceYear(current.name(), family);
                    Integer observedPart = seriesPartNumber(current.name());
                    if (observed != null && observed.primary() && observedPart == null) {
                        if (containerIdentity == null) containerIdentity = observed;
                        if (containerPremiereYear == null && observedYear != null
                                && !SeasonSearchUtils.requiresSeriesCollectionVerification(current.name())
                                && !SeasonSearchUtils.isCollectionResource(current.name())) {
                            containerPremiereYear = observedYear;
                        }
                    }
                } else {
                    Integer observedYear = seriesEvidenceYear(current.name(), family);
                    if (year != null && observedYear != null && !year.equals(observedYear)) throw unverifiedSeriesCollection();
                    if (year == null) year = observedYear;
                    Integer observedPart = seriesPartNumber(current.name());
                    if (observedPart == null) {
                        String numberedTitle = current.name();
                        if (observedYear != null) numberedTitle = numberedTitle.replaceAll("(?<![0-9])" + observedYear + "(?![0-9])", " ");
                        observedPart = numericTitleSeason(numberedTitle, family);
                    }
                    if (observedPart != null) {
                        if (part != null && !part.equals(observedPart)) throw unverifiedSeriesCollection();
                        part = observedPart;
                    }
                }
            }
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElseThrow(this::unverifiedSeriesCollection);
        }
        if (identity == null && containerIdentity != null) identity = containerIdentity;
        return new SeriesPathEvidence(identity, part, year, containerPremiereYear, companion);
    }

    private boolean isSeriesCollectionContainer(SeasonDirectorySnapshot snapshot, Set<String> family) {
        if (!hasNestedDirectories(snapshot.list())) return false;
        if (SeasonSearchUtils.requiresSeriesCollectionVerification(snapshot.name())
                || SeasonSearchUtils.isCollectionResource(snapshot.name())) return true;
        if (!directVideoNames(snapshot.list()).isEmpty()) return false;
        Set<String> children = new HashSet<>();
        for (JsonNode child : snapshot.list()) if (child.path("dir").asBoolean(false)) {
            String name = child.path("file_name").asText("");
            Integer part = seriesPartNumber(name);
            Integer childYear = seriesEvidenceYear(name, family);
            if (part != null || childYear != null) children.add(part + ":" + childYear);
        }
        return children.size() > 1;
    }

    private String seriesVideoPrefix(String video) {
        String name = video.replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        Matcher episode = Pattern.compile("(?i)(?:^|[^a-z0-9])(?:episode|ep|e)[. _-]*[0-9]{1,3}(?![0-9])|第?\\s*[0-9]{1,3}\\s*集").matcher(name);
        return episode.find() ? name.substring(0, episode.start()) : name;
    }

    private Integer seriesEvidenceYear(String value, Set<String> titles) {
        String evidence = SEASON_VIDEO_MARKER.matcher(value).replaceAll(" ");
        evidence = evidence.replaceAll("(?i)(?<![0-9])[0-9]{3,4}(?:\\s*[x×]\\s*[0-9]{3,4}|p\\b)", " ");
        Integer year = extractDirectoryYear(evidence, titles);
        Matcher compactDate = MEDIA_COMPACT_DATE.matcher(evidence);
        return year != null ? year : compactDate.find() ? Integer.valueOf(compactDate.group(1)) : null;
    }

    private SeriesIdentity seriesIdentity(String value, Set<String> family, Set<String> primary) {
        String name = stripSeriesDescriptionBlocks(value).replaceFirst("^[\\p{P}\\p{S}\\s]+", "")
                .replaceFirst("^[0-9]{1,3}[.、 _-]+", "").replaceFirst("^[A-Za-z]\\s+", "");
        Integer year = seriesEvidenceYear(name, family);
        if (year != null) name = name.replaceAll("(?<![0-9])" + year + "(?![0-9])", " ");
        name = name.replaceAll("(?i)(?:[+＋&]|含|附|带|送)\\s*(?:大?电影|剧场版|番外篇?|特别篇|纪录片|制作记录|制作特辑|花絮|sp|ova)(?![a-z\\p{IsHan}])", " ")
                .replaceAll("全\\s*[0-9〇零一二两三四五六七八九十]+\\s*(?:部|季|集)", " ")
                .replaceAll("(?:第\\s*)?[0-9〇零一二两三四五六七八九十]+\\s*[-~～至到]\\s*[0-9〇零一二两三四五六七八九十]+\\s*部", " ")
                .replaceAll("第\\s*[0-9〇零一二两三四五六七八九十]+\\s*(?:季|部)", " ")
                .replaceAll("[0-9〇零一二两三四五六七八九十]+\\s*季", " ")
                .replaceAll("(?:合集|全集|全季|多季)", " ")
                .replaceAll("(?i)(?<![a-z0-9])(?:season|s|part)\\s*0*[0-9]{1,2}(?![a-z0-9])", " ");
        name = stripSeriesTechnicalTokens(name, family);
        String normalized = normalizeDirectoryTitle(name).replaceAll("[\\p{S}]", "");
        for (String title : family.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            if (normalized.equals(title)) return new SeriesIdentity(title, isPrimarySeriesAlias(title, primary));
            Matcher numbered = Pattern.compile(Pattern.quote(title) + "0*([1-9][0-9]?)").matcher(normalized);
            if (numbered.matches()) return new SeriesIdentity(title,
                    Integer.parseInt(numbered.group(1)) == 1 && isPrimarySeriesAlias(title, primary));
        }
        return null;
    }

    private String stripSeriesTechnicalTokens(String value, Set<String> titles) {
        String cleaned = stripMediaTechnicalTokens(value)
                .replaceAll("(?i)(?<![a-z0-9])(?:truehd|atmos|flac|dv|dolby[. _-]*vision|10bit|8bit|bdremux|bdrip|brrip|webrip"
                        + "|[0-9]+(?:\\.[0-9]+)?\\s*(?:tb|gb|mb))(?![a-z0-9])", " ")
                .replaceAll("(?i)(?:蓝光原盘|原盘|珍藏版|典藏版|完整版|未删减版?|无删减|内封双语字幕|内封中英双字|双语字幕|外挂字幕|国英双语|英语中字|国语中字|韩语中字|日语中字|粤语中字|中英)", " ");
        if (titles == null || !titles.contains("2160") && !titles.contains("1080") && !titles.contains("720")) {
            cleaned = cleaned.replaceAll("(?<![0-9])(?:2160|1080|720)(?![0-9])", " ");
        }
        return cleaned;
    }

    private boolean isSeriesCompanionMedia(String value, Set<String> primary) {
        if (value == null || value.isBlank() || primary == null || primary.isEmpty()) return false;
        if (SeasonSearchUtils.hasSeasonMarker(value) || SEASON_VIDEO_MARKER.matcher(value).find()
                || SERIES_EPISODE_NUMBER_MARKER.matcher(value).find() || seriesPartNumber(value) != null) {
            return false;
        }
        if (!SERIES_COMPANION_MARKER.matcher(value).find()) return false;
        String normalized = normalizeDirectoryTitle(value);
        for (String title : primary) {
            if (title != null && title.length() >= 2 && normalized.contains(title)) return true;
        }
        return false;
    }

    private String stripSeriesDescriptionBlocks(String value) {
        Matcher blocks = Pattern.compile("[\\[【]([^\\]】]*)[\\]】]").matcher(value);
        StringBuilder result = new StringBuilder();
        while (blocks.find()) {
            String description = blocks.group(1).replaceAll("(?i)(?:4k|8k|1080p|2160p|720p|uhd|hdtv|web[. _-]*dl"
                    + "|bluray|blu[. _-]*ray|remux|hevc|avc|h[. _-]?26[45]|x26[45]|hdr10\\+?|hdr|dv|dolby[. _-]*vision"
                    + "|dts(?:[. _-]*hd)?(?:[. _-]*ma)?(?:[. _-]*[257]\\.[01])?|aac(?:[. _-]*[257]\\.[01])?|eac3|ac3|ddp?(?:[. _-]*[257]\\.[01])?|truehd|atmos|flac"
                    + "|[0-9]+(?:\\.[0-9]+)?\\s*(?:tb|gb|mb|[tgm])(?![a-z0-9])|(?<![0-9])(?:2160|1080|720)(?![0-9])"
                    + "|蓝光原盘|原盘|高码率|高码|高清|超清|蓝光|珍藏版|典藏版|完整版|未删减版?|无删减"
                    + "|国语|粤语|英语|韩语|日语|中字|中文字幕|中英双字|中英字幕|内封双语字幕|内封中英双字|双语字幕|外挂字幕|英语中字|国语中字|中英|简体|繁体|双语|内封字幕|多音轨"
                    + "|剧情|动作|奇幻|悬疑|古装|爱情|喜剧|犯罪|惊悚|冒险|科幻|历史|战争|纪录片)", "")
                    .replaceAll("[\\s\\p{P}\\p{S}]+", "");
            blocks.appendReplacement(result, Matcher.quoteReplacement(description.isBlank() ? " " : blocks.group()));
        }
        blocks.appendTail(result);
        return result.toString();
    }

    private boolean isPrimarySeriesAlias(String title, Set<String> primary) {
        if (primary.contains(title)) return true;
        for (String name : primary) {
            if (title.startsWith(name + "之") || title.matches(Pattern.quote(name) + "(?:[2-9][0-9]?|ii|iii|iv|vi|vii|viii|ix)")) return false;
        }
        return true;
    }

    private Integer seriesPartNumber(String value) {
        Set<Integer> found = new HashSet<>();
        for (int number = 1; number <= 99; number++) if (SeasonSearchUtils.explicitlyMatchesSeason(value, number)) found.add(number);
        Matcher part = Pattern.compile("(?:第\\s*)([0-9〇零一二两三四五六七八九十]+)\\s*部").matcher(value);
        while (part.find()) {
            boolean matched = false;
            for (int number = 1; number <= 99; number++) {
                if (SeasonSearchUtils.explicitlyMatchesSeason("第" + part.group(1) + "季", number)) {
                    found.add(number);
                    matched = true;
                }
            }
            if (!matched) throw unverifiedSeriesCollection();
        }
        if (found.size() > 1) throw unverifiedSeriesCollection();
        return found.isEmpty() ? null : found.iterator().next();
    }

    private boolean isSeriesWrapper(String value) {
        String name = value.trim();
        if (name.replaceAll("[\\s\\p{P}\\p{S}]+", "").isBlank()) return false;
        String stripped = stripSeriesTechnicalTokens(stripSeriesDescriptionBlocks(name), Set.of())
                .replaceAll("(?i)(?:字幕|subtitles?|(?<![a-z0-9])s0*[1-9][0-9]?(?![a-z0-9])|(?<![a-z0-9])season\\s*0*[1-9][0-9]?(?![a-z0-9])"
                + "|第\\s*[0-9〇零一二两三四五六七八九十]+\\s*(?:季|部)|合集|全集|全季|多季"
                + "|全\\s*[0-9〇零一二两三四五六七八九十]+\\s*(?:季|部)|[0-9〇零一二两三四五六七八九十]+\\s*季"
                + "|(?:第\\s*)?[0-9〇零一二两三四五六七八九十]+\\s*[-~～至到]\\s*[0-9〇零一二两三四五六七八九十]+\\s*(?:季|部))", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return stripped.isBlank();
    }

    private IllegalStateException unverifiedSeriesCollection() {
        return new IllegalStateException("Quark source has no verified direct video scope for requested season in series collection");
    }

    // Historical failures lack type evidence. The candidate check never runs AI and normally reads only the root.
    public boolean isUnrelatedMovieCollection(String shareUrl, Integer year) {
        if (shareUrl == null || shareUrl.isBlank() || year == null) return false;
        requireConfigured();
        SeasonDirectoryScan scan = new SeasonDirectoryScan();
        scan.movieSetProbe = true;
        scanSeasonDirectories(stripDirectoryFragment(shareUrl), shareUrl, "", "/", null, false, 0, new HashSet<>(), scan);
        return unrelatedMovieCollection(scan, year);
    }

    private boolean unrelatedMovieCollection(SeasonDirectoryScan scan, Integer year) {
        if (!scan.complete || year == null || scan.directories.stream().noneMatch(
                directory -> MULTIPLE_FILMS.matcher(directory.name()).find())) return false;
        Set<Integer> filmYears = new HashSet<>();
        for (SeasonDirectorySnapshot directory : scan.directories) {
            if (hasMovieTelevisionEvidence(directory.name(), Set.of())) return false;
            for (String video : directVideoNames(directory.list())) {
                if (hasMovieTelevisionEvidence(video, Set.of()) || MEDIA_PERIOD_MARKER.matcher(video).find()) return false;
                Integer filmYear = extractDirectoryYear(video, Set.of());
                if (filmYear == null || year.equals(filmYear)) return false;
                filmYears.add(filmYear);
            }
        }
        return filmYears.size() >= 2;
    }

    private void scanSeasonDirectories(String baseShareUrl, String currentShareUrl, String name, String path,
            String parentShareUrl, boolean collectionParent, int depth, Set<String> visited,
            SeasonDirectoryScan scan) {
        if (!visited.add(currentShareUrl)) { scan.complete = false; return; }
        if (visited.size() > (scan.movieSetProbe ? 5 : SEASON_DIRECTORY_MAX_COUNT)) { scan.complete = false; return; }
        JsonNode list = getShareDetailData(currentShareUrl).path("list");
        if (!list.isArray() || list.size() > 512 || (scan.items += list.size()) > 2048) { scan.complete = false; return; }
        scan.directories.add(new SeasonDirectorySnapshot(currentShareUrl, parentShareUrl, name,
                path, list.deepCopy(), collectionParent));
        if (scan.movieSetProbe && depth == 0) {
            boolean movieSet = false;
            for (JsonNode item : list) {
                if (item.path("dir").asBoolean() && MULTIPLE_FILMS.matcher(item.path("file_name").asText()).find()) {
                    movieSet = true;
                    break;
                }
            }
            if (!movieSet) return;
        }
        boolean collection = collectionParent || SeasonSearchUtils.isCollectionResource(name);
        if (depth >= SEASON_DIRECTORY_MAX_DEPTH) {
            for (JsonNode item : list) if (item.path("dir").asBoolean(false)) scan.complete = false;
            return;
        }
        for (JsonNode item : list) {
            if (!item.path("dir").asBoolean(false)) continue;
            String fid = item.path("fid").asText(null);
            if (fid == null || !fid.matches("[A-Za-z0-9_-]{1,128}")) { scan.complete = false; continue; }
            String childName = item.path("file_name").asText("");
            scanSeasonDirectories(baseShareUrl, baseShareUrl + "#/list/share/" + fid, childName,
                    "/".equals(path) ? path + childName : path + "/" + childName,
                    currentShareUrl, collection, depth + 1, visited, scan);
        }
    }

    // Programme releases can put the main episodes beside a folder of alternate editions.
    // Validate every permitted descendant before returning the main folder to the recursive QQ plan.
    private String nestedProgramSeason(SeasonDirectoryScan scan, List<SeasonDirectorySnapshot> leaves,
            String sourceTitle, int season, Set<String> titles, Integer year) {
        SeasonDirectorySnapshot selected = null;
        for (SeasonDirectorySnapshot scope : scan.directories) {
            if (selected != null && scopeContains(scan, selected.shareUrl(), scope.shareUrl())) continue;
            if (!hasNestedDirectories(scope.list()) || scope.collectionParent()
                    || SeasonSearchUtils.isCollectionResource(scope.name())
                    || seasonPathHasConflict(scan, scope, season, titles, year)
                    || directVideoNames(scope.list()).stream().noneMatch(name -> MEDIA_PROGRAM_EDITION.matcher(name).find()
                            || name.contains("期") && MEDIA_PERIOD_MARKER.matcher(name).find())
                    || !hasProgramSeasonIdentity(scan, scope, sourceTitle, season, titles, year)) continue;
            if (selected != null || leaves.stream().anyMatch(leaf -> !scopeContains(scan, scope.shareUrl(), leaf.shareUrl()))) {
                throw new IllegalStateException("Quark source has multiple verified directories for season " + season);
            }
            for (SeasonDirectorySnapshot child : scan.directories) {
                if (!scopeContains(scan, scope.shareUrl(), child.shareUrl())) continue;
                if (child.collectionParent() || SeasonSearchUtils.isCollectionResource(child.name())
                        || MULTIPLE_FILMS.matcher(child.name()).find()
                        || seasonPathHasConflict(scan, child, season, titles, year)
                        || !mediaHeaderYearMatches(child.name(), titles, year)
                        || !(MEDIA_PROGRAM_EDITION.matcher(mediaText(child.name()).strip()).matches()
                                || isProgramDirectoryName(child.name(), titles, year))
                        || !seasonVideoDatesMatch(child.list(), titles, year)
                        || directVideoNames(child.list()).stream().anyMatch(video -> !isProgramEpisodeName(video, titles, year, season, true))) {
                    throw unverifiedProgramScope();
                }
            }
            selected = scope;
        }
        if (selected == null) return null;
        verifySeasonPathUnchanged(scan, selected);
        return selected.shareUrl();
    }

    // If the previously accepted leaves are the only videos under a common parent, include the
    // other verified quality versions and their companion files instead of picking one leaf.
    private String completeSeasonFolder(SeasonDirectoryScan scan, List<SeasonDirectorySnapshot> verified,
            int season, Set<String> titles, Integer year) {
        Set<String> leaves = new HashSet<>();
        for (SeasonDirectorySnapshot leaf : verified) leaves.add(leaf.shareUrl());
        if (verified.size() == 1 && verified.get(0).parentShareUrl() == null) return null;
        for (SeasonDirectorySnapshot scope : scan.directories) {
            if (leaves.contains(scope.shareUrl()) || !hasNestedDirectories(scope.list())
                    || verified.stream().anyMatch(leaf -> !scopeContains(scan, scope.shareUrl(), leaf.shareUrl()))) continue;
            boolean complete = true;
            boolean hasCompanions = false;
            for (SeasonDirectorySnapshot child : scan.directories) {
                if (!scopeContains(scan, scope.shareUrl(), child.shareUrl()) || leaves.contains(child.shareUrl())) continue;
                if (child.collectionParent() || SeasonSearchUtils.isCollectionResource(child.name())
                        || MULTIPLE_FILMS.matcher(child.name()).find() || seasonPathHasConflict(scan, child, season, titles, year)
                        || !directVideoNames(child.list()).isEmpty()) {
                    complete = false;
                    break;
                }
                for (JsonNode item : child.list()) if (!item.path("dir").asBoolean()) hasCompanions = true;
            }
            if (complete && (verified.size() > 1 || hasCompanions)) {
                verifySeasonPathUnchanged(scan, scope);
                return scope.shareUrl();
            }
        }
        return null;
    }

    // A provider may use a local title on the folder and a different release title on every episode.
    // Only a filtered QQ plan can include nested extras or files using this additional evidence.
    private String translatedEpisodeScope(SeasonDirectoryScan scan, String sourceTitle, Set<String> titles,
            String titleCn, String titleEn, Integer year) {
        List<SeasonDirectorySnapshot> matches = new ArrayList<>();
        for (SeasonDirectorySnapshot directory : scan.directories) {
            List<String> videos = directVideoNames(directory.list());
            if (videos.isEmpty() || directory.collectionParent() || SeasonSearchUtils.isCollectionResource(directory.name())
                    || seasonPathHasConflict(scan, directory, 1, titles, year)
                    || !seasonVideoDatesMatch(directory.list(), titles, year)) continue;
            boolean anchored = hasTargetTitle(directory.path(), titles) || directory.parentShareUrl() == null;
            boolean known = anchored && videosAreTargetOrGeneric(directory.list(), titles, year, 1);
            if (!anchored && scan.directories.stream().noneMatch(ancestor ->
                    scopeContains(scan, ancestor.shareUrl(), directory.shareUrl())
                    && hasPlausibleEncryptedLabel(ancestor.name(), titleCn))) continue;
            if (videos.stream().anyMatch(video -> conflictsWithFirstSeason(video))) continue;
            String release = known ? "" : verifiedReleaseTitle(videos, sourceTitle, directory, titles, titleEn, year);
            if (release == null || !relatedExtrasOnly(scan, directory, release, titles, year)) continue;
            matches.add(directory);
        }
        if (!matches.isEmpty()) {
            String combined = completeSeasonFolder(scan, matches, 1, titles, year);
            if (combined != null) return combined;
        }
        if (matches.size() != 1) return null;
        SeasonDirectorySnapshot selected = matches.get(0);
        verifySeasonPathUnchanged(scan, selected);
        return selected.shareUrl();
    }

    private boolean conflictsWithFirstSeason(String name) {
        return SEASON_VIDEO_MARKER.matcher(name).find() && !Integer.valueOf(1).equals(SeasonSearchUtils.explicitVideoSeason(name))
                || SeasonSearchUtils.hasSeasonMarker(name) && !SeasonSearchUtils.coversSeason(name, 1);
    }

    private String verifiedReleaseTitle(List<String> videos, String sourceTitle, SeasonDirectorySnapshot directory,
            Set<String> titles, String titleEn, Integer year) {
        if (videos.size() < 2 || year == null) return null;
        Matcher counts = COMPLETE_EPISODE_COUNT.matcher(mediaText(sourceTitle + " " + directory.path()));
        boolean declared = false;
        while (counts.find()) {
            int count = Integer.parseInt(counts.group(1) != null ? counts.group(1) : counts.group(2));
            if (count != videos.size()) return null;
            declared = true;
        }
        Set<Integer> episodes = new HashSet<>();
        String release = null;
        boolean dated = true;
        for (String video : videos) {
            String name = mediaText(video).strip();
            Matcher marker = RELEASE_EPISODE.matcher(name);
            String core;
            int number;
            if (marker.find()) {
                core = normalizeDirectoryTitle(name.substring(0, marker.start())).replaceFirst("(?:18|19|20)[0-9]{2}$", "");
                number = Integer.parseInt(marker.group(1));
                if (marker.find()) return null;
            } else {
                Matcher numbered = NUMBERED_RELEASE.matcher(name);
                if (!numbered.find()) return null;
                core = numbered.group(1);
                number = Integer.parseInt(numbered.group(2));
            }
            if (core.length() < 2 || release != null && !release.equals(core)
                    || number < 1 || number > videos.size() || !episodes.add(number)) return null;
            release = core;
            dated &= year.equals(extractDirectoryYear(name, titles));
        }
        if (release == null || !declared && (!dated || videos.size() < 3)) return null;
        String path = normalizeDirectoryTitle(directory.path());
        if (release.matches("[\\p{IsHan}]{3,}")) {
            String prefix = release.substring(0, 2);
            // A second translation is corroborated by the folder or by the same distinctive prefix.
            return hasTargetTitle(directory.path(), titles) && (path.contains(release)
                    || titles.stream().anyMatch(t -> t.matches("[\\p{IsHan}]{3,}") && t.startsWith(prefix))) ? release : null;
        }
        // A known Latin title that spells out a different show is still a conflict.
        boolean datedFolder = year.equals(extractDirectoryYear(directory.path(), titles));
        if (!dated && !(declared && datedFolder) || !release.matches("[a-z][a-z0-9]{3,}")
                || directory.parentShareUrl() == null && !(declared && year.equals(extractDirectoryYear(sourceTitle, titles)))
                || titleEn != null && titleEn.matches("(?s).*[a-zA-Z]{3,}.*")) return null;
        return release;
    }

    private boolean relatedExtrasOnly(SeasonDirectoryScan scan, SeasonDirectorySnapshot parent,
            String release, Set<String> titles, Integer year) {
        if (!hasNestedDirectories(parent.list())) return true;
        Set<String> allowed = new HashSet<>(titles);
        if (!release.isEmpty()) allowed.add(release);
        for (SeasonDirectorySnapshot child : scan.directories) {
            if (child == parent || !scopeContains(scan, parent.shareUrl(), child.shareUrl())) continue;
            if (seasonPathHasConflict(scan, child, 1, titles, year) || !seasonVideoDatesMatch(child.list(), titles, year)) return false;
            for (String video : directVideoNames(child.list())) {
                if (conflictsWithFirstSeason(video) || !hasTargetTitle(video, allowed)
                        || !(child.name() + " " + video).matches("(?i).*(?:花絮|幕后|特辑|指南|纪录片|预告|彩蛋|bonus|extras?|trailer|making[ ._-]*of).*")) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean hasExplicitSeasonVideos(JsonNode list, int season) {
        if (list == null || !list.isArray()) return false;
        List<String> videos = directVideoNames(list);
        return !videos.isEmpty() && videos.stream().allMatch(name -> Integer.valueOf(season)
                .equals(SeasonSearchUtils.explicitVideoSeason(name)));
    }

    private boolean hasSafeSeasonVideoScope(JsonNode list, int season) {
        if (list == null || !list.isArray() || hasNestedDirectories(list)) return false;
        List<String> videos = directVideoNames(list);
        if (videos.isEmpty()) return false;
        for (String video : videos) {
            Integer videoSeason = SeasonSearchUtils.explicitVideoSeason(video);
            if (videoSeason != null && videoSeason != season) return false;
            if (videoSeason == null && SEASON_VIDEO_MARKER.matcher(video).find()) return false;
            if (SeasonSearchUtils.hasSeasonMarker(video) && !SeasonSearchUtils.coversSeason(video, season)) return false;
        }
        return true;
    }

    private boolean seasonVideosMatchTitle(JsonNode list, Set<String> titles) {
        List<String> videos = directVideoNames(list);
        return !videos.isEmpty() && videos.stream().allMatch(video -> seasonVideoMatchesTitle(video, titles));
    }

    private boolean hasAnySeasonVideoTitleMatch(JsonNode list, Set<String> titles) {
        return directVideoNames(list).stream().anyMatch(video -> seasonVideoMatchesTitle(video, titles));
    }

    private boolean seasonPathMatchesTitle(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf, Set<String> titles) {
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (hasTargetTitleOrPinyin(current.name(), titles) || seasonVideosMatchTitle(current.list(), titles)) return true;
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
        }
        return false;
    }

    private boolean hasTargetTitleOrPinyin(String value, Set<String> titles) {
        if (hasTargetTitle(value, titles)) return true;
        if (value == null || value.isBlank()) return false;
        String cleaned = stripMediaTechnicalTokens(DIRECTORY_YEAR_PATTERN.matcher(mediaText(
                com.gying.movie.utils.ObfuscatedTitleMatcher.normalizeIdeographs(value))).replaceAll(" "))
                .replaceFirst("^[a-zA-Z]\\s+(?=[\\p{IsHan}])", "")
                .replaceFirst("[（(][0-9]{1,2}[）)]\\s*$", "").trim();
        for (String title : titles) {
            if (com.gying.movie.utils.ObfuscatedTitleMatcher.matches(cleaned, title)
                    || com.gying.movie.utils.ObfuscatedTitleMatcher.matchesMixedSpelling(cleaned, title)) return true;
            String han = title.replaceAll("[^\\p{IsHan}]", "");
            if (han.length() >= 3 && han.length() <= 24) {
                String expectedPinyin = normalizeDirectoryTitle(IcuPool.toPinyin(han));
                String candidatePinyin = normalizeDirectoryTitle(IcuPool.toPinyin(cleaned));
                if (!expectedPinyin.isBlank() && candidatePinyin.equals(expectedPinyin)) return true;
            }
        }
        return false;
    }

    private boolean videosAreTargetOrGeneric(JsonNode list, Set<String> titles, Integer year, int season) {
        return videosAreTargetOrGeneric(list, titles, null, null, null, year, season);
    }

    private boolean videosAreTargetOrGeneric(JsonNode list, Set<String> titles, String titleCn, String titleEn,
            String aliases, Integer year, int season) {
        List<String> videos = directVideoNames(list);
        return !videos.isEmpty() && videos.stream().allMatch(video -> seasonVideoMatchesTitle(video, titles)
                || isGenericEpisodeName(video) || isProgramEpisodeName(video, Set.of(), year, season, true)
                || QuarkEpisodeScope.matchesFansubOrTransliteratedEpisode(video, titles, titleCn, titleEn, aliases));
    }

    private boolean seasonVideoMatchesTitle(String video, Set<String> titles) {
        Matcher marker = SEASON_VIDEO_MARKER.matcher(video);
        if (marker.find()) {
            String core = normalizeDirectoryTitle(video.substring(0, marker.start()))
                    .replaceAll("(?:18|19|20)[0-9]{2}$", "");
            return titles.contains(core);
        }
        return hasTargetTitle(video, titles);
    }

    private boolean hasConsistentSeasonVideoTitle(JsonNode list) {
        Set<String> cores = new HashSet<>();
        for (String video : directVideoNames(list)) {
            Matcher marker = SEASON_VIDEO_MARKER.matcher(video);
            if (!marker.find()) return false;
            String core = normalizeDirectoryTitle(video.substring(0, marker.start()));
            if (core.isBlank()) return false;
            cores.add(core);
        }
        return cores.size() == 1;
    }

    private boolean hasPlausibleSeasonIdentity(SeasonDirectorySnapshot snapshot, Set<String> titles,
            String titleEn, String sourceTitle) {
        String firstVideo = directVideoNames(snapshot.list()).get(0);
        Matcher marker = SEASON_VIDEO_MARKER.matcher(firstVideo);
        if (!marker.find()) return false;
        String core = normalizeDirectoryTitle(firstVideo.substring(0, marker.start()));
        if (core.codePoints().allMatch(character -> Character.UnicodeScript.of(character) == Character.UnicodeScript.HAN)
                && !titles.stream().anyMatch(title -> core.length() >= 2 && title.contains(core))) return false;
        // A fully spelled, different English show must not become an AI candidate merely because its season agrees.
        List<String> latinParts = new ArrayList<>();
        if (titleEn != null && !titleEn.isBlank()) {
            for (String part : titleEn.split("[/|\\n]+")) {
                String normalized = normalizeDirectoryTitle(SeasonSearchUtils.baseTitle(part));
                if (!normalized.isBlank() && normalized.matches("[a-z0-9]+")) {
                    latinParts.add(part.trim());
                }
            }
        }
        if (!latinParts.isEmpty() && core.matches("[a-z]+")) {
            boolean matchesAny = false;
            for (String part : latinParts) {
                String english = normalizeDirectoryTitle(SeasonSearchUtils.baseTitle(part));
                if (english.equals(core) || core.length() >= 4 && english.startsWith(core)) {
                    matchesAny = true;
                    break;
                }
                String words = part.replaceAll("([a-z])([A-Z])", "$1 $2");
                StringBuilder initials = new StringBuilder();
                for (String word : words.split("[\\s\\p{Punct}]+")) if (!word.isBlank()) initials.append(Character.toLowerCase(word.charAt(0)));
                if (core.equals(initials.toString())) {
                    matchesAny = true;
                    break;
                }
            }
            if (!matchesAny) return false;
        }
        return hasTargetTitle(snapshot.name(), titles) || hasTargetTitle(sourceTitle, titles)
                || core.length() >= 4 && titles.stream().anyMatch(title -> title.startsWith(core));
    }

    private boolean seasonPathHasConflict(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf, int season,
            Set<String> titles, Integer year) {
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (SeasonSearchUtils.hasSeasonMarker(current.name()) && !SeasonSearchUtils.coversSeason(current.name(), season)) return true;
            Integer numericSeason = numericTitleSeason(current.name(), titles);
            if (numericSeason != null && numericSeason != season) return true;
            Integer directoryYear = extractDirectoryYear(current.name(), titles);
            if (season == 1 && year != null && directoryYear != null && !year.equals(directoryYear)) return true;
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
        }
        return false;
    }

    private boolean seasonPathHasMarker(SeasonDirectoryScan scan, SeasonDirectorySnapshot leaf, int season,
            Set<String> titles) {
        SeasonDirectorySnapshot current = leaf;
        while (current != null) {
            if (SeasonSearchUtils.explicitlyMatchesSeason(current.name(), season)
                    || Integer.valueOf(season).equals(numericTitleSeason(current.name(), titles))) return true;
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
        }
        return false;
    }

    private Integer numericTitleSeason(String name, Set<String> titles) {
        String normalized = normalizeDirectoryTitle(name);
        for (String title : titles) {
            Matcher marker = Pattern.compile(Pattern.quote(title) + "0*([0-9]{1,2})$").matcher(normalized);
            if (marker.find()) {
                int number = Integer.parseInt(marker.group(1));
                if (number >= 1 && number <= 99) return number;
            }
        }
        return null;
    }

    private boolean hasTargetTitle(String value, Set<String> titles) {
        String normalized = normalizeDirectoryTitle(value);
        return !normalized.isBlank() && titles.stream().anyMatch(title -> title.length() >= 2 && normalized.contains(title));
    }

    private boolean isGenericEpisodeName(String video) {
        String base = video.replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "")
                .replaceAll("(?i)(?:season\\s*0*|s\\s*0*)[0-9]{1,2}(?:[. _-]*e(?:p)?[. _-]*0*[0-9]{1,3})", "")
                .replaceAll("(?i)(?:2160p|1080p|720p|4k|8k|uhd|bluray|web-?dl|hdtv)", "")
                .replaceAll("[\\s\\p{Punct}]+", "");
        String technical = stripMediaTechnicalTokens(mediaText(video)
                .replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", ""))
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return base.isBlank() || base.matches("(?i)(?:episode|ep|e)?0*[0-9]{1,3}")
                || technical.matches("(?i)(?:episode|ep|e)?0*[0-9]{1,3}")
                || isProgramEpisodeName(video, Set.of(), null, null, true);
    }

    private List<String> directVideoNames(JsonNode list) {
        List<String> videos = new ArrayList<>();
        if (list != null && list.isArray()) for (JsonNode item : list) {
            if (!item.path("dir").asBoolean(false) && isVideoFile(item.path("file_name").asText(""))) {
                videos.add(item.path("file_name").asText());
            }
        }
        return videos;
    }

    private boolean hasNestedDirectories(JsonNode list) {
        if (list == null || !list.isArray()) return true;
        for (JsonNode item : list) if (item.path("dir").asBoolean(false)) return true;
        return false;
    }

    private QuarkEpisodeScope.Result episodeScopeWithAi(SeasonDirectoryScan scan, int requested, String sourceTitle,
            String titleCn, String titleEn, String aliases, Integer year, Set<String> titles, QuarkEpisodeScope.Result refused) {
        Integer ordinal = requested == 1 ? SeasonSearchUtils.independentSequelOrdinal(titleCn) : null;
        int actualSeason = ordinal == null ? requested : ordinal;
        List<QuarkMovieDirectoryAiClient.SeasonCandidate> candidates = new ArrayList<>();
        List<QuarkEpisodeScope.Result> scopes = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (SeasonDirectorySnapshot directory : scan.directories) {
            List<String> videos = directVideoNames(directory.list());
            if (videos.isEmpty() || !hasExplicitSeasonVideos(directory.list(), actualSeason)
                    || !hasConsistentSeasonVideoTitle(directory.list())
                    || !hasPlausibleSeasonIdentity(directory, titles, titleEn, sourceTitle)) continue;
            Matcher marker = SEASON_VIDEO_MARKER.matcher(videos.get(0));
            if (!marker.find()) continue;
            String release = normalizeDirectoryTitle(videos.get(0).substring(0, marker.start()))
                    .replaceFirst("(?:18|19|20)[0-9]{2}$", "");
            if (!release.matches("[a-z][a-z0-9]{2,100}")) continue;
            QuarkEpisodeScope.Result verified = QuarkEpisodeScope.resolve(scan.directories, requested, sourceTitle,
                    titleCn, titleEn, (aliases == null ? "" : aliases + "|") + release, year,
                    qqFilePlan != null, properties.isDriveTorrentEnabled("QUARK"));
            if (verified.selected() == null || !seen.add(verified.selected().shareUrl() + "\0" + release)) continue;
            if (candidates.size() >= 8) return refused;
            candidates.add(new QuarkMovieDirectoryAiClient.SeasonCandidate("scope" + candidates.size(),
                    verified.selected().path(), videos.stream().limit(8).toList()));
            scopes.add(verified);
        }
        if (candidates.isEmpty()) return refused;
        String selected = directoryAi.selectSeason(titleCn, titleEn, aliases, year, actualSeason, List.copyOf(candidates));
        scan.ai = selected == null ? "NO_SELECTION" : "SELECTED";
        for (int n = 0; n < candidates.size(); n++) if (candidates.get(n).id().equals(selected)) return scopes.get(n);
        return refused;
    }

    private QuarkEpisodeScope.Result obfuscatedEpisodeScopeWithAi(SeasonDirectoryScan scan, int requested,
            String sourceTitle, String titleCn, String titleEn, String aliases, Integer year, Set<String> titles,
            QuarkEpisodeScope.Result refused) {
        Integer ordinal = requested == 1 ? SeasonSearchUtils.independentSequelOrdinal(titleCn) : null;
        int actualSeason = ordinal == null ? requested : ordinal;
        List<QuarkEpisodeScope.ScopeCandidate> scopeCandidates = QuarkEpisodeScope.collectAiScopeCandidates(
                scan.directories, requested, sourceTitle, titleCn, titleEn, aliases, year,
                qqFilePlan != null, properties.isDriveTorrentEnabled("QUARK"));
        if (scopeCandidates.isEmpty()) return refused;
        List<QuarkMovieDirectoryAiClient.SeasonCandidate> candidates = new ArrayList<>();
        List<QuarkEpisodeScope.Result> scopes = new ArrayList<>();
        for (QuarkEpisodeScope.ScopeCandidate scopeCandidate : scopeCandidates) {
            SeasonDirectorySnapshot scope = scopeCandidate.verified().selected();
            if (seasonPathHasConflict(scan, scope, actualSeason, titles, year)) continue;
            candidates.add(new QuarkMovieDirectoryAiClient.SeasonCandidate(
                    "obs" + candidates.size(), scope.path(), scopeCandidate.sampleVideos()));
            scopes.add(scopeCandidate.verified());
        }
        if (candidates.isEmpty() || candidates.size() > 8) return refused;
        String selected = directoryAi.selectObfuscatedEpisodeScope(
                titleCn, titleEn, aliases, year, actualSeason, List.copyOf(candidates));
        scan.ai = selected == null ? "NO_SELECTION" : "SELECTED";
        for (int n = 0; n < candidates.size(); n++) {
            if (candidates.get(n).id().equals(selected)) return scopes.get(n);
        }
        return refused;
    }

    private void verifyEpisodeScopeUnchanged(SeasonDirectoryScan scan, QuarkEpisodeScope.Result scope) {
        Set<String> reread = new HashSet<>();
        for (SeasonDirectorySnapshot observed : scope.verified()) {
            JsonNode fresh = getShareDetailData(observed.shareUrl()).path("list");
            if (!fresh.isArray() || !directoryInventory(observed.list()).equals(directoryInventory(fresh))) {
                throw new IllegalStateException("Quark season directory changed during selection; scope=CHANGED");
            }
            reread.add(observed.shareUrl());
        }
        SeasonDirectorySnapshot current = scope.selected();
        while (current.parentShareUrl() != null) {
            String parent = current.parentShareUrl();
            current = scan.directories.stream().filter(d -> parent.equals(d.shareUrl())).findFirst().orElseThrow(
                    () -> new IllegalStateException("Quark season directory path changed; scope=CHANGED"));
            if (reread.add(current.shareUrl())) {
                JsonNode fresh = getShareDetailData(current.shareUrl()).path("list");
                if (!fresh.isArray() || !directoryInventory(current.list()).equals(directoryInventory(fresh))) {
                    throw new IllegalStateException("Quark season directory changed during selection; scope=CHANGED");
                }
            }
        }
    }

    private void verifySeasonPathUnchanged(SeasonDirectoryScan scan, SeasonDirectorySnapshot selected) {
        SeasonDirectorySnapshot current = selected;
        while (current != null) {
            JsonNode fresh = getShareDetailData(current.shareUrl()).path("list");
            if (!directoryInventory(current.list()).equals(directoryInventory(fresh))) {
                throw new IllegalStateException("Quark season directory changed during selection");
            }
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElse(null);
            if (parent != null && current == null) throw new IllegalStateException("Quark season directory path changed");
        }
    }

    private String resolveUnmarkedFirstSeasonRoot(String baseShareUrl, String shareUrl, String sourceTitle) {
        JsonNode list = getShareDetailData(shareUrl).path("list");
        if (!list.isArray() || hasConflictingSeasonMarker(list, 1)) {
            return null;
        }
        boolean directVideo = false;
        int directories = 0;
        JsonNode onlyDirectory = null;
        for (JsonNode item : list) {
            String name = item.path("file_name").asText("");
            if (item.path("dir").asBoolean(false)) {
                directories++;
                onlyDirectory = item;
            } else if (isVideoFile(name)) {
                directVideo = true;
            }
        }
        if (directVideo) {
            return shareUrl;
        }
        if (directories != 1 || onlyDirectory == null) {
            return null;
        }
        String fid = onlyDirectory.path("fid").asText(null);
        if (fid == null || fid.isBlank() || SeasonSearchUtils.hasSeasonMarker(onlyDirectory.path("file_name").asText(""))) {
            return null;
        }
        ContentInspection inspection = inspectContentDirectory(
                baseShareUrl + "#/list/share/" + fid,
                0,
                new HashSet<>());
        return inspection.hasVideo() && !inspection.hasConflictingSeason()
                ? baseShareUrl + "#/list/share/" + fid
                : null;
    }

    private ContentInspection inspectContentDirectory(String shareUrl, int depth, Set<String> visited) {
        JsonNode list = getShareDetailData(shareUrl).path("list");
        if (!list.isArray()) {
            return new ContentInspection(false, true);
        }
        boolean hasVideo = false;
        boolean conflictingSeason = hasConflictingSeasonMarker(list, 1);
        for (JsonNode item : list) {
            String name = item.path("file_name").asText("");
            if (!item.path("dir").asBoolean(false) && isVideoFile(name)) {
                hasVideo = true;
                continue;
            }
            String fid = item.path("fid").asText(null);
            if (!item.path("dir").asBoolean(false) || fid == null || !visited.add(fid)) {
                continue;
            }
            if (depth >= 3) {
                continue;
            }
            ContentInspection nested = inspectContentDirectory(
                    shareUrl.substring(0, shareUrl.indexOf("#/list/share/"))
                            + "#/list/share/" + fid,
                    depth + 1,
                    visited);
            hasVideo |= nested.hasVideo();
            conflictingSeason |= nested.hasConflictingSeason();
        }
        return new ContentInspection(hasVideo, conflictingSeason);
    }

    private boolean hasConflictingSeasonMarker(JsonNode list, int season) {
        for (JsonNode item : list) {
            String name = item.path("file_name").asText("");
            if (SeasonSearchUtils.hasSeasonMarker(name) && !SeasonSearchUtils.coversSeason(name, season)) {
                return true;
            }
        }
        return false;
    }

    static boolean isVideoFile(String name) {
        return name != null && VIDEO_FILE_PATTERN.matcher(name.trim()).matches();
    }

    public MovieShareSelection resolveMovieShareUrl(
            String shareUrl,
            String titleCn,
            String titleEn,
            String aliases,
            Integer year) {
        return resolveMovieShareUrl(shareUrl, titleCn, titleEn, aliases, year, null);
    }

    public MovieShareSelection resolveMovieShareUrl(String shareUrl, String titleCn, String titleEn,
            String aliases, Integer year, String sourceTitle) {
        return resolveMovieShareUrl(shareUrl, titleCn, titleEn, aliases, year, sourceTitle, null);
    }

    public MovieShareSelection resolveMovieShareUrl(String shareUrl, String titleCn, String titleEn,
            String aliases, Integer year, String sourceTitle, Long tmdbId) {
        Set<String> expectedTitles = movieDirectoryTitles(titleCn, titleEn, aliases);
        if (shareUrl == null || shareUrl.isBlank() || expectedTitles.isEmpty()) {
            throw new IllegalStateException("Quark source target movie metadata is missing");
        }
        Integer sourceYear = extractDirectoryYear(sourceTitle, expectedTitles);
        if (hasMovieTelevisionEvidence(sourceTitle, expectedTitles)) {
            throw movieMediaTypeConflict(year, sourceYear == null ? Set.of() : Set.of(sourceYear), Set.of("source_title"));
        }
        boolean sourceCollection = sourceTitle != null && MOVIE_COLLECTION_PATTERN.matcher(sourceTitle).find();
        if (!sourceCollection && year != null && sourceYear != null && !year.equals(sourceYear)) {
            throw movieYearConflict(year, Set.of(sourceYear), Set.of("source_title"));
        }
        requireConfigured();
        // A failed lookup must never silently widen a collection back to its root.
        MovieDirectoryScan scan = new MovieDirectoryScan();
        MovieShareSelection selected = findMovieDirectory(
                stripDirectoryFragment(shareUrl), shareUrl, "", expectedTitles, year,
                false, 0, new HashSet<>(), "", null, false, false, false, scan);
        if (selected == null) checkFilteredVideos();
        if (selected == null && scan.complete) {
            selected = selectVerifiedFranchiseInstallment(scan, titleCn, titleEn, expectedTitles, year);
        }
        if (selected == null && scan.complete) {
            selected = selectVerifiedFranchiseCollection(scan, titleCn, titleEn, expectedTitles, year);
        }
        if (selected == null && scan.complete && eligibleMovieDirectories(scan, titleCn, titleEn, year, sourceTitle, expectedTitles).isEmpty()) {
            if (scan.televisionObserved) throw movieMediaTypeConflict(year, scan.televisionYears, scan.televisionEvidence);
            if (!scan.conflictingYears.isEmpty()) throw movieYearConflict(year, scan.conflictingYears, scan.yearEvidence);
        }
        if (selected == null && scan.complete && !sourceCollection && year != null && year.equals(sourceYear)
                && namesMovieTarget(sourceTitle, expectedTitles)) {
            selected = verifiedSingleMovieRelease(scan, sourceTitle, year, titleCn, titleEn);
            if (selected == null) selected = translatedMovie(scan, tmdbId, year, expectedTitles);
        }
        if (selected == null && scan.complete && directoryAi != null) {
            selected = selectMovieDirectoryWithAi(scan, titleCn, titleEn, aliases, year, sourceTitle, expectedTitles);
        }
        if (selected == null) {
            boolean empty = scan.directories.stream().noneMatch(d -> !directVideoNames(d.list()).isEmpty());
            String reason = !scan.complete ? "INCOMPLETE" : empty ? "EMPTY" : scan.metadataUnavailable ? "METADATA_UNAVAILABLE" : "IDENTITY";
            throw scan.failure("Quark source target movie directory could not be identified; scope=" + reason, reason);
        }
        return selected;
    }

    // A dated source can supply a missing release year, but the selected tree must prove the
    // complete primary title independently. Never borrow evidence from another share or sibling.
    private MovieShareSelection verifiedSingleMovieRelease(MovieDirectoryScan scan, String sourceTitle,
            int year, String titleCn, String titleEn) {
        Set<String> primaryTitles = movieDirectoryTitles(titleCn, titleEn, null);
        if (scan.televisionObserved || !scan.conflictingYears.isEmpty()
                || !namesMovieTarget(sourceTitle, primaryTitles)
                || !mediaHeaderYearMatches(sourceTitle, primaryTitles, year)) return null;
        List<MovieDirectorySnapshot> matches = new ArrayList<>();
        int videoCount = 0;
        for (MovieDirectorySnapshot directory : scan.directories) {
            if (directory.collectionParent() || hasNestedDirectories(directory.list())) continue;
            List<String> videos = directVideoNames(directory.list());
            if (videos.isEmpty() || videos.size() > 16) continue;
            List<MovieDirectorySnapshot> path = observedMoviePath(scan, directory);
            if (!matchesSingleMovieRelease(path, videos, primaryTitles, year)
                    && !matchesSubtitledMovieRelease(path, titleCn, titleEn, year)) continue;
            videoCount += videos.size();
            if (videoCount > 16) return null;
            matches.add(directory);
        }
        if (matches.isEmpty()) return null;
        if (matches.size() == 1) {
            MovieDirectorySnapshot selected = matches.get(0);
            verifyMoviePathUnchanged(scan, selected);
            return new MovieShareSelection(selected.shareUrl(), selected.shareUrl().contains("#/list/share/"));
        }
        // Only combine editions when every entry under the original anchor is a proven movie leaf.
        MovieDirectorySnapshot anchor = scan.directories.get(0);
        if (anchor.list().size() != matches.size() || matches.stream().anyMatch(directory ->
                !anchor.shareUrl().equals(directory.parentShareUrl()))) return null;
        verifyMovieDirectoriesUnchanged(scan.directories);
        return new MovieShareSelection(anchor.shareUrl(), true);
    }

    private static final Pattern MOVIE_FOLDER_DATE = Pattern.compile("【([0-9]{4}-[0-9]{2}-[0-9]{2})】$");

    // Initials alone are ambiguous. Require a full dated Chinese title at every level and an
    // English subtitle whose release suffix is identical to that of the only video.
    private boolean matchesSubtitledMovieRelease(List<MovieDirectorySnapshot> path, String titleCn,
            String titleEn, int year) {
        if (path.size() < 2 || titleEn == null) return false;
        String leaf = mediaText(path.get(0).name()).strip();
        if (!matchesDatedMovieFolder(leaf, normalizeDirectoryTitle(titleCn), year)) return false;
        for (int i = 1; i < path.size(); i++) {
            MovieDirectorySnapshot parent = path.get(i);
            if (parent.list().size() != 1) return false;
            if (parent.parentShareUrl() != null && !sameMovieFolderCopy(parent.name(), leaf, year)) return false;
        }
        JsonNode files = path.get(0).list();
        if (files.size() != 2) return false;
        int videoIndex = isVideoFile(files.get(0).path("file_name").asText()) ? 0 : 1;
        JsonNode video = files.get(videoIndex);
        JsonNode subtitle = files.get(1 - videoIndex);
        long subtitleSize = subtitle.path("size").asLong();
        if (subtitleSize <= 0 || subtitleSize > 4L * 1024 * 1024 || subtitleSize >= video.path("size").asLong()) return false;
        return matchesMovieSubtitle(video.path("file_name").asText(), subtitle.path("file_name").asText(), titleEn, year);
    }

    private boolean matchesDatedMovieFolder(String label, String title, int year) {
        if (label.length() > 220) return false;
        Matcher release = DIRECTORY_YEAR_PATTERN.matcher(label);
        if (!release.find() || Integer.parseInt(release.group()) != year
                || !isQualityDescription(label.substring(release.end()))) return false;
        String heading = normalizeDirectoryTitle(label.substring(0, release.start()));
        // Only remove a single repeated separator between every pair of Chinese characters.
        return heading.matches("\\p{IsHan}([a-z])\\p{IsHan}(?:\\1\\p{IsHan}){2,22}")
                && title.equals(heading.replaceAll("[a-z]", ""));
    }

    private boolean sameMovieFolderCopy(String name, String leaf, int year) {
        if (name.length() > 240) return false;
        String label = mediaText(name).strip();
        if (label.equals(leaf)) return true;
        Matcher note = MOVIE_FOLDER_DATE.matcher(label);
        if (!note.find() || !label.substring(0, note.start()).strip().equals(leaf)) return false;
        try {
            java.time.LocalDate date = java.time.LocalDate.parse(note.group(1));
            return date.getYear() >= year && !date.isAfter(java.time.LocalDate.now());
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    private boolean matchesMovieSubtitle(String video, String subtitle, String titleEn, int year) {
        if (video.length() > 220 || subtitle.length() > 240
                || !subtitle.matches("(?i).+\\.(?:srt|ass|ssa|vtt)")) return false;
        String english = foldDirectoryText(titleEn).strip().replaceAll("[\\s._-]+", ".");
        if (!english.matches("[A-Za-z]+(?:\\.[A-Za-z]+){2,11}")) return false;
        String initials = english.replaceAll("([A-Za-z])[A-Za-z]*", "$1");
        String prefix = initials + "." + year + ".";
        String stem = video.substring(0, video.lastIndexOf('.'));
        if (!stem.regionMatches(true, 0, prefix, 0, prefix.length())) return false;
        String expectedSubtitle = english + stem.substring(initials.length());
        if (!subtitle.substring(0, subtitle.lastIndexOf('.')).equalsIgnoreCase(expectedSubtitle)) return false;
        String edition = stem.substring(prefix.length());
        if (SeasonSearchUtils.hasSeasonMarker(edition)) return false;
        String technical = edition.replaceFirst("(?i)-[a-z][a-z0-9]{1,11}$", "");
        return technical.matches("(?i)(?:4320p|2160p|1080[pi]|720p|4k|8k)\\..+")
                && MOVIE_RELEASE_TECHNICAL.matcher(technical).replaceAll(" ").matches("[\\s\\p{P}\\p{S}]*");
    }

    private boolean matchesSingleMovieRelease(List<MovieDirectorySnapshot> path, List<String> videos,
            Set<String> titles, int year) {
        boolean identified = false;
        for (MovieDirectorySnapshot folder : path) {
            String name = folder.name();
            if (name.isBlank()) continue;
            if (!compatibleMovieLabel(name, titles, year)) return false;
            if (matchesMovieReleaseStem(name, titles)) identified = true;
            else if (!isQualityDescription(DIRECTORY_YEAR_PATTERN.matcher(mediaText(name)).replaceAll(" "))) return false;
        }
        for (String video : videos) {
            if (!compatibleMovieLabel(video, titles, year)) return false;
            if (isPureQualityOrEditionMovieVideo(video, year)) continue;
            if (!matchesMovieReleaseStem(video.substring(0, video.lastIndexOf('.')), titles)) return false;
            identified = true;
        }
        return identified;
    }

    private boolean compatibleMovieLabel(String name, Set<String> titles, int year) {
        if (name.length() > 220 || MOVIE_COLLECTION_PATTERN.matcher(name).find()) return false;
        String spaced = mediaText(name).replaceAll("[\\p{P}\\p{S}]+", " ");
        return !conflictsWithMovie(spaced, titles, year) && mediaHeaderYearMatches(name, titles, year);
    }

    private boolean matchesMovieReleaseStem(String name, Set<String> titles) {
        String label = MOVIE_RELEASE_TECHNICAL.matcher(mediaText(name)).replaceAll(" ");
        // A number in the primary title (e.g. Blade Runner 2049) is not the release date.
        String extra = DIRECTORY_YEAR_PATTERN.matcher(stripMediaTitles(label, titles)).replaceAll(" ");
        if (namesMovieTarget(label, titles) && extra.matches("[\\s\\p{P}\\p{S}]*")) return true;
        String spelling = DIRECTORY_YEAR_PATTERN.matcher(label).replaceAll(" ").trim();
        if (titles.contains(normalizeDirectoryTitle(spelling))) return true;
        return titles.stream().anyMatch(title -> com.gying.movie.utils.ObfuscatedTitleMatcher.matchesMixedSpelling(spelling, title)
                || com.gying.movie.utils.ObfuscatedTitleMatcher.matches(spelling, title));
    }

    // Original-language metadata can differ from the English title used in distribution.
    // Compare the full release stem of every video. A matching folder alone is insufficient.
    private MovieShareSelection translatedMovie(MovieDirectoryScan scan, Long tmdbId, int year, Set<String> titles) {
        if (tmdb == null || tmdbId == null || tmdbId <= 0) return null;
        Map<MovieDirectorySnapshot, String> candidates = new LinkedHashMap<>();
        for (MovieDirectorySnapshot directory : scan.directories) {
            if (directory.collectionParent() || hasNestedDirectories(directory.list())
                    || observedMoviePath(scan, directory).stream().anyMatch(parent ->
                        MOVIE_COLLECTION_PATTERN.matcher(parent.name()).find() || conflictsWithMovie(parent.name(), titles, year))) continue;
            List<String> videos = directVideoNames(directory.list());
            if (videos.isEmpty() || videos.size() > 16) continue;
            Set<String> releases = new HashSet<>();
            for (String video : videos) {
                Matcher marker = DIRECTORY_YEAR_PATTERN.matcher(video);
                if (!marker.find() || Integer.parseInt(marker.group()) != year
                        || hasMovieTelevisionEvidence(video, titles) || hasConflictingMovieSequence(video, titles)
                        || !mediaHeaderYearMatches(video, titles, year)) {
                    releases.clear();
                    break;
                }
                releases.add(normalizeDirectoryTitle(video.substring(0, marker.start())));
            }
            if (releases.size() == 1 && releases.iterator().next().matches("[a-z][a-z0-9]{2,100}")) {
                candidates.put(directory, releases.iterator().next());
            }
        }
        if (candidates.isEmpty()) return null;
        JsonNode details;
        try {
            details = tmdb.fetchEnglishMovie(tmdbId);
        } catch (RuntimeException unavailable) {
            scan.metadataUnavailable = true;
            return null;
        }
        if (details == null || details.path("id").asLong() != tmdbId
                || !details.path("release_date").asText("").startsWith(year + "-")
                || !titles.contains(normalizeDirectoryTitle(details.path("original_title").asText("")))) return null;
        String english = normalizeDirectoryTitle(details.path("title").asText(""));
        var matching = candidates.entrySet().stream().filter(e -> english.equals(e.getValue())).toList();
        if (matching.size() != 1) return null;
        var selected = matching.get(0).getKey();
        verifyMoviePathUnchanged(scan, selected);
        return new MovieShareSelection(selected.shareUrl(), selected.parentShareUrl() != null);
    }

    private String findSeasonDirectory(
            String baseShareUrl,
            String currentShareUrl,
            int season,
            String seriesTitle,
            int depth,
            Set<String> visited) {
        JsonNode list = getShareDetailData(currentShareUrl).path("list");
        if (!list.isArray()) {
            return null;
        }
        for (JsonNode item : list) {
            String fid = item.path("fid").asText(null);
            String name = item.path("file_name").asText(null);
            if (item.path("dir").asBoolean(false)
                    && fid != null
                    && SeasonSearchUtils.matchesSeasonDirectory(name, seriesTitle, season)) {
                return baseShareUrl + "#/list/share/" + fid;
            }
        }
        if (depth >= 3) {
            return null;
        }
        for (JsonNode item : list) {
            String fid = item.path("fid").asText(null);
            if (!item.path("dir").asBoolean(false) || fid == null || !visited.add(fid)) {
                continue;
            }
            String resolved = findSeasonDirectory(
                    baseShareUrl,
                    baseShareUrl + "#/list/share/" + fid,
                    season,
                    seriesTitle,
                    depth + 1,
                    visited);
            if (resolved != null) {
                return resolved;
            }
            // An obfuscated first-season title must still identify its own subtree.
            String name=item.path("file_name").asText("");
            if (season == 1 && com.gying.movie.utils.ObfuscatedTitleMatcher.matches(name, seriesTitle)
                    && !SeasonSearchUtils.hasSeasonMarker(name) && !SeasonSearchUtils.isCollectionResource(name)) {
                String scoped=baseShareUrl + "#/list/share/" + fid;
                JsonNode content = getShareDetailData(scoped).path("list");
                // This path is transferred recursively: every child must be in the proven scope.
                // Nested folders need their own season/title decision; never accept them by spelling alone.
                boolean video = false;
                boolean nested = false;
                if (content.isArray()) for (JsonNode child : content) {
                    nested |= child.path("dir").asBoolean(false);
                    video |= !child.path("dir").asBoolean(false) && isVideoFile(child.path("file_name").asText(""));
                }
                if (video && !nested && !hasConflictingSeasonMarker(content, 1)) return scoped;
                throw new IllegalStateException("Quark identified title directory has no verified direct video scope");
            }
        }
        return null;
    }

    private boolean hasMovieTelevisionEvidence(String value, Set<String> titles) {
        if (value == null || value.isBlank()) return false;
        String evidence = stripMediaTitles(mediaText(value), titles);
        return SeasonSearchUtils.hasSeasonMarker(evidence)
                || Pattern.compile("(?<![0-9〇零一二两三四五六七八九十])(?:第\\s*)?[0-9〇零一二两三四五六七八九十]{1,6}\\s*季")
                        .matcher(evidence).find()
                || Pattern.compile("(?i)^\\s*(?:(?:\\[|【|\\()\\s*(?:电视剧|剧集|tv(?:[ _-]*series)?|television)\\s*(?:\\]|】|\\))"
                        + "|(?:电视剧|剧集|tv[ _-]*series|television)[ :：])").matcher(evidence).find();
    }

    private IllegalStateException movieMediaTypeConflict(Integer target, Set<Integer> observed, Set<String> evidence) {
        return new IllegalStateException("Quark source media type does not match the movie target; observedType=TV_SERIES; targetType=MOVIE; "
                + movieIdentityYears(target, observed) + "; evidence=" + String.join(",", new java.util.TreeSet<>(evidence)));
    }

    private IllegalStateException movieYearConflict(Integer target, Set<Integer> observed, Set<String> evidence) {
        return new IllegalStateException("Quark source movie year does not match the target; "
                + movieIdentityYears(target, observed) + "; evidence=" + String.join(",", new java.util.TreeSet<>(evidence)));
    }

    private String movieIdentityYears(Integer target, Set<Integer> observed) {
        String years = observed.isEmpty() ? "unknown" : observed.stream().sorted().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        return "observed=" + years + "; target=" + (target == null ? "unknown" : target);
    }

    private boolean namesMovieTarget(String name, Set<String> titles) {
        return titles.stream().anyMatch(title -> matchesMovieTitle(name, title));
    }

    private MovieShareSelection findMovieDirectory(
            String baseShareUrl, String currentShareUrl, String directoryName,
            Set<String> expectedTitles, Integer year, boolean trustedParent,
            int depth, Set<String> visited, String parentPath, String parentShareUrl,
            boolean collectionParent, boolean wrongParent, boolean televisionParent, MovieDirectoryScan scan) {
        if (!visited.add(currentShareUrl)) { scan.complete = false; return null; }
        if (visited.size() > MOVIE_DIRECTORY_MAX_COUNT) {
            scan.complete = false;
            throw scan.failure("Quark source movie directory scan limit reached", "INCOMPLETE");
        }
        JsonNode list = getShareDetailData(currentShareUrl).path("list");
        if (!list.isArray()) {
            throw new IllegalStateException("Quark source directory listing is unavailable");
        }
        String path = parentPath + "/" + directoryName;
        MovieDirectorySnapshot snapshot = new MovieDirectorySnapshot(currentShareUrl, parentShareUrl, directoryName,
                path, list.deepCopy(), collectionParent);
        scan.directories.add(snapshot);
        boolean collection = MOVIE_COLLECTION_PATTERN.matcher(directoryName).find();
        boolean anchoredCollection = collectionParent || matchesMovieCollection(directoryName, expectedTitles);
        Integer directoryYear = extractDirectoryYear(directoryName, expectedTitles);
        boolean televisionScope = televisionParent || hasMovieTelevisionEvidence(directoryName, expectedTitles);
        boolean targetDirectory = namesMovieTarget(directoryName, expectedTitles);
        boolean targetPath = observedMoviePath(scan, snapshot).stream().anyMatch(parent -> namesMovieTarget(parent.name(), expectedTitles));
        if (!collection && !televisionScope && targetDirectory && year != null && directoryYear != null && !year.equals(directoryYear)) {
            scan.conflictingYears.add(directoryYear);
            scan.yearEvidence.add("directory");
        }
        boolean wrongDirectory = wrongParent || televisionScope
                || year != null && directoryYear != null && !year.equals(directoryYear)
                || hasConflictingMovieSequence(directoryName, expectedTitles)
                || !collection && hasConflictingMoviePart(directoryName, expectedTitles);
        boolean trustedTitle = !collection && !wrongDirectory
                && (trustedParent || scoreMovieDirectory(directoryName, expectedTitles, year) >= MOVIE_DIRECTORY_MIN_SCORE);
        int videos = 0;
        int matchedVideos = 0;
        int qualityVersions = 0;
        boolean namedMovieVideo = false;
        boolean conflictingVideo = false;
        List<JsonNode> directories = new ArrayList<>();
        for (JsonNode item : list) {
            String name = item.path("file_name").asText("");
            if (item.path("dir").asBoolean(false)) {
                if (!item.path("fid").asText("").isBlank()) directories.add(item);
            } else if (isVideoFile(name)) {
                videos++;
                Integer fileYear = extractDirectoryYear(name, expectedTitles);
                boolean televisionVideo = hasMovieTelevisionEvidence(name, expectedTitles);
                boolean targetVideo = namesMovieTarget(name, expectedTitles);
                if ((televisionScope || televisionVideo) && (targetPath || targetVideo)) {
                    scan.televisionObserved = true;
                    scan.televisionEvidence.add("video");
                    if (televisionScope) scan.televisionEvidence.add("directory");
                    if (fileYear != null) scan.televisionYears.add(fileYear);
                    for (MovieDirectorySnapshot parent : observedMoviePath(scan, snapshot)) {
                        Integer parentYear = extractDirectoryYear(parent.name(), expectedTitles);
                        if (!MOVIE_COLLECTION_PATTERN.matcher(parent.name()).find() && parentYear != null) scan.televisionYears.add(parentYear);
                    }
                }
                if (!televisionScope && !televisionVideo && targetVideo && year != null && fileYear != null && !year.equals(fileYear)) {
                    scan.conflictingYears.add(fileYear);
                    scan.yearEvidence.add("video");
                    if (directoryYear != null && !year.equals(directoryYear)) {
                        scan.conflictingYears.add(directoryYear);
                        scan.yearEvidence.add("directory");
                    }
                }
                boolean festivalNextYear = trustedTitle && year != null && year.equals(directoryYear)
                        && !televisionScope && !televisionVideo
                        && isFestivalNextYearMovieVideo(name, expectedTitles, year);
                boolean conflict = televisionScope || televisionVideo
                        || year != null && fileYear != null && !year.equals(fileYear) && !festivalNextYear
                        || hasConflictingMovieSequence(name, expectedTitles)
                        || !festivalNextYear && hasUnmatchedMovieVideoTitle(name, targetVideo, fileYear, year, directoryName, trustedTitle);
                conflictingVideo |= conflict;
                if (!conflict && (festivalNextYear
                        || scoreMovieDirectory(name, expectedTitles, year) >= MOVIE_DIRECTORY_MIN_SCORE
                                && (year == null || year.equals(fileYear) || trustedTitle))) {
                    matchedVideos++;
                    namedMovieVideo |= targetVideo && year != null && year.equals(fileYear);
                } else if (!conflict && isPureQualityMovieVideo(name, year)) {
                    qualityVersions++;
                }
            }
        }
        if (televisionScope && targetPath) {
            scan.televisionObserved = true;
            scan.televisionEvidence.add("directory");
            if (directoryYear != null) scan.televisionYears.add(directoryYear);
        }
        boolean yearAnchoredDirectory = year != null && year.equals(directoryYear);
        boolean verifiedMovieVersions = namedMovieVideo && matchedVideos + qualityVersions == videos;
        if (videos > 0 && !collection && !wrongDirectory && !conflictingVideo
                && (trustedTitle || matchedVideos > 0 && (matchedVideos == videos || yearAnchoredDirectory)
                        || verifiedMovieVersions)) {
            if (verifiedMovieVersions && qualityVersions > 0) verifyMoviePathUnchanged(scan, snapshot);
            // If unverified subdirectories remain, copy only the proven direct videos.
            // In particular, never recursively save a parent containing another film.
            return new MovieShareSelection(currentShareUrl,
                    currentShareUrl.contains("#/list/share/") && directories.isEmpty());
        }
        if (depth >= MOVIE_DIRECTORY_MAX_DEPTH) {
            if (!directories.isEmpty()) scan.complete = false;
            return null;
        }
        directories.sort(Comparator.comparingInt((JsonNode item) -> {
            String name = item.path("file_name").asText("");
            int score = scoreMovieDirectory(name, expectedTitles, year);
            return year != null && year.equals(extractDirectoryYear(name, expectedTitles)) ? score + 100 : score;
        }).reversed());
        // A generic wrapper's date does not establish the release year of its movie children.
        // Named films and explicit installments still constrain every descendant.
        boolean movieYearScope = targetDirectory || expectedTitles.stream()
                .map(title -> title.replaceFirst("[0-9]{1,2}$", ""))
                .filter(title -> title.length() >= 4)
                .anyMatch(title -> normalizeDirectoryTitle(directoryName).contains(title))
                || Pattern.compile("^[\\s\\[【（(]*第?\\s*([0-9]+|[一二两三四五六七八九十])\\s*部")
                        .matcher(directoryName).find();
        boolean nextWrongParent = wrongParent || !collection
                && (hasConflictingMovieSequence(directoryName, expectedTitles)
                        || hasConflictingMoviePart(directoryName, expectedTitles)
                        || movieYearScope && year != null && directoryYear != null && !year.equals(directoryYear));
        for (JsonNode directory : directories) {
            String fid = directory.path("fid").asText();
            MovieShareSelection selected = findMovieDirectory(
                    baseShareUrl, baseShareUrl + "#/list/share/" + fid,
                    directory.path("file_name").asText(""), expectedTitles, year,
                    trustedTitle && !conflictingVideo, depth + 1, visited, path, currentShareUrl,
                    anchoredCollection, nextWrongParent, televisionScope, scan);
            if (selected != null) return selected;
        }
        return null;
    }

    private boolean isPureQualityMovieVideo(String name, Integer year) {
        if (name == null || name.length() > 220 || !isVideoFile(name)) return false;
        String text = mediaText(name).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (SeasonSearchUtils.hasSeasonMarker(text)
                || !Pattern.compile("(?i)(?:4k|8k|[0-9]{3,4}p|hdr|sdr|dv|杜比视界|高码率|蓝光|remux|uhd)")
                        .matcher(text).find()) return false;
        Matcher years = DIRECTORY_YEAR_PATTERN.matcher(text);
        while (years.find()) if (year == null || Integer.parseInt(years.group()) != year) return false;
        text = DIRECTORY_YEAR_PATTERN.matcher(text).replaceAll(" ");
        // A second encode can have just its bit depth, audio and embedded subtitle labels.
        text = text.replaceAll("(?i)(?<![a-z0-9])(?:8|10|12)bit(?![a-z0-9])|内封(?:中英双字|中英字幕|中文字幕|中字)", " ");
        text = stripMediaTechnicalTokens(text)
                .replaceAll("(?i)(?<![a-z])(?:dv|dolby[. _-]*vision|hq|[0-9]{1,3}fps)(?![a-z])", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return text.isBlank();
    }

    private boolean hasUnmatchedMovieVideoTitle(String name, boolean targetVideo, Integer fileYear,
            Integer year, String directoryName, boolean trustedTitle) {
        if (targetVideo || fileYear == null || year == null || isPureQualityMovieVideo(name, year)
                || isEncodingOnlyVideo(name, year, directoryName, trustedTitle)) return false;
        String title = mediaText(name).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        title = stripMediaTechnicalTokens(DIRECTORY_YEAR_PATTERN.matcher(title).replaceAll(" "))
                .replaceAll("(?i)(?<![a-z])(?:dv|dolby[. _-]*vision|hq|[0-9]{1,3}fps)(?![a-z])", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        if (title.matches("(?i)(?:[0-9]{1,3}|movie|video)?")) return false;
        return title.length() >= 3 || title.codePoints()
                .filter(character -> Character.UnicodeScript.of(character) == Character.UnicodeScript.HAN).count() >= 2;
    }

    private void verifyMoviePathUnchanged(MovieDirectoryScan scan, MovieDirectorySnapshot selected) {
        verifyMovieDirectoriesUnchanged(observedMoviePath(scan, selected));
    }

    private void verifyMovieDirectoriesUnchanged(List<MovieDirectorySnapshot> directories) {
        for (MovieDirectorySnapshot observed : directories) {
            JsonNode fresh = getShareDetailData(observed.shareUrl()).path("list");
            if (!fresh.isArray() || !directoryInventory(observed.list()).equals(directoryInventory(fresh))) {
                throw new IllegalStateException("Quark source target movie directory could not be identified; scope=CHANGED");
            }
        }
    }


    /** Only bounded, sanitized evidence is exposed to admin review. Never include file IDs, links or prompts. */
    public static final class DirectoryFailure extends IllegalStateException {
        private final Map<String, Object> review;
        DirectoryFailure(String message, String reason, int depth, int countLimit, boolean complete,
                List<String> names, String ai) {
            super(message);
            var candidates = names.stream().filter(name -> name != null && !name.isBlank())
                    .limit(8).map(DirectoryFailure::label).toList();
            review = Map.of("reason", reason, "depthLimit", depth, "directoryLimit", countLimit,
                    "visited", names.size(), "complete", complete, "ai", ai, "candidates", candidates);
        }
        private static String label(String value) {
            if (value.length() > 64 || !value.matches("[\\p{L}\\p{N} .()（）【】_-]+")
                    || value.matches("(?i).*(?:密码|提取码|口令|token|passw|cookie|https?|www[.]|[a-z0-9_-]{20}|[0-9]{8}).*")) {
                return "…";
            }
            return value;
        }
        public Map<String, Object> review() { return review; }
    }

    private static final class MovieDirectoryScan {
        private String ai = "NOT_REQUESTED";
        private DirectoryFailure failure(String message, String reason) {
            return new DirectoryFailure(message, reason, MOVIE_DIRECTORY_MAX_DEPTH, MOVIE_DIRECTORY_MAX_COUNT,
                    complete, directories.stream().map(MovieDirectorySnapshot::name).toList(), ai);
        }
        private final List<MovieDirectorySnapshot> directories = new ArrayList<>();
        private final Set<Integer> conflictingYears = new java.util.TreeSet<>();
        private final Set<Integer> televisionYears = new java.util.TreeSet<>();
        private final Set<String> yearEvidence = new LinkedHashSet<>();
        private final Set<String> televisionEvidence = new LinkedHashSet<>();
        private boolean televisionObserved;
        private boolean metadataUnavailable;
        private boolean complete = true;
    }

    private static final class SeasonDirectoryScan {
        private String ai = "NOT_REQUESTED";
        private DirectoryFailure failure(String message, String reason) {
            return new DirectoryFailure(message, reason, SEASON_DIRECTORY_MAX_DEPTH, SEASON_DIRECTORY_MAX_COUNT,
                    complete, directories.stream().map(SeasonDirectorySnapshot::name).toList(), ai);
        }
        private final List<SeasonDirectorySnapshot> directories = new ArrayList<>();
        private int annualItems;
        private int items;
        private boolean movieSetProbe;
        private boolean complete = true;
    }

    static record SeasonDirectorySnapshot(String shareUrl, String parentShareUrl, String name,
            String path, JsonNode list, boolean collectionParent) { }

    private record SeriesIdentity(String title, boolean primary) { }

    private record SeriesPathEvidence(SeriesIdentity identity, Integer part, Integer year,
            Integer premiereYear, boolean companion) { }

    private record MovieDirectorySnapshot(String shareUrl, String parentShareUrl, String name,
            String path, JsonNode list, boolean collectionParent) { }

    private List<MovieDirectorySnapshot> eligibleMovieDirectories(MovieDirectoryScan scan, String titleCn,
            String titleEn, Integer year, String sourceTitle, Set<String> titles) {
        if (year == null) return List.of();
        Integer sourceYear = extractDirectoryYear(sourceTitle, titles);
        boolean sourceCollection = sourceTitle != null && MOVIE_COLLECTION_PATTERN.matcher(sourceTitle).find();
        if (!sourceCollection && sourceYear != null && !year.equals(sourceYear)) return List.of();
        Set<String> primaryTitles = movieDirectoryTitles(titleCn, titleEn, null);
        boolean verifiedSource = sourceTitle != null && primaryTitles.stream().anyMatch(t -> matchesMovieTitle(sourceTitle, t));
        int installment = movieInstallment(titleCn, titleEn);
        return scan.directories.stream()
                .filter(snapshot -> verifiedSource || snapshot.collectionParent())
                .filter(snapshot -> observedMoviePath(scan, snapshot).stream().noneMatch(parent -> conflictsWithMovie(parent.name(), titles, year)))
                .filter(snapshot -> isSafeAbbreviatedMovieDirectory(snapshot, titleCn, titleEn, year, installment)
                        || isSafeEncryptedQualityMovieDirectory(snapshot, titleCn, titleEn, year, installment, sourceTitle)
                        || isSafeTranslatedReleaseMovieDirectory(snapshot, year, titles))
                .toList();
    }

    private boolean isSafeTranslatedReleaseMovieDirectory(MovieDirectorySnapshot snapshot, int year, Set<String> titles) {
        if (snapshot.parentShareUrl() == null || hasNestedDirectories(snapshot.list())
                || MOVIE_COLLECTION_PATTERN.matcher(snapshot.name()).find()
                || !namesMovieTarget(snapshot.name(), titles)
                || !Integer.valueOf(year).equals(extractDirectoryYear(snapshot.name(), titles))) return false;
        List<String> videos = directVideoNames(snapshot.list());
        if (videos.isEmpty() || videos.size() > 8) return false;
        Set<String> stems = new HashSet<>();
        for (String video : videos) {
            if (namesMovieTarget(video, titles) || hasMovieTelevisionEvidence(video, titles)
                    || hasConflictingMovieSequence(video, titles)) return false;
            Matcher marker = DIRECTORY_YEAR_PATTERN.matcher(video);
            if (!marker.find() || Integer.parseInt(marker.group()) != year
                    || !mediaHeaderYearMatches(video, titles, year)) return false;
            String stem = normalizeDirectoryTitle(video.substring(0, marker.start()));
            if (!stem.matches("[a-z][a-z0-9]{2,100}")) return false;
            stems.add(stem);
        }
        return stems.size() == 1;
    }

    private boolean isFestivalNextYearMovieVideo(String name, Set<String> expectedTitles, int year) {
        Integer fileYear = extractDirectoryYear(name, expectedTitles);
        if (fileYear == null || fileYear != year + 1 || hasConflictingMovieSequence(name, expectedTitles)) return false;
        String cleaned = mediaText(name).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        Matcher marker = DIRECTORY_YEAR_PATTERN.matcher(cleaned);
        String head = marker.find() ? cleaned.substring(0, marker.start()) : cleaned;
        String stem = normalizeDirectoryTitle(stripMediaTechnicalTokens(head));
        if (stem.length() < 4) return false;
        for (String expected : expectedTitles) {
            if (expected.equals(stem) || expected.length() >= stem.length() && expected.endsWith(stem)) return true;
        }
        return false;
    }

    private boolean isPureQualityOrEditionMovieVideo(String name, Integer year) {
        if (isPureQualityMovieVideo(name, year)) return true;
        if (name == null || name.length() > 220 || !isVideoFile(name)) return false;
        String text = mediaText(name).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (SeasonSearchUtils.hasSeasonMarker(text)) return false;
        if (!Pattern.compile("(?i)(?:4k|8k|[0-9]{3,4}p|hdr|sdr|dv|tc版?|ts版?|cam版?|v[0-9]|枪版|抢先版?|尝鲜版?|公映版?|加长版?|导演剪辑版?)")
                .matcher(text).find()) return false;
        Matcher years = DIRECTORY_YEAR_PATTERN.matcher(text);
        while (years.find()) if (year == null || Integer.parseInt(years.group()) != year) return false;
        text = DIRECTORY_YEAR_PATTERN.matcher(text).replaceAll(" ");
        text = stripMediaTechnicalTokens(text)
                .replaceAll("(?i)(?:tc版?|ts版?|cam版?|v[0-9]+|枪版|抢先版?|尝鲜版?|仅供尝鲜|公映版?|加长版?|导演剪辑版?|官方中字|hq|dv|dolby[. _-]*vision|[0-9]{1,3}fps)", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return text.isBlank();
    }

    private MovieShareSelection selectVerifiedFranchiseInstallment(MovieDirectoryScan scan, String titleCn,
            String titleEn, Set<String> expectedTitles, Integer year) {
        int installment = movieInstallment(titleCn, titleEn);
        if (installment < 2) return null;
        List<MovieDirectorySnapshot> matches = new ArrayList<>();
        for (MovieDirectorySnapshot snapshot : scan.directories) {
            if (!snapshot.collectionParent() || snapshot.parentShareUrl() == null
                    || hasNestedDirectories(snapshot.list())
                    || MOVIE_COLLECTION_PATTERN.matcher(snapshot.name()).find()
                    || hasMovieTelevisionEvidence(snapshot.name(), expectedTitles)
                    || !com.gying.movie.utils.ObfuscatedTitleMatcher.matchesInstallmentAbbreviation(
                            snapshot.name(), titleCn, installment)) continue;
            Integer dirYear = extractDirectoryYear(snapshot.name(), expectedTitles);
            if (year != null && dirYear != null && !year.equals(dirYear)) continue;
            List<String> videos = directVideoNames(snapshot.list());
            if (videos.isEmpty() || videos.size() > 16) continue;
            boolean allSafe = true;
            boolean yearProven = year == null || year.equals(dirYear);
            for (String video : videos) {
                Integer fileYear = extractDirectoryYear(video, expectedTitles);
                if (hasMovieTelevisionEvidence(video, expectedTitles)
                        || year != null && fileYear != null && !year.equals(fileYear)) {
                    allSafe = false;
                    break;
                }
                boolean allowed = namesMovieTarget(video, expectedTitles)
                        || com.gying.movie.utils.ObfuscatedTitleMatcher.matchesInstallmentAbbreviation(video, titleCn, installment)
                        || isPureQualityOrEditionMovieVideo(video, year)
                        || year != null && isEncodingOnlyVideo(video, year, snapshot.name(), true);
                if (!allowed) {
                    allSafe = false;
                    break;
                }
                if (year != null && year.equals(fileYear)) yearProven = true;
            }
            if (allSafe && yearProven) matches.add(snapshot);
        }
        if (matches.size() != 1) return null;
        MovieDirectorySnapshot selected = matches.get(0);
        verifyMoviePathUnchanged(scan, selected);
        return new MovieShareSelection(selected.shareUrl(), true);
    }

    private MovieShareSelection selectVerifiedFranchiseCollection(MovieDirectoryScan scan, String titleCn,
            String titleEn, Set<String> expectedTitles, Integer year) {
        int installment = movieInstallment(titleCn, titleEn);
        List<MovieDirectorySnapshot> matches = new ArrayList<>();
        for (MovieDirectorySnapshot snapshot : scan.directories) {
            if (snapshot.name().isBlank() || !matchesMovieCollection(snapshot.name(), expectedTitles)
                    || hasMovieTelevisionEvidence(snapshot.name(), expectedTitles)) continue;
            List<String> videos = directVideoNames(snapshot.list());
            if (videos.isEmpty() || videos.size() > 32) continue;
            boolean hasTargetVideo = false;
            boolean allFranchiseSafe = true;
            for (String video : videos) {
                if (hasMovieTelevisionEvidence(video, expectedTitles)) {
                    allFranchiseSafe = false;
                    break;
                }
                Integer fileYear = extractDirectoryYear(video, expectedTitles);
                boolean matchesTarget = (namesMovieTarget(video, expectedTitles)
                        || installment >= 2 && com.gying.movie.utils.ObfuscatedTitleMatcher.matchesInstallmentAbbreviation(
                                video, titleCn, installment))
                        && !hasConflictingMovieSequence(video, expectedTitles);
                if (matchesTarget && (year == null || year.equals(fileYear))) {
                    hasTargetVideo = true;
                    continue;
                }
                boolean sibling = matchesTarget
                        || isFranchiseSiblingVideo(video, expectedTitles)
                        || isNumberedFranchiseSiblingVideo(video, titleCn, fileYear)
                        || isPureQualityOrEditionMovieVideo(video, fileYear == null ? year : fileYear);
                if (!sibling) {
                    allFranchiseSafe = false;
                    break;
                }
            }
            if (hasTargetVideo && allFranchiseSafe) matches.add(snapshot);
        }
        if (matches.size() != 1) return null;
        MovieDirectorySnapshot selected = matches.get(0);
        verifyMoviePathUnchanged(scan, selected);
        return new MovieShareSelection(selected.shareUrl(), true);
    }

    private boolean isFranchiseSiblingVideo(String video, Set<String> expectedTitles) {
        String normalized = normalizeDirectoryTitle(video);
        for (String title : expectedTitles) {
            String stem = title.replaceFirst("[0-9]{1,2}$", "");
            if (stem.length() >= 4 && normalized.contains(stem)) return true;
        }
        return false;
    }

    private boolean isNumberedFranchiseSiblingVideo(String video, String titleCn, Integer fileYear) {
        if (video == null || !isVideoFile(video)) return false;
        for (int n = 1; n <= 9; n++) {
            if (com.gying.movie.utils.ObfuscatedTitleMatcher.matchesInstallmentAbbreviation(video, titleCn, n)) return true;
        }
        if (fileYear == null) return false;
        String text = mediaText(video).replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (SeasonSearchUtils.hasSeasonMarker(text)) return false;
        text = DIRECTORY_YEAR_PATTERN.matcher(text).replaceAll(" ");
        text = stripMediaTechnicalTokens(text)
                .replaceAll("(?i)(?:tc版?|ts版?|cam版?|v[0-9]+|枪版|尝鲜版?|彩蛋版?|仅供尝鲜|公映版?|加长版?|院线版?|导剪版?|导演剪辑版?|官方中字|hq|dv|dolby[. _-]*vision|[0-9]{1,3}fps)", " ")
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        return text.matches("^(?:第?[1-9]部?|[1-9])$");
    }

    private boolean hasDirectTransliteratedOrTitledVideo(JsonNode list, Set<String> titles,
            String titleCn, String titleEn, String aliases) {
        for (String video : directVideoNames(list)) {
            if (hasTargetTitleOrPinyin(video, titles)
                    || QuarkEpisodeScope.matchesFansubOrTransliteratedEpisode(video, titles, titleCn, titleEn, aliases)) return true;
        }
        return false;
    }
    private boolean isSafeEncryptedQualityMovieDirectory(MovieDirectorySnapshot snapshot, String titleCn,
            String titleEn, int year, int installment, String sourceTitle) {
        Set<String> titles = movieDirectoryTitles(titleCn, titleEn, null);
        if (snapshot.parentShareUrl() == null || sourceTitle == null
                || MOVIE_COLLECTION_PATTERN.matcher(sourceTitle).find()
                || !Integer.valueOf(year).equals(extractDirectoryYear(sourceTitle, titles))
                || !namesMovieTarget(sourceTitle, titles)
                || MOVIE_COLLECTION_PATTERN.matcher(snapshot.name()).find()
                || !hasPlausibleEncryptedLabel(snapshot.name(), titleCn)) return false;
        Integer directoryYear = extractDirectoryYear(snapshot.name(), titles);
        if (directoryYear != null && directoryYear != year) return false;
        String heading = stripMediaTechnicalTokens(DIRECTORY_YEAR_PATTERN.matcher(mediaText(snapshot.name())).replaceAll(" "))
                .replaceAll("[\\s\\p{P}\\p{S}]+", "");
        Matcher suffix = Pattern.compile("(?<![0-9])([0-9]{1,2})$").matcher(heading);
        if (suffix.find() && Integer.parseInt(suffix.group(1)) != installment) return false;
        int videos = 0;
        for (JsonNode item : snapshot.list()) {
            String name = item.path("file_name").asText("");
            if (item.path("dir").asBoolean(false) || !isPureQualityMovieVideo(name, year)) return false;
            videos++;
        }
        return videos > 0 && videos <= 8;
    }

    private boolean hasPlausibleEncryptedLabel(String value, String titleCn) {
        if (value == null || titleCn == null || value.length() > 120) return false;
        String text = mediaText(value);
        if (!text.matches("[\\p{IsHan}a-zA-Z0-9\\s\\p{P}\\p{S}]+")) return false;
        String latin = text.replaceAll("[^a-zA-Z]", "");
        if (latin.length() > 12 || !latin.matches("[A-Z]*")) return false;
        String target = IcuPool.toSimplified(mediaText(titleCn)).replaceAll("[^\\p{IsHan}]", "");
        String candidate = IcuPool.toSimplified(text).replaceAll("[^\\p{IsHan}]", "");
        if (target.length() < 3 || candidate.length() < 2 || candidate.length() > target.length() + 3) return false;
        int cursor = 0;
        int shared = 0;
        for (int index = 0; index < candidate.length(); index++) {
            int position = target.indexOf(candidate.charAt(index), cursor);
            if (position >= 0) {
                shared++;
                cursor = position + 1;
            }
        }
        return shared >= 2;
    }

    private MovieShareSelection selectMovieDirectoryWithAi(MovieDirectoryScan scan, String titleCn,
            String titleEn, String aliases, Integer year, String sourceTitle, Set<String> titles) {
        List<MovieDirectorySnapshot> eligible = eligibleMovieDirectories(scan, titleCn, titleEn, year, sourceTitle, titles);
        if (eligible.isEmpty() || eligible.size() > 8) return null;
        int installment = movieInstallment(titleCn, titleEn);
        List<QuarkMovieDirectoryAiClient.Candidate> candidates = new ArrayList<>();
        for (MovieDirectorySnapshot snapshot : eligible) {
            List<String> videoNames = new ArrayList<>();
            for (JsonNode item : snapshot.list()) {
                if (isVideoFile(item.path("file_name").asText(""))) videoNames.add(item.path("file_name").asText());
            }
            String id = "d" + candidates.size();
            candidates.add(new QuarkMovieDirectoryAiClient.Candidate(id, snapshot.path(), List.copyOf(videoNames)));
        }
        String selectedId = directoryAi.select(titleCn, titleEn, aliases, year, installment, List.copyOf(candidates));
        scan.ai = selectedId == null ? "NO_SELECTION" : "SELECTED";
        if (selectedId == null) return null;
        for (int i = 0; i < candidates.size(); i++) {
            if (!selectedId.equals(candidates.get(i).id())) continue;
            MovieDirectorySnapshot selected = eligible.get(i);
            // Every observed ancestor contributes scope; re-read the complete path after inference.
            for (MovieDirectorySnapshot observed : observedMoviePath(scan, selected)) {
                JsonNode fresh = getShareDetailData(observed.shareUrl()).path("list");
                if (!directoryInventory(observed.list()).equals(directoryInventory(fresh))) return null;
            }
            org.slf4j.LoggerFactory.getLogger(QuarkAutoSaveClient.class).info(
                    "event=quark_movie_directory_ai status=CONFIRMED candidates={}", candidates.size());
            return new MovieShareSelection(selected.shareUrl(), true);
        }
        return null;
    }

    private List<MovieDirectorySnapshot> observedMoviePath(MovieDirectoryScan scan, MovieDirectorySnapshot leaf) {
        List<MovieDirectorySnapshot> path = new ArrayList<>();
        MovieDirectorySnapshot current = leaf;
        while (current != null) {
            path.add(current);
            String parent = current.parentShareUrl();
            current = parent == null ? null : scan.directories.stream()
                    .filter(directory -> parent.equals(directory.shareUrl())).findFirst().orElseThrow();
        }
        return path;
    }

    private boolean conflictsWithMovie(String name, Set<String> titles, Integer year) {
        Integer observedYear = extractDirectoryYear(name, titles);
        boolean collection = MOVIE_COLLECTION_PATTERN.matcher(name).find();
        return hasMovieTelevisionEvidence(name, titles)
                || !collection && observedYear != null && !year.equals(observedYear)
                || hasConflictingMovieSequence(name, titles)
                || !collection && hasConflictingMoviePart(name, titles);
    }

    private List<String> directoryInventory(JsonNode list) {
        List<String> inventory = new ArrayList<>();
        for (JsonNode item : list) inventory.add(item.path("fid").asText() + "\u0000"
                + item.path("file_name").asText() + "\u0000" + item.path("dir").asBoolean(false)
                + "\u0000" + item.path("size").asLong());
        inventory.sort(String::compareTo);
        return inventory;
    }

    private boolean isSafeAbbreviatedMovieDirectory(MovieDirectorySnapshot snapshot, String titleCn,
            String titleEn, int year, int installment) {
        Set<String> titles = movieDirectoryTitles(titleCn, titleEn, null);
        if (snapshot.parentShareUrl() == null || snapshot.name().length() > 220
                || MOVIE_COLLECTION_PATTERN.matcher(snapshot.name()).find()
                || !Integer.valueOf(year).equals(extractDirectoryYear(snapshot.name(), titles))) return false;
        String heading = snapshot.name().replaceFirst("^[\\s\\[【（(]+", "");
        Matcher boundary = Pattern.compile("(?:[（(]?\\s*(?:18|19|20)\\d{2}|[\\]】])").matcher(heading);
        if (!boundary.find()) return false;
        String abbreviation = normalizeDirectoryTitle(Normalizer.normalize(heading.substring(0, boundary.start()), Normalizer.Form.NFKC));
        Matcher suffix = Pattern.compile("(?<![0-9])([0-9]{1,2})$").matcher(abbreviation);
        if (!suffix.find() || Integer.parseInt(suffix.group(1)) != installment) return false;
        String core = abbreviation.substring(0, suffix.start());
        if (!matchesConsecutiveChineseCore(core, titleCn)) return false;
        int videos = 0;
        for (JsonNode item : snapshot.list()) {
            if (item.path("dir").asBoolean(false)) return false;
            String name = item.path("file_name").asText("");
            if (!isVideoFile(name)) continue;
            videos++;
            if (hasMovieTelevisionEvidence(name, titles)
                    || !Integer.valueOf(year).equals(extractDirectoryYear(name, titles)) || hasConflictingMovieSequence(name, titles)
                    || !(scoreMovieDirectory(name, titles, year) >= MOVIE_DIRECTORY_MIN_SCORE || isEncodingOnlyVideo(name, year, snapshot.name()))) return false;
        }
        return videos > 0 && videos <= 8;
    }

    private boolean matchesConsecutiveChineseCore(String core, String title) {
        if (title == null || core.length() > 80
                || core.codePoints().filter(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN).count() < 2) return false;
        String normalized = normalizeDirectoryTitle(title).replaceFirst("[0-9]{1,2}$", "");
        int[] chars = normalized.codePoints().toArray();
        for (int start = 0; start < chars.length; start++) {
            Set<Integer> positions = Set.of(0);
            for (int end = start; end < chars.length; end++) {
                int cp = chars[end];
                if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN) break;
                String literal = new String(Character.toChars(cp));
                String pinyin = normalizeDirectoryTitle(IcuPool.toPinyin(literal));
                Set<Integer> next = new HashSet<>();
                for (int position : positions) {
                    if (core.startsWith(literal, position)) next.add(position + literal.length());
                    if (pinyin.matches("[a-z]{2,6}") && core.startsWith(pinyin, position)) next.add(position + pinyin.length());
                }
                positions = next;
                if (end - start + 1 >= 3 && positions.contains(core.length())) return true;
                if (positions.isEmpty()) break;
            }
        }
        return false;
    }

    private boolean isEncodingOnlyVideo(String name, int year, String directoryName) {
        return isEncodingOnlyVideo(name, year, directoryName, false);
    }

    private boolean isEncodingOnlyVideo(String name, int year, String directoryName, boolean trustedTitle) {
        String base = name.replaceFirst("(?i)\\.(?:mp4|mkv|avi|mov|wmv|flv|ts|m4v|webm|rmvb|iso)$", "");
        if (!base.matches("^" + year + "[._ -].+")) return false;
        base = base.substring(5);
        Matcher uploader = Pattern.compile("-([\\p{IsHan}A-Za-z0-9_]{1,30})$").matcher(base);
        if (uploader.find() && (Pattern.compile(Pattern.quote(uploader.group(1)) + "(?:独家)?封装")
                .matcher(directoryName).find() || trustedTitle && Pattern.compile(
                        "(?i)(?:2160p|1080p|720p|4k|8k|remux|uhd|bluray|hdr|sdr|dv)")
                        .matcher(base.substring(0, uploader.start())).find())) base = base.substring(0, uploader.start());
        for (String token : base.split("[. _-]+")) {
            if (!token.matches("(?i)(?:2160p|1080p|720p|4k|8k|uhd|bluray|bd|remux|hevc|avc|h26[45]|x26[45]|dv|hdr|hdr10|hdr10\\+|truehd|ddp?|aac|ac3|dts|hd|ma[0-9]?|atmos|web|dl|webrip|hdrip|proper|repack|imax|[0-9]{1,2}bit|[0-9]{1,2})")) return false;
        }
        return true;
    }

    private int movieInstallment(String titleCn, String titleEn) {
        for (String title : new String[] {titleCn, titleEn}) {
            if (title == null) continue;
            Matcher suffix = Pattern.compile("(?<![0-9])([0-9]{1,2})$").matcher(normalizeDirectoryTitle(title));
            if (suffix.find()) return Integer.parseInt(suffix.group(1));
        }
        return 1;
    }

    private boolean matchesMovieCollection(String name, Set<String> titles) {
        if (!MOVIE_COLLECTION_PATTERN.matcher(name).find()) return false;
        String normalized = normalizeDirectoryTitle(name);
        for (String title : titles) {
            if (matchesMovieTitle(name, title)) return true;
            String stem = title.replaceFirst("[0-9]{1,2}$", "");
            if (stem.length() >= 4 && (matchesMovieTitle(name, stem)
                    || normalized.contains(stem)
                    || com.gying.movie.utils.ObfuscatedTitleMatcher.matchesFranchiseCollectionTitle(name, stem))) return true;
        }
        return false;
    }

    private boolean hasConflictingMovieSequence(String name, Set<String> expectedTitles) {
        String normalized = normalizeDirectoryTitle(name);
        boolean conflicting = false;
        for (String title : expectedTitles) {
            int start = normalized.indexOf(title);
            if (start < 0) continue;
            if (matchesMovieTitle(name, title)) return false;
            conflicting = true;
        }
        return conflicting;
    }

    private boolean matchesMovieTitle(String name, String title) {
        if (com.gying.movie.utils.ObfuscatedTitleMatcher.matches(name, title)) return true;
        String normalizedName = foldDirectoryText(name);
        // Preserve token boundaries while allowing release-name punctuation.
        // Normalizing first would concatenate "2.2016" and hide a sequel number.
        String separators = "[\\s\\p{Punct}，。！？、：；（）《》【】「」『』]*";
        StringBuilder expression = new StringBuilder();
        for (int index = 0; index < title.length(); index++) {
            if (index > 0) expression.append(separators);
            expression.append(Pattern.quote(title.substring(index, index + 1)));
        }
        Matcher match = Pattern.compile(expression.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                .matcher(normalizedName);
        while (match.find()) {
            if (Character.isDigit(title.charAt(title.length() - 1)) && match.end() < normalizedName.length()
                    && Character.isDigit(normalizedName.charAt(match.end()))) continue;
            String suffix = normalizedName.substring(match.end()).replaceFirst("^[\\s\\p{Punct}，。！？、：；（）《》【】]+", "");
            Matcher number = Pattern.compile("^([0-9]+)").matcher(suffix);
            if (number.find() && number.group(1).length() <= 2
                    && !"1".equals(number.group(1)) && !suffix.matches("(?i)^(?:4|8)k.*")) continue;
            if (suffix.matches("^第?[二两三四五六七八九十]部.*")) continue;
            return true;
        }
        return false;
    }

    private boolean hasConflictingMoviePart(String directoryName, Set<String> titles) {
        Matcher part = Pattern.compile("^\\s*第?\\s*([0-9]+|[一二两三四五六七八九十])\\s*部").matcher(directoryName);
        if (!part.find()) return false;
        String value = part.group(1);
        int number;
        if (value.matches("[0-9]+")) {
            try { number = Integer.parseInt(value); }
            catch (NumberFormatException invalid) { return true; }
        } else {
            number = "两".equals(value) ? 2 : "一二三四五六七八九十".indexOf(value) + 1;
        }
        Set<Integer> expected = new HashSet<>();
        for (String title : titles) {
            Matcher suffix = Pattern.compile("(?<![0-9])([0-9]{1,2})$").matcher(title);
            if (suffix.find()) expected.add(Integer.parseInt(suffix.group(1)));
        }
        if (expected.isEmpty()) expected.add(1);
        return !expected.contains(number);
    }

    private Set<String> movieDirectoryTitles(String titleCn, String titleEn, String aliases) {
        Set<String> titles = new LinkedHashSet<>();
        addNormalizedTitle(titles, titleCn);
        if (titleEn != null && !titleEn.isBlank()) {
            for (String part : titleEn.split("[/|]+")) {
                addNormalizedTitle(titles, part);
            }
        }
        if (aliases != null && !aliases.isBlank()) {
            for (String alias : aliases.split("[/|,，、]+")) {
                addNormalizedTitle(titles, alias);
            }
        }
        return titles;
    }

    private int scoreMovieDirectory(String directoryName, Set<String> expectedTitles, Integer expectedYear) {
        String normalizedName = normalizeDirectoryTitle(directoryName);
        if (normalizedName.isBlank()) {
            return -1;
        }
        Integer directoryYear = extractDirectoryYear(directoryName, expectedTitles);
        if (expectedYear != null && directoryYear != null && !expectedYear.equals(directoryYear)) {
            return -1;
        }
        int score = -1;
        for (String expectedTitle : expectedTitles) {
            if (normalizedName.equals(expectedTitle)) {
                score = Math.max(score, 400 + expectedTitle.length());
            } else if (expectedTitle.length() >= 2 && matchesMovieTitle(directoryName, expectedTitle)) {
                score = Math.max(score, 250 + expectedTitle.length());
            } else if (normalizedName.length() >= 4 && expectedTitle.contains(normalizedName)) {
                score = Math.max(score, 100 + normalizedName.length());
            }
        }
        if (score >= 0 && expectedYear != null && expectedYear.equals(directoryYear)) {
            score += 50;
        }
        return score;
    }

    private void addNormalizedTitle(Set<String> titles, String value) {
        String normalized = normalizeDirectoryTitle(value);
        if (normalized.length() >= 2) {
            titles.add(normalized);
        }
    }

    private String normalizeDirectoryTitle(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return foldDirectoryText(value).toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]+", "");
    }

    private String foldDirectoryText(String value) {
        if (value == null || value.isEmpty()) return "";
        String normalized = IcuPool.toSimplified(Normalizer.normalize(
                com.gying.movie.utils.ObfuscatedTitleMatcher.normalizeIdeographs(value), Normalizer.Form.NFKC));
        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFD)
                .replaceAll("(?<=\\p{IsLatin})\\p{M}+", "");
        return Normalizer.normalize(normalized, Normalizer.Form.NFC);
    }

    private Integer extractDirectoryYear(String value, Set<String> titles) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String remaining = value;
        for (String title : titles.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            StringBuilder expression = new StringBuilder();
            if (Character.isDigit(title.charAt(0))) expression.append("(?<!\\d)");
            for (int index = 0; index < title.length(); index++) {
                if (index > 0) expression.append("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』]*");
                expression.append(Pattern.quote(title.substring(index, index + 1)));
            }
            if (Character.isDigit(title.charAt(title.length() - 1))) expression.append("(?!\\d)");
            remaining = Pattern.compile(expression.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(remaining).replaceAll(" ");
        }
        Matcher matcher = DIRECTORY_YEAR_PATTERN.matcher(remaining);
        return matcher.find() ? Integer.valueOf(matcher.group()) : null;
    }

    private JsonNode getShareDetailData(String shareUrl) {
        return qqFilePlan == null ? loadShareDetailData(shareUrl) : qqFilePlan.read(shareUrl);
    }

    private JsonNode loadShareDetailData(String shareUrl) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/get_share_detail")
                .queryParam("token", properties.getQuark().getToken())
                .toUriString();
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(
                    url,
                    new HttpEntity<>(Map.of("shareurl", shareUrl), headers),
                    String.class);
            JsonNode body = objectMapper.readTree(response.getBody());
            if (body == null || !body.path("success").asBoolean(false)) {
                throw new IllegalStateException(shareDetailFailure(body));
            }
            if (!body.path("data").path("list").isArray()) {
                throw new IllegalStateException("quark-auto-save share detail response has no directory list");
            }
            return body.path("data");
        } catch (RestClientResponseException e) {
            JsonNode body = null;
            try {
                body = objectMapper.readTree(e.getResponseBodyAsString());
            } catch (Exception ignored) {
                // A proxy may return HTML; only structured error fields are retained.
            }
            throw new IllegalStateException("quark-auto-save share detail request failed: HTTP "
                    + e.getStatusCode().value() + "; " + shareDetailFailure(body));
        } catch (RestClientException e) {
            throw new IllegalStateException("quark-auto-save share detail request failed ("
                    + e.getClass().getSimpleName() + ")");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("quark-auto-save share detail response parse failed");
        }
    }

    private String shareDetailFailure(JsonNode body) {
        String detail = null;
        if (body != null && body.isObject()) {
            // This endpoint uses data.error; older versions also use top-level
            // error/message/msg. Retain only diagnostic fields, never the full body.
            for (JsonNode node : List.of(body.path("data").path("error"), body.path("error"),
                    body.path("data"), body)) {
                if (node.isTextual() && !node.asText().isBlank()) {
                    detail = node.asText();
                    break;
                }
                for (String field : List.of("message", "msg", "error")) {
                    JsonNode value = node.path(field);
                    if (value.isTextual() && !value.asText().isBlank()) {
                        detail = value.asText();
                        break;
                    }
                }
                if (detail != null) break;
            }
        }
        JsonNode code = body == null ? null : body.path("data").path("code");
        if (code == null || !code.isIntegralNumber()) code = body == null ? null : body.path("code");
        String codeText = code != null && code.isIntegralNumber() ? "; upstream code " + code.asText() : "";
        return "read Quark share directory failed: "
                + (detail == null ? "upstream did not provide an error detail" : safeShareDetail(detail)) + codeText;
    }

    private String safeShareDetail(String detail) {
        String safe = detail.replaceAll("(?i)https?://\\S+", "[url]")
                .replaceAll("(?i)(cookie|authorization)\\s*[:=]\\s*[^\\r\\n]+", "$1=[redacted]")
                .replaceAll("(?i)((?:access[_-]?)?token|stoken|password|passwd|pwd|passcode|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+", "$1=[redacted]")
                .replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 800 ? safe.substring(0, 800) : safe;
    }

    private String stripDirectoryFragment(String shareUrl) {
        if (shareUrl == null) {
            return null;
        }
        int fragment = shareUrl.indexOf('#');
        return fragment < 0 ? shareUrl : shareUrl.substring(0, fragment);
    }

    public JsonNode addTask(Map<String, Object> payload) {
        requireAccountReady();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/api/add_task")
                .queryParam("token", properties.getQuark().getToken())
                .toUriString();
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(url, new HttpEntity<>(payload, headers),
                    String.class);
            JsonNode body = objectMapper.readTree(response.getBody());
            if (!body.path("success").asBoolean(false)) {
                throw new IllegalStateException(body.path("message").asText("quark-auto-save add task failed"));
            }
            return body;
        } catch (RestClientException e) {
            throw new IllegalStateException("quark-auto-save add task request failed", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("quark-auto-save add task response parse failed: " + e.getMessage(), e);
        }
    }

    public String runTaskNow(Map<String, Object> payload) {
        requireConfigured();
        Object owner = payload == null ? null : payload.get(QqTransferMarker.QUARK_ACCOUNT_ID);
        if (owner != null) {
            if (!(owner instanceof String accountId)) throw new IllegalStateException("QQ Quark account owner marker is invalid");
            return runTaskNow(payload, accountId);
        }
        if (payload != null && payload.containsKey("qq_file_plan")) throw new IllegalStateException("QUARK_FILE_PLAN_INVALID");
        return runRequest(Map.of("tasklist", Collections.singletonList(payload)));
    }

    public String runTaskNow(Map<String, Object> payload, String accountId) {
        requireQqAccountRouting(payload != null && payload.containsKey("qq_file_plan"));
        requireAccountId(accountId);
        if (payload == null || !QqTransferMarker.ORIGIN.equals(payload.get("origin"))
                || !accountId.equals(payload.get(QqTransferMarker.QUARK_ACCOUNT_ID))
                || !(payload.get("savepath") instanceof String savePath)
                || !savePath.equals(payload.get("targetPath"))) {
            throw new IllegalStateException("QQ Quark execution owner or target does not match task marker");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        Map<String, Object> executionTask = new LinkedHashMap<>();
        for (String field : List.of("taskname", "shareurl", "savepath", "pattern", "replace", "update_subdir",
                "ignore_extension", "origin", "targetPath", "qq_file_plan", QqTransferMarker.QUARK_ACCOUNT_ID)) {
            if (payload.containsKey(field)) executionTask.put(field, payload.get(field));
        }
        request.put("tasklist", Collections.singletonList(executionTask));
        request.put("execution_scope", "QQ_TEMPORARY");
        request.put(QqTransferMarker.QUARK_ACCOUNT_ID, accountId);
        return runRequest(request);
    }

    private String runRequest(Map<String, Object> request) {
        requireConfigured();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/run_script_now")
                .queryParam("token", properties.getQuark().getToken())
                .toUriString();
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(url, new HttpEntity<>(request, headers),
                    String.class);
            return response.getBody();
        } catch (RestClientException e) {
            throw new IllegalStateException("quark-auto-save run task request failed", e);
        }
    }

    /** Account IDs are hashes of the stable __uid, never Cookie hashes or array indexes. */
    public List<String> getConfiguredAccountIds() {
        requireConfigured();
        return List.copyOf(configuredAccountCookies().keySet());
    }

    public String getAccountCookie(String accountId) {
        if (accountId == null) return getPrimaryCookie();
        requireConfigured();
        requireAccountId(accountId);
        String cookie = configuredAccountCookies().get(accountId);
        if (cookie == null) throw new IllegalStateException("QUARK_ACCOUNT_NOT_CONFIGURED: task owner is unavailable; check the configured account");
        return cookie;
    }

    private Map<String, String> configuredAccountCookies() {
        JsonNode cookies = loadConfigData().path("cookie");
        if (!cookies.isArray() || cookies.isEmpty()) {
            throw new AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED: no configured transfer account");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (JsonNode item : cookies) {
            String cookie = item.isTextual() ? item.asText() : null;
            if (!hasUsableCookie(cookie) || cookie.length() > 16384
                    || cookie.chars().anyMatch(character -> character < 32 || character == 127)) {
                throw new IllegalStateException("QUARK_ACCOUNT_ID_UNAVAILABLE: configured account lacks its stable identity");
            }
            Matcher uid = ACCOUNT_UID_FIELD_PATTERN.matcher(cookie);
            if (!uid.find()) throw new IllegalStateException("QUARK_ACCOUNT_ID_UNAVAILABLE: configured account lacks its stable identity");
            String identity = uid.group(1);
            if (uid.find()) throw new IllegalStateException("QUARK_ACCOUNT_ID_AMBIGUOUS: duplicate stable identity field");
            identity = identity.trim();
            if (!ACCOUNT_UID_VALUE_PATTERN.matcher(identity).matches()) {
                throw new IllegalStateException("QUARK_ACCOUNT_ID_UNAVAILABLE: configured account lacks its stable identity");
            }
            String accountId = ResourceHubHashUtils.sha256(identity);
            if (result.putIfAbsent(accountId, cookie.trim()) != null) {
                throw new IllegalStateException("QUARK_ACCOUNT_ID_AMBIGUOUS: configured accounts have duplicate identities");
            }
        }
        return result;
    }

    private void requireAccountId(String accountId) {
        if (accountId == null || !accountId.matches("[a-f0-9]{64}")) {
            throw new IllegalStateException("QQ Quark account owner marker is invalid");
        }
    }

    public void requireQqAccountRouting() {
        requireQqAccountRouting(false);
    }

    private void requireQqAccountRouting(boolean filePlan) {
        requireConfigured();
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/get_execution_capabilities").queryParam("token", properties.getQuark().getToken()).toUriString();
        try {
            JsonNode body = objectMapper.readTree(restTemplate.getForEntity(url, byte[].class).getBody());
            JsonNode capability = body == null ? null : body.path("data");
            if (body == null || !body.path("success").asBoolean(false)
                    || !capability.path("qq_account_routing").asBoolean(false)
                    || capability.path("qq_account_routing_version").asInt(0) != 1
                    || filePlan && !capability.path("qq_file_plan").booleanValue()) {
                throw new IllegalStateException("QUARK_ACCOUNT_ROUTING_UNAVAILABLE: transfer service does not support account-bound QQ tasks");
            }
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("QUARK_ACCOUNT_ROUTING_UNAVAILABLE: cannot confirm account-bound QQ execution");
        }
    }

    /** Read-only official account check. Only definite authentication failures allow a pre-transfer fallback. */
    public void verifyAccount(String accountId) {
        String cookie = getAccountCookie(accountId);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) quark-cloud-drive/3.14.2");
        headers.set("Origin", "https://pan.quark.cn");
        headers.set("Referer", "https://pan.quark.cn/");
        String url = UriComponentsBuilder.fromUriString("https://drive-pc.quark.cn")
                .path("/1/clouddrive/file/sort").queryParam("pr", "ucpro").queryParam("fr", "pc")
                .queryParam("uc_param_str", "").queryParam("pdir_fid", "0").queryParam("_page", "1")
                .queryParam("_size", "1").queryParam("_fetch_total", "0").toUriString();
        try {
            ResponseEntity<String> response = accountVerificationTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode body = objectMapper.readTree(response.getBody());
            int code = body == null ? -1 : body.path("code").asInt(-1);
            if (code == 31004 || code == 50051) {
                if (configCache != null) configCache.set(null);
                throw new AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED: account verification rejected; upstream code " + code);
            }
            if (code != 0 || !body.path("data").path("list").isArray()) {
                throw new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: upstream code " + code);
            }
        } catch (RestClientResponseException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                if (configCache != null) configCache.set(null);
                throw new AccountAuthenticationException("QUARK_ACCOUNT_LOGIN_EXPIRED: account verification failed; HTTP 401");
            }
            throw new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: HTTP " + status);
        } catch (RestClientException error) {
            throw new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: account verification request failed (" + error.getClass().getSimpleName() + ")");
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("QUARK_ACCOUNT_VERIFICATION_FAILED: invalid official account response");
        }
    }

    public static final class AccountAuthenticationException extends IllegalStateException {
        public AccountAuthenticationException(String message) { super(message); }
    }

    public void requireAccountReady() {
        try {
            getPrimaryCookie();
        } catch (IllegalStateException e) {
            if (!isTransientConfigRequestFailure(e)) {
                throw e;
            }
        }
    }

    public String getPrimaryCookie() {
        requireConfigured();
        JsonNode data = loadConfigData();
        JsonNode cookies = data.path("cookie");
        String cookie = cookies.isArray() && !cookies.isEmpty() ? cookies.get(0).asText(null) : null;
        if (!hasUsableCookie(cookie)) {
            // The upstream service owns its authenticated config. A protected environment
            // fallback may be used in memory, but never POST a Cookie back to /update.
            String fallbackCookie = firstUsableCookie(System.getenv("QUARK_COOKIE"), System.getenv("quark_cookie"));
            if (fallbackCookie != null) {
                return fallbackCookie;
            }
            throw new IllegalStateException("quark-auto-save cookie is not configured; configure the upstream WebUI or QUARK_COOKIE");
        }
        return cookie.trim();
    }

    private JsonNode loadConfigData() {
        String cacheKey = configCache == null ? null : properties.getQuark().getBaseUrl() + "|" + properties.getQuark().getToken();
        if (configCache != null) {
            CachedConfigData cached = configCache.get();
            if (cached != null && cacheKey.equals(cached.cacheKey()) && System.nanoTime() < cached.expiresAtNanos()) {
                return cached.data();
            }
        }
        String url = UriComponentsBuilder.fromUriString(properties.getQuark().getBaseUrl())
                .path("/data")
                .queryParam("token", properties.getQuark().getToken())
                .toUriString();
        RestClientException lastRequestError = null;
        for (int attempt = 1; attempt <= CONFIG_CHECK_ATTEMPTS; attempt++) {
            try {
                ResponseEntity<byte[]> response = restTemplate.getForEntity(url, byte[].class);
                JsonNode body = objectMapper.readTree(response.getBody());
                if (!body.path("success").asBoolean(false)) {
                    if (configCache != null) configCache.set(null);
                    throw new IllegalStateException(body.path("message").asText("quark-auto-save is not logged in"));
                }
                JsonNode data = body.path("data");
                if (configCache != null) {
                    configCache.set(new CachedConfigData(cacheKey, data, System.nanoTime() + CONFIG_CACHE_TTL_NANOS));
                }
                return data;
            } catch (RestClientException e) {
                lastRequestError = e;
                if (attempt < CONFIG_CHECK_ATTEMPTS) {
                    sleep(CONFIG_CHECK_RETRY_INTERVAL_MS);
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("quark-auto-save config check response parse failed", e);
            }
        }
        throw new IllegalStateException("quark-auto-save config check request failed", lastRequestError);
    }

    private boolean hasUsableCookie(String cookie) {
        if (cookie == null || cookie.isBlank()) {
            return false;
        }
        String trimmed = cookie.trim();
        return !trimmed.startsWith("Your pan.quark.cn Cookie");
    }

    private String firstUsableCookie(String... cookies) {
        if (cookies == null) {
            return null;
        }
        for (String cookie : cookies) {
            if (hasUsableCookie(cookie)) {
                return cookie.trim();
            }
        }
        return null;
    }

    private boolean isTransientConfigRequestFailure(IllegalStateException error) {
        return error.getMessage() != null
                && error.getMessage().startsWith("quark-auto-save config check request failed");
    }

    private void sleep(long intervalMs) {
        try {
            Thread.sleep(intervalMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while checking quark-auto-save configuration", e);
        }
    }

    private void requireConfigured() {
        if (properties.getQuark().getBaseUrl() == null || properties.getQuark().getBaseUrl().isBlank()) {
            throw new IllegalStateException("quark-auto-save base URL is not configured");
        }
        if (properties.getQuark().getToken() == null || properties.getQuark().getToken().isBlank()) {
            throw new IllegalStateException("quark-auto-save API token is not configured");
        }
    }

    public record MovieShareSelection(String shareUrl, boolean recursive) {
    }

    private record ContentInspection(boolean hasVideo, boolean hasConflictingSeason) {
    }
}
