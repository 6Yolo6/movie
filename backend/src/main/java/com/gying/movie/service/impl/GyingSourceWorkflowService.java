package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.client.GyingSourceClient;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.client.TmdbClient;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.service.IBaiduTransferTaskService;
import com.gying.movie.service.IBaiduTransferRunnerService;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.MovieSearchCandidate;
import com.gying.movie.dto.MetadataCrawlRange;
import com.gying.movie.dto.DiscoveredResource;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.dto.TmdbListItem;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.MovieSourceIdentity;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IMovieSourceIdentityService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.GyingMetadataMatcher;
import com.gying.movie.utils.MovieTitleMatcher;
import com.gying.movie.utils.ResourceTitleMatcher;
import com.gying.movie.utils.ResourceNamingUtils;
import com.gying.movie.utils.SeasonSearchUtils;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.GyingTorrentLinks;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class GyingSourceWorkflowService {
    private static final ObjectMapper CATALOG_MAPPER = new ObjectMapper();
    private static final int MAX_CATALOG_PAGES = MetadataCrawlRange.maxPages("GYING");
    private static final String CATALOG_CHECKPOINT = "catalogCollection";
    private static final Set<String> TYPE_CODES = Set.of("mv", "tv", "ac");
    private static final Pattern RELEASE_YEAR_PATTERN = Pattern.compile("(?<!\\d)((?:18|19|20)\\d{2})(?!\\d)");
    private static final Pattern QUALITY_PATTERN = Pattern.compile(
            "(?i)(8K|4K|2160P|1080P|720P|HDR10\\+?|HDR|DV|杜比视界|蓝光|WEB[- .]?DL)");
    private static final int MAX_TRANSFER_CANDIDATES = 5;
    private static final String GYING_UNAVAILABLE_REASON = "GYING 源当前不可用，已跳过本次操作，稍后重试";
    private static final String PANSOU_FALLBACK_REASON = "GYING 源当前不可用，已改用 PanSou 等其他来源处理";
    private static final String FALLBACK_UNAVAILABLE_REASON = "GYING 源当前不可用，其他来源也暂时不可用，已跳过本次操作";
    private static final String POSTER_SKIPPED_REASON = "GYING 源当前不可用，其他来源也未找到可用海报，已跳过本次操作";
    private static final int MAX_PANSOU_SEARCH_KEYWORDS = 3;

    private final GyingSourceClient gyingSourceClient;
    private final TmdbClient tmdbClient;
    private final SeasonMetadataCompletion seasonMetadataCompletion;
    private final PosterStorageService posterStorageService;
    private final PanSouClient panSouClient;
    private final IMovieMetadataService movieService;
    private final IMovieSourceIdentityService sourceIdentityService;
    private final IResourceLinkService resourceLinkService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IQuarkTransferTaskService transferTaskService;
    private final IQuarkTransferRunnerService transferRunnerService;
    private final IResourceHubPublishService resourceHubPublishService;
    private final IQuarkShareService quarkShareService;
    private final IXunleiTransferTaskService xunleiTransferTaskService;
    private final IXunleiTransferRunnerService xunleiTransferRunnerService;

    @Autowired(required = false)
    private IBaiduTransferTaskService baiduTransferTaskService;
    @Autowired(required = false)
    private IBaiduTransferRunnerService baiduTransferRunnerService;
    @Autowired(required = false)
    private BaiduWebClient baiduWebClient;
    @Autowired(required = false)
    private QuarkShareClient quarkShareClient;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate publicationEvents;

    private void recordVerifiedPublication(ResourceLink resource) {
        recordVerifiedPublication(resource, "GYING_PUBLISH");
    }

    private void recordVerifiedPublication(ResourceLink resource, String operation) {
        if (publicationEvents == null || resource.getId() == null) return;
        try {
            publicationEvents.update("""
                    INSERT INTO resource_operation_log(movie_id, resource_link_id, operation_type, provider, status)
                    VALUES (?, ?, ?, ?, 'SUCCESS')
                    """, resource.getMovieId(), resource.getId(), operation, resource.getProvider());
        } catch (org.springframework.dao.DataAccessException error) {
            // A logging failure must never trigger another external submission.
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Failed to record verified GYING publication for resource {}", resource.getId());
        }
    }

    @Autowired
    private P2pArchiveTaskService p2pArchiveTaskService;

    @Autowired
    private ResourceHubProperties resourceHubProperties = new ResourceHubProperties();

    @Autowired
    public GyingSourceWorkflowService(
            GyingSourceClient gyingSourceClient,
            TmdbClient tmdbClient,
            PosterStorageService posterStorageService,
            PanSouClient panSouClient,
            IMovieMetadataService movieService,
            IMovieSourceIdentityService sourceIdentityService,
            IResourceLinkService resourceLinkService,
            IResourceDiscoveryResultService discoveryResultService,
            IQuarkTransferTaskService transferTaskService,
            IQuarkTransferRunnerService transferRunnerService,
            IResourceHubPublishService resourceHubPublishService,
            IQuarkShareService quarkShareService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            IXunleiTransferRunnerService xunleiTransferRunnerService) {
        this.gyingSourceClient = gyingSourceClient;
        this.tmdbClient = tmdbClient;
        this.posterStorageService = posterStorageService;
        this.panSouClient = panSouClient;
        this.movieService = movieService;
        this.sourceIdentityService = sourceIdentityService;
        this.resourceLinkService = resourceLinkService;
        this.discoveryResultService = discoveryResultService;
        this.transferTaskService = transferTaskService;
        this.transferRunnerService = transferRunnerService;
        this.resourceHubPublishService = resourceHubPublishService;
        this.quarkShareService = quarkShareService;
        this.xunleiTransferTaskService = xunleiTransferTaskService;
        this.xunleiTransferRunnerService = xunleiTransferRunnerService;
        this.seasonMetadataCompletion = new SeasonMetadataCompletion(
                tmdbClient, posterStorageService, movieService, sourceIdentityService,
                resourceLinkService, discoveryResultService);
    }

    public GyingSourceWorkflowService(GyingSourceClient gc, TmdbClient tc, PosterStorageService pc, PanSouClient ps,
            IMovieMetadataService ms, IMovieSourceIdentityService si, IResourceLinkService rl,
            IResourceDiscoveryResultService dr, IQuarkTransferTaskService qt, IQuarkTransferRunnerService qr,
            IResourceHubPublishService rp, IQuarkShareService qs) {
        this(gc, tc, pc, ps, ms, si, rl, dr, qt, qr, rp, qs, null, null);
    }

    public List<Map<String, Object>> recentCandidates(int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 60);
        List<Map<String, Object>> items = mapList(gyingSourceClient.get("/recent?limit=" + safeLimit).get("items"));
        for (Map<String, Object> item : items) {
            enrichCandidate(item);
        }
        return items;
    }

    public List<Map<String, Object>> recentTransferCandidates(String typeCode, int limit) {
        if (!TYPE_CODES.contains(typeCode)) throw new IllegalArgumentException("Invalid recent transfer type");
        int safeLimit = Math.min(Math.max(limit, 1), 20);
        return mapList(gyingSourceClient.get("/recent?limit=100").get("items")).stream()
                .filter(item -> typeCode.equals(item.get("typeCode")))
                .limit(safeLimit)
                .toList();
    }

    public List<MovieSearchCandidate> searchCandidates(String keyword, int limit) {
        return searchCandidates(keyword, limit, true);
    }

    /** Suggestions identify a film; cloud resources are checked after selection. */
    public List<MovieSearchCandidate> suggestCandidates(String keyword, int limit) {
        return searchCandidates(keyword, limit, false);
    }

    private List<MovieSearchCandidate> searchCandidates(String keyword, int limit, boolean requireCloudResource) {
        String safeKeyword = required(keyword, "search keyword");
        int safeLimit = Math.min(Math.max(limit, 1), 30);
        List<Map<String, Object>> items = mapList(gyingSourceClient.get("/search", Map.of(
                "q", safeKeyword,
                "mode", 2,
                "limit", safeLimit)).get("items"));
        return items.stream()
                .filter(item -> !requireCloudResource || hasSearchableCloudResource(item))
                .map(item -> {
                    String typeCode = stringValue(item.get("typeCode"));
                    String mid = stringValue(item.get("mid"));
                    String title = stringValue(item.get("title"));
                    String originalTitle = firstText(
                            stringValue(item.get("titleEn")),
                            stringValue(item.get("aliases")));
                    Integer year = integerValue(item.get("year"));
                    MovieMetadata localMovie = resolveLocalMovie(typeCode, mid, title, year);
                    return new MovieSearchCandidate(
                            localMovie == null ? null : localMovie.getTmdbId(),
                            "mv".equalsIgnoreCase(typeCode) ? "movie" : "tv",
                            title,
                            originalTitle,
                            year,
                            scoreSearchCandidate(safeKeyword, title, originalTitle),
                            "GYING",
                            typeCode,
                            mid,
                            localMovie == null ? null : localMovie.getId());
                })
                .filter(candidate -> (requireCloudResource || candidate.getScore() > 0) && hasText(candidate.getTitle())
                        && hasText(candidate.getSourceType())
                        && hasText(candidate.getSourceId()))
                .sorted(Comparator.comparingInt(MovieSearchCandidate::getScore).reversed())
                .limit(safeLimit)
                .toList();
    }

    private boolean hasSearchableCloudResource(Map<String, Object> item) {
        String typeCode = stringValue(item.get("typeCode"));
        String mid = stringValue(item.get("mid"));
        if (!hasText(typeCode) || !hasText(mid)) {
            return false;
        }
        try {
            Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + typeCode + "/" + mid);
            return thirdPartyResources(snapshot).stream().anyMatch(resource -> {
                String provider = firstText(stringValue(resource.get("provider")), "").toUpperCase(Locale.ROOT);
                return resourceHubProperties.isDriveShareCollectionEnabled(provider)
                        && hasText(stringValue(resource.get("url")));
            });
        } catch (Exception ignored) {
            return false;
        }
    }

    public List<DiscoveredResource> discoverResources(MovieMetadata movie, int limit) {
        return discoverResources(movie, limit, false);
    }

    /** Reads third-party source URLs only; never schedules or performs a transfer. */
    public List<DiscoveredResource> discoverOriginalResources(MovieMetadata movie, int limit) {
        return discoverResources(movie, limit, true);
    }

    private List<DiscoveredResource> discoverResources(MovieMetadata movie, int limit, boolean originalLinksOnly) {
        if (movie == null) {
            return List.of();
        }
        int safeLimit = Math.min(Math.max(limit, 1), originalLinksOnly ? 300 : 20);
        List<String> typeCodes = gyingTypeCodes(movie);
        MovieSourceIdentity identity = findGyingIdentity(movie.getId());
        if (identity == null) {
            identity = discoverGyingIdentityBySearch(movie, typeCodes);
        }
        if (identity == null) {
            return List.of();
        }

        Map<String, Object> snapshot = gyingSourceClient.get(
                "/movie/" + identity.getSourceType() + "/" + identity.getExternalId());
        List<Map<String, Object>> candidates = thirdPartyResources(snapshot).stream()
                .filter(item -> originalLinksOnly || DriveTransferPolicy.allowed(movie, resourceProvider(item)))
                .filter(item -> originalLinksOnly ? resourceHubProperties.isDriveDiscoveryEnabled(resourceProvider(item))
                        : resourceHubProperties.isDriveShareCollectionEnabled(resourceProvider(item))).toList();
        return (originalLinksOnly ? selectOriginalLinkCandidates(candidates) : selectTransferCandidates(candidates)).stream()
                .map(item -> {
                    DiscoveredResource resource = new DiscoveredResource();
                    resource.setTitle(firstText(stringValue(item.get("title")), stringValue(snapshot.get("title"))));
                    resource.setProvider(resourceProvider(item));
                    resource.setUrl(stringValue(item.get("url")));
                    resource.setCode(stringValue(item.get("code")));
                    resource.setSource("GYING");
                    resource.setSourceRef(stringValue(item.get("source_id")));
                    return resource;
                })
                .filter(item -> originalLinksOnly ? resourceHubProperties.isDriveDiscoveryEnabled(item.getProvider())
                        : resourceHubProperties.isDriveShareCollectionEnabled(item.getProvider()))
                .filter(item -> hasText(item.getUrl()))
                .filter(item -> ResourceTitleMatcher.isRelevant(movie, item.getTitle(), null))
                .limit(safeLimit)
                .toList();
    }

    public Map<String, Object> syncCatalogMetadata(String source, int page, int limit) {
        return syncCatalogMetadata(source, page, limit, null);
    }

    /** Automatic crawls read a full catalog page, then process only this bounded batch. */
    public Map<String, Object> syncCatalogMetadata(String source, int page, int limit, Integer offset) {
        String normalizedSource = required(source, "GYING catalog source").toUpperCase(Locale.ROOT);
        String typeCode = switch (normalizedSource) {
            case "HITS_MOVIE", "CSCORE_MOVIE", "TIME_MOVIE", "SCORE_MOVIE" -> "mv";
            case "HITS_TV", "CSCORE_TV", "TIME_TV", "SCORE_TV" -> "tv";
            case "HITS_ANIME", "CSCORE_ANIME", "TIME_ANIME", "SCORE_ANIME" -> "ac";
            default -> throw new IllegalArgumentException("Unsupported GYING catalog source: " + source);
        };
        String sort = normalizedSource.startsWith("CSCORE_") ? "cscore"
                : normalizedSource.startsWith("TIME_") ? "time"
                : normalizedSource.startsWith("SCORE_") ? "score" : "hits";
        int safePage = Math.min(Math.max(page, 1), MAX_CATALOG_PAGES);
        int safeLimit = Math.min(Math.max(limit, 1), 20);
        List<Map<String, Object>> pageItems = fetchCatalogCandidates(typeCode, sort, safePage,
                offset == null ? safeLimit : 100);
        int start = Math.min(Math.max(offset == null ? 0 : offset, 0), pageItems.size());
        List<Map<String, Object>> candidates = pageItems.subList(start, Math.min(start + safeLimit, pageItems.size()));
        int inserted = 0;
        int linked = 0;
        int failed = 0;
        int skipped = 0;
        Map<String, String> completedInBatch = new LinkedHashMap<>();
        int directResourceLinks = 0;
        int directResourceFailures = 0;
        Set<String> movieIds = new LinkedHashSet<>();
        Set<String> resourceDiscoveryMovieIds = new LinkedHashSet<>();
        Set<String> insertedMovieIds = new LinkedHashSet<>();
        List<String> errors = new ArrayList<>();
        List<Map<String, Object>> failedItems = new ArrayList<>();

        for (Map<String, Object> candidate : candidates) {
            String mid = stringValue(candidate.get("mid"));
            try {
                if (offset != null) {
                    String fingerprint = catalogFingerprint(typeCode, candidate);
                    String completedMovieId = completedInBatch.get(fingerprint);
                    if (completedMovieId == null) completedMovieId = completedCatalogMovie(typeCode, candidate);
                    if (completedMovieId != null) {
                        skipped++;
                        movieIds.add(completedMovieId);
                        completedInBatch.put(fingerprint, completedMovieId);
                        continue;
                    }
                }
                CatalogMovie resolved = resolveCatalogMovie(typeCode, candidate);
                String movieId = resolved.movieId();
                movieIds.add(movieId);
                if (resolved.inserted()) {
                    inserted++;
                    insertedMovieIds.add(movieId);
                } else {
                    linked++;
                }
                if (resolved.inserted() || !hasActiveDiskResource(movieId)) resourceDiscoveryMovieIds.add(movieId);
                try {
                    directResourceLinks += syncGyingDirectResources(movieId, typeCode, mid, offset != null);
                    if (offset != null) {
                        recordCatalogCompletion(movieId, typeCode, candidate);
                        completedInBatch.put(catalogFingerprint(typeCode, candidate), movieId);
                    }
                } catch (Exception resourceError) {
                    directResourceFailures++;
                    failedItems.add(catalogFailure(typeCode, candidate, "P2P", resourceError));
                    if (errors.size() < 10) errors.add(mid + " P2P: " + resourceError.getClass().getSimpleName());
                }
            } catch (Exception error) {
                failed++;
                failedItems.add(catalogFailure(typeCode, candidate, "METADATA", error));
                if (errors.size() < 10) errors.add(firstText(mid, "unknown") + ": " + error.getClass().getSimpleName());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pageSize", pageItems.size());
        result.put("source", normalizedSource);
        result.put("page", safePage);
        result.put("requested", safeLimit);
        result.put("processed", inserted + linked + skipped);
        result.put("skipped", skipped);
        result.put("inserted", inserted);
        result.put("linked", linked);
        result.put("movieIds", List.copyOf(movieIds));
        result.put("insertedMovieIds", List.copyOf(insertedMovieIds));
        result.put("resourceDiscoveryMovieIds", List.copyOf(resourceDiscoveryMovieIds));
        result.put("directResourceLinks", directResourceLinks);
        result.put("directResourceFailures", directResourceFailures);
        result.put("failed", failed);
        result.put("errors", errors);
        result.put("failedItems", failedItems);
        return result;
    }

    /** Cheap heads used by daily updates; no per-movie enrichment or cloud work. */
    public List<Map<String, Object>> catalogUpdateHead(String source, int page) {
        String normalized = required(source, "GYING catalog source").toUpperCase(Locale.ROOT);
        String typeCode = catalogUpdateType(normalized);
        String sort = normalized.startsWith("CSCORE_") ? "cscore" : normalized.startsWith("TIME_") ? "time"
                : normalized.startsWith("SCORE_") ? "score" : "hits";
        if (page < 1 || page > MetadataUpdatesCheckpoint.HEAD_PAGES) throw new IllegalArgumentException("Invalid update head page");
        Map<String, Object> response = gyingSourceClient.get("/catalog?typeCode=" + typeCode + "&sort=" + sort
                + "&page=" + page + "&limit=100");
        if (!(response.get("items") instanceof List<?> items) || items.size() > 100)
            throw new IllegalStateException("GYING update catalog response is invalid");
        for (Object item : items) if (!(item instanceof Map<?, ?>))
            throw new IllegalStateException("GYING update catalog item is invalid");
        return mapList(items);
    }

    public static String catalogUpdateType(String source) {
        return switch (source) {
            case "HITS_MOVIE", "CSCORE_MOVIE", "TIME_MOVIE", "SCORE_MOVIE" -> "mv";
            case "HITS_TV", "CSCORE_TV", "TIME_TV", "SCORE_TV" -> "tv";
            case "HITS_ANIME", "CSCORE_ANIME", "TIME_ANIME", "SCORE_ANIME" -> "ac";
            default -> throw new IllegalArgumentException("Unsupported GYING update source");
        };
    }

    public boolean catalogUpdateComplete(Map<String, Object> candidate) {
        return completedCatalogMovie(normalizeTypeCode(stringValue(candidate.get("typeCode"))), candidate) != null;
    }

    /** COMPLETE requires the same successful metadata/P2P/archive path as automatic ranges. */
    public boolean collectCatalogUpdate(Map<String, Object> candidate) {
        String typeCode = normalizeTypeCode(stringValue(candidate.get("typeCode")));
        String mid = required(stringValue(candidate.get("mid")), "GYING movie id");
        if (!mid.matches("[A-Za-z0-9]{1,100}")) throw new IllegalArgumentException("Invalid GYING movie id");
        CatalogMovie movie = resolveCatalogMovie(typeCode, candidate);
        syncGyingDirectResources(movie.movieId(), typeCode, mid, true);
        recordCatalogCompletion(movie.movieId(), typeCode, candidate);
        return movie.inserted();
    }

    /** Exact source identity plus durable collection evidence; title matching alone never skips a crawl. */
    private String completedCatalogMovie(String typeCode, Map<String, Object> candidate) {
        MovieSourceIdentity identity = exactCatalogIdentity(typeCode, candidate);
        if (identity == null) return null;
        MovieMetadata movie = movieService.getById(identity.getMovieId());
        if (movie == null || !identity.getMovieId().equals(movie.getId()) || movie.getDeletedAt() != null
                || !"ACTIVE".equals(movie.getStatus()) || !GyingMetadataMatcher.typeCompatible(movie.getCategory(), typeCode)) return null;
        ObjectNode evidence = catalogEvidence(identity);
        JsonNode checkpoint = evidence.path(CATALOG_CHECKPOINT);
        if (!checkpoint.isMissingNode()) {
            return "COMPLETE".equals(checkpoint.path("status").asText())
                    && movie.getId().equals(checkpoint.path("movieId").asText())
                    && catalogFingerprint(typeCode, candidate).equals(checkpoint.path("fingerprint").asText())
                    ? movie.getId() : null;
        }
        // A usable owned archive proves legacy collection completed beyond individual link writes.
        // Partial P2P writes and failed archive enqueue must retain their automatic retry path.
        var source = new GyingMetadataMatcher.SourceMetadata(typeCode, stringValue(candidate.get("title")),
                integerValue(candidate.get("year")), integerValue(candidate.get("season")), List.of(), List.of());
        if (!GyingMetadataMatcher.score(movie, source).autoMatch()) return null;
        return resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .eq("movie_id", movie.getId()).eq("status", "ACTIVE").eq("link_status", "NORMAL")
                .eq("auto_collected", true).isNull("deleted_at").isNotNull("validated_at")
                .eq("source", "GYING_P2P_ARCHIVE").eq("type", "TORRENT")) > 0 ? movie.getId() : null;
    }

    private MovieSourceIdentity exactCatalogIdentity(String typeCode, Map<String, Object> candidate) {
        String mid = required(stringValue(candidate.get("mid")), "GYING movie id");
        required(stringValue(candidate.get("title")), "GYING movie title");
        if (!mid.matches("[A-Za-z0-9]{1,100}")) throw new IllegalArgumentException("Invalid GYING movie id");
        Integer candidateSeason = "mv".equals(typeCode) ? null : GyingMetadataMatcher.validSeason(integerValue(candidate.get("season")));
        int safeSeason = candidateSeason == null ? 0 : candidateSeason;
        MovieSourceIdentity identity = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                .eq("source", "GYING").eq("source_type", typeCode).eq("external_id", mid).eq("season", safeSeason)
                .apply("BINARY external_id = BINARY {0}", mid).in("match_status", List.of("AUTO", "CONFIRMED"))
                .orderByDesc("confidence").last("LIMIT 1"), false);
        if (identity == null || identity.getId() == null || !"GYING".equals(identity.getSource())
                || !typeCode.equals(identity.getSourceType()) || !mid.equals(identity.getExternalId())
                || !Set.of("AUTO", "CONFIRMED").contains(identity.getMatchStatus()) || !hasText(identity.getMovieId())) return null;
        return Objects.equals(safeSeason, identity.getSeason()) ? identity : null;
    }

    private void recordCatalogCompletion(String movieId, String typeCode, Map<String, Object> candidate) {
        MovieSourceIdentity identity = exactCatalogIdentity(typeCode, candidate);
        if (identity == null || !movieId.equals(identity.getMovieId())) {
            throw new IllegalStateException("Collected GYING identity was not persisted");
        }
        ObjectNode evidence = catalogEvidence(identity);
        ObjectNode checkpoint = evidence.putObject(CATALOG_CHECKPOINT);
        checkpoint.put("status", "COMPLETE");
        checkpoint.put("movieId", movieId);
        checkpoint.put("fingerprint", catalogFingerprint(typeCode, candidate));
        checkpoint.put("collectedAt", LocalDateTime.now().toString());
        UpdateWrapper<MovieSourceIdentity> update = new UpdateWrapper<MovieSourceIdentity>()
                .eq("id", identity.getId()).eq("movie_id", movieId).apply("BINARY movie_id = BINARY {0}", movieId)
                .eq("source", "GYING").eq("source_type", typeCode).eq("external_id", identity.getExternalId())
                .eq("season", identity.getSeason()).apply("BINARY external_id = BINARY {0}", identity.getExternalId())
                .in("match_status", List.of("AUTO", "CONFIRMED"));
        if (identity.getEvidenceJson() == null) update.isNull("evidence_json");
        else update.apply("BINARY CAST(evidence_json AS CHAR) = BINARY {0}", identity.getEvidenceJson());
        if (!sourceIdentityService.update(update.set("evidence_json", evidence.toString()).set("updated_at", LocalDateTime.now()))) {
            throw new IllegalStateException("GYING collection checkpoint was not persisted");
        }
    }

    private ObjectNode catalogEvidence(MovieSourceIdentity identity) {
        if (hasText(identity.getEvidenceJson())) {
            try {
                JsonNode evidence = CATALOG_MAPPER.readTree(identity.getEvidenceJson());
                if (evidence instanceof ObjectNode object) return object;
            } catch (Exception ignored) { }
        }
        return CATALOG_MAPPER.createObjectNode();
    }

    private String catalogFingerprint(String typeCode, Map<String, Object> candidate) {
        ObjectNode fingerprint = CATALOG_MAPPER.createObjectNode();
        fingerprint.put("typeCode", typeCode);
        fingerprint.put("mid", required(stringValue(candidate.get("mid")), "GYING movie id"));
        fingerprint.put("title", required(stringValue(candidate.get("title")), "GYING movie title"));
        fingerprint.put("year", integerValue(candidate.get("year")));
        fingerprint.put("season", "mv".equals(typeCode) ? null : GyingMetadataMatcher.validSeason(integerValue(candidate.get("season"))));
        return ResourceHubHashUtils.sha256(fingerprint.toString());
    }

    private record CatalogMovie(String movieId, boolean inserted) {}

    /** Same idempotent metadata/P2P path for bounded, isolated item retries. */
    public void retryCatalogItem(Map<String, Object> candidate) {
        String typeCode = normalizeTypeCode(stringValue(candidate.get("typeCode")));
        String mid = required(stringValue(candidate.get("mid")), "GYING movie id");
        if (!mid.matches("[A-Za-z0-9]{1,100}")) throw new IllegalArgumentException("Invalid GYING movie id");
        Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + typeCode + "/" + mid);
        if (hasText(stringValue(snapshot.get("mid"))) && !mid.equals(stringValue(snapshot.get("mid")))) {
            throw new IllegalStateException("Retry source identity changed");
        }
        Map<String, Object> fresh = new LinkedHashMap<>();
        fresh.put("typeCode", typeCode); fresh.put("mid", mid);
        for (String field : List.of("title", "year", "season")) if (snapshot.get(field) != null) fresh.put(field, snapshot.get(field));
        CatalogMovie movie = resolveCatalogMovie(typeCode, fresh);
        syncGyingDirectResources(movie.movieId(), typeCode, mid);
    }

    private CatalogMovie resolveCatalogMovie(String typeCode, Map<String, Object> candidate) {
        String mid = required(stringValue(candidate.get("mid")), "GYING movie id");
        String title = required(stringValue(candidate.get("title")), "GYING movie title");
        Integer year = integerValue(candidate.get("year"));
        Integer season = "mv".equals(typeCode) ? null : GyingMetadataMatcher.validSeason(integerValue(candidate.get("season")));
        MovieMetadata existing = resolveLocalMovie(typeCode, mid, title, year);
        CatalogMatch detailed = existing == null ? resolveNearYearCatalogMovie(typeCode, mid, title, year) : null;
        if (detailed != null) existing = detailed.movie();
        if (existing != null) {
            var metadata = new GyingMetadataMatcher.SourceMetadata(typeCode, title, year, season, List.of(), List.of());
            var evidence = detailed == null ? GyingMetadataMatcher.score(existing, metadata) : detailed.evidence();
            if (!evidence.autoMatch()) {
                detailed = resolveNearYearCatalogMovie(typeCode, mid, title, year);
                if (detailed != null && existing.getId().equals(detailed.movie().getId())) evidence = detailed.evidence();
            }
            if (!evidence.autoMatch()) throw new IllegalStateException("GYING metadata did not pass strict local matching");
            saveIdentity(existing.getId(), "GYING", typeCode, mid, season,
                    evidence.score(), "STRICT_CATALOG_METADATA", "AUTO", evidence.reasons());
            // Only repair impossible legacy ordinals after exact primary title + year validation.
            // A legitimate season conflict remains a review item, never silently overwritten.
            if (season != null && existing.getSeason() != null && existing.getSeason() > 99
                    && title.equals(existing.getTitleCn()) && java.util.Objects.equals(year, existing.getYear())
                    && year != null) {
                MovieMetadata patch = new MovieMetadata();
                patch.setId(existing.getId()); patch.setSeason(season);
                if (!movieService.updateById(patch)) throw new IllegalStateException("Legacy season correction was not saved");
                existing.setSeason(season);
            }
            return new CatalogMovie(existing.getId(), false);
        }
        String targetMovieId = gyingMovieId(typeCode, mid);
        MovieMetadata target = movieService.getById(targetMovieId);
        if (target != null && !targetMovieId.equals(target.getId())) {
            throw new IllegalStateException("Case-sensitive local movie identity collision requires review");
        }
        gyingSourceClient.post("/ingest", Map.of("typeCode", typeCode, "mid", mid,
                "targetMovieId", targetMovieId, "uploadPoster", true, "includeResources", false));
        MovieMetadata saved = movieService.getById(targetMovieId);
        if (saved == null || !targetMovieId.equals(saved.getId())) throw new IllegalStateException("GYING metadata was not saved");
        return new CatalogMovie(targetMovieId, true);
    }

    private record CatalogMatch(MovieMetadata movie, GyingMetadataMatcher.MatchEvidence evidence) {}

    /** A one-year release-date discrepancy needs cast/director evidence, not a lower match threshold. */
    private CatalogMatch resolveNearYearCatalogMovie(String typeCode, String mid, String title, Integer year) {
        if (!"mv".equals(typeCode) || year == null) return null;
        List<MovieMetadata> candidates = movieService.list(new QueryWrapper<MovieMetadata>()
                .ne("status", "DELETED").isNull("deleted_at")
                .and(query -> query.eq("title_cn", title).or().eq("title_en", title))
                .between("year", year - 1, year + 1).last("LIMIT 30")).stream()
                .filter(movie -> movie.getYear() != null && Math.abs(movie.getYear() - year) <= 1
                        && GyingMetadataMatcher.typeCompatible(movie.getCategory(), typeCode)
                        && (MovieTitleMatcher.normalizedEquals(movie.getTitleCn(), title)
                            || MovieTitleMatcher.normalizedEquals(movie.getTitleEn(), title)))
                .toList();
        if (candidates.isEmpty()) return null;
        Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + typeCode + "/" + mid);
        var source = sourceMetadata(typeCode, snapshot);
        if (!MovieTitleMatcher.normalizedEquals(title, source.title()) || !year.equals(source.year())
                || (hasText(stringValue(snapshot.get("mid"))) && !mid.equals(stringValue(snapshot.get("mid"))))) {
            throw new IllegalStateException("Near-year source evidence requires review");
        }
        List<CatalogMatch> scored = candidates.stream()
                .map(movie -> new CatalogMatch(movie, GyingMetadataMatcher.score(movie, source)))
                .sorted((left, right) -> Integer.compare(right.evidence().score(), left.evidence().score())).toList();
        CatalogMatch best = scored.get(0);
        if (!best.evidence().autoMatch()
                || !(best.evidence().reasons().contains("DIRECTOR") || best.evidence().reasons().contains("ACTOR"))
                || (scored.size() > 1 && best.evidence().score() - scored.get(1).evidence().score() < 10)) {
            throw new IllegalStateException("Near-year canonical match requires review");
        }
        return best;
    }

    private Map<String, Object> catalogFailure(String typeCode, Map<String, Object> candidate, String stage, Exception error) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("typeCode", typeCode);
        item.put("mid", trim(stringValue(candidate.get("mid")), 100));
        item.put("title", trim(stringValue(candidate.get("title")), 255));
        if (integerValue(candidate.get("year")) != null) item.put("year", integerValue(candidate.get("year")));
        if (integerValue(candidate.get("season")) != null) item.put("season", integerValue(candidate.get("season")));
        item.put("stage", stage);
        // Exception messages can include authenticated upstream URLs. Persist only a bounded category.
        item.put("errorCategory", error.getClass().getSimpleName());
        return item;
    }

    public Map<String, Object> syncMovieP2pResources(String movieId) {
        MovieMetadata movie = movieService.getById(movieId);
        if (movie == null || movie.getDeletedAt() != null || "DELETED".equals(movie.getStatus())) {
            throw new IllegalArgumentException("Active movie required");
        }
        MovieSourceIdentity identity = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                .eq("movie_id", movieId).eq("source", "GYING").in("match_status", List.of("AUTO", "CONFIRMED"))
                .orderByDesc("confidence").last("LIMIT 1"), false);
        if (identity == null || identity.getSourceType() == null || !Set.of("mv", "tv", "ac").contains(identity.getSourceType())
                || identity.getExternalId() == null || !identity.getExternalId().matches("[A-Za-z0-9]+")) {
            throw new IllegalStateException("Verified GYING movie identity required");
        }
        int count = syncGyingDirectResources(movieId, identity.getSourceType(), identity.getExternalId());
        return Map.of("movieId", movieId, "directResourceLinks", count,
                "status", count == 0 ? "NO_ELIGIBLE_SUBTITLED_P2P" : "ARCHIVE_QUEUED");
    }

    public record P2pCollection(String movieId, Long identityId, String typeCode, String mid,
            int saved, List<ResourceLink> selected) {
        public P2pCollection { selected = List.copyOf(selected); }
    }

    /** Exact verified identity only: no metadata ingestion, identity search, provider enqueue, or publishing. */
    public P2pCollection collectMovieP2pResources(String movieId, Long identityId) {
        MovieMetadata movie = movieService.getById(movieId);
        if (movie == null || movie.getDeletedAt() != null || !"ACTIVE".equals(movie.getStatus())) throw new IllegalArgumentException("Active movie required");
        MovieSourceIdentity identity = identityId == null ? null : sourceIdentityService.getById(identityId);
        if (identity == null || !Objects.equals(movieId, identity.getMovieId()) || !"GYING".equals(identity.getSource())
                || !Set.of("AUTO", "CONFIRMED").contains(identity.getMatchStatus()) || !Set.of("mv", "tv", "ac").contains(identity.getSourceType())
                || identity.getExternalId() == null || !identity.getExternalId().matches("[A-Za-z0-9]{1,100}")) {
            throw new IllegalArgumentException("Verified exact GYING identity required");
        }
        P2pCollection collected = collectGyingDirectResources(movieId, identity.getSourceType(), identity.getExternalId(), true, identityId);
        return new P2pCollection(movieId, identityId, collected.typeCode(), collected.mid(), collected.saved(), collected.selected());
    }

    private int syncGyingDirectResources(String movieId, String typeCode, String mid) {
        return syncGyingDirectResources(movieId, typeCode, mid, false);
    }

    private int syncGyingDirectResources(String movieId, String typeCode, String mid, boolean requireValidResponse) {
        P2pCollection collected = collectGyingDirectResources(movieId, typeCode, mid, false, null, requireValidResponse);
        if (p2pArchiveTaskService != null && !collected.selected().isEmpty()) {
            p2pArchiveTaskService.enqueue(movieId, typeCode, mid, collected.selected());
        }
        return collected.saved();
    }

    private P2pCollection collectGyingDirectResources(String movieId, String typeCode, String mid, boolean ownedOnly, Long identityId) {
        return collectGyingDirectResources(movieId, typeCode, mid, ownedOnly, identityId, ownedOnly);
    }

    private P2pCollection collectGyingDirectResources(String movieId, String typeCode, String mid, boolean ownedOnly, Long identityId,
            boolean requireValidResponse) {
        Map<String, Object> payload = gyingSourceClient.get("/resources/" + typeCode + "/" + mid);
        if (requireValidResponse && (!(payload.get("resources") instanceof List<?>)
                || (hasText(stringValue(payload.get("mid"))) && !mid.equals(stringValue(payload.get("mid"))))
                || (hasText(stringValue(payload.get("typeCode"))) && !typeCode.equals(stringValue(payload.get("typeCode")))))) {
            throw new IllegalStateException("Invalid GYING resource response");
        }
        if (ownedOnly) {
            MovieSourceIdentity current = sourceIdentityService.getById(identityId);
            if (current == null || !Objects.equals(movieId, current.getMovieId()) || !"GYING".equals(current.getSource())
                    || !Set.of("AUTO", "CONFIRMED").contains(current.getMatchStatus()) || !Objects.equals(typeCode, current.getSourceType())
                    || !Objects.equals(mid, current.getExternalId())) throw new IllegalArgumentException("GYING identity changed during collection");
        }
        int saved = 0;
        List<ResourceLink> selected = new ArrayList<>();
        Set<String> archiveTorrentRefs = new LinkedHashSet<>();
        Set<String> archiveChineseVersions = new LinkedHashSet<>();
        List<Map<String, Object>> resources = mapList(payload.get("resources"));
        for (Map<String, Object> item : resources) {
            if ("TORRENT".equalsIgnoreCase(stringValue(item.get("type")))
                    && "P2P".equalsIgnoreCase(firstText(stringValue(item.get("provider")), "P2P"))
                    && "中文字幕（来源标注）".equals(stringValue(item.get("subtitle")))) {
                archiveChineseVersions.add(firstText(stringValue(item.get("source_ref")), stringValue(item.get("source_id")))
                        + ":" + firstText(stringValue(item.get("quality")), stringValue(item.get("resolution"))));
            }
        }
        for (Map<String, Object> item : resources) {
            String url = firstText(
                    stringValue(item.get("url")),
                    stringValue(item.get("magnet")),
                    stringValue(item.get("magnet_url")),
                    stringValue(item.get("torrent")),
                    stringValue(item.get("torrent_url")),
                    stringValue(item.get("download_url")));
            String rawTitle = firstText(
                    stringValue(item.get("title")),
                    stringValue(item.get("name")),
                    stringValue(item.get("filename")),
                    stringValue(item.get("file_name")),
                    stringValue(item.get("display_name")));
            String type = firstText(stringValue(item.get("type")), "").toUpperCase(Locale.ROOT);
            if (!hasText(type) && hasText(url)) {
                type = url.toLowerCase(Locale.ROOT).startsWith("magnet:") ? "MAGNET"
                        : url.toLowerCase(Locale.ROOT).contains(".torrent") ? "TORRENT" : "";
            }
            String provider = firstText(stringValue(item.get("provider")), "P2P").toUpperCase(Locale.ROOT);
            if (!hasText(url) || !("MAGNET".equals(type) || "TORRENT".equals(type))
                    || !"P2P".equals(provider)) {
                continue;
            }
            String sourceRef = trim(firstText(stringValue(item.get("source_ref")),
                    stringValue(item.get("source_id")), ""), 100);
            if (GyingTorrentLinks.isAccountDownload(url)) {
                // Compatibility with older source services: never persist an account-only URL.
                if ("TORRENT".equals(type) && hasText(sourceRef) && sourceRef.matches("[A-Za-z0-9]+")) archiveTorrentRefs.add(sourceRef);
                continue;
            }
            if ("MAGNET".equals(type) && Boolean.TRUE.equals(item.get("archive_torrent"))) {
                archiveTorrentRefs.add(sourceRef);
            }
            String urlHash = ResourceHubHashUtils.sha256(url);
            ResourceLink link = permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                    .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                    .eq("movie_id", movieId)
                    .eq(ownedOnly, "source", "GYING").eq(ownedOnly, "provider", "P2P").eq(ownedOnly, "auto_collected", true)
                    .and(query -> query.eq("url_hash", urlHash).or().eq("url", url))
                    .isNull("deleted_at")
                    .last("LIMIT 1"), false));
            if (link == null && "TORRENT".equals(type) && hasText(sourceRef)) {
                // Public torrent mirrors can rotate: reuse the stable BT identity.
                link = permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                        .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                        .eq("movie_id", movieId).eq("source", "GYING").eq("source_ref", sourceRef)
                        .eq("type", "TORRENT").eq("provider", "P2P").eq(ownedOnly, "auto_collected", true).isNull("deleted_at")
                        .orderByDesc("updated_at").last("LIMIT 1"), false));
            }
            String collectionSlot = stringValue(item.get("collection_slot"));
            if (link == null && collectionSlot != null && Set.of("1080P", "4K").contains(collectionSlot)) {
                // A new release replaces this resolution slot instead of growing the catalog forever.
                link = permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                        .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                        .eq("movie_id", movieId).eq("source", "GYING").eq("auto_collected", true)
                        .eq("type", type).eq("provider", "P2P").eq("quality", collectionSlot)
                        .isNull("deleted_at").orderByDesc("updated_at").last("LIMIT 1"), false));
            }
            if (ownedOnly && link != null && (!"GYING".equals(link.getSource()) || !"P2P".equals(link.getProvider()) || !Boolean.TRUE.equals(link.getAutoCollected()))) {
                link = null;
            }
            LocalDateTime now = LocalDateTime.now();
            if (link == null) {
                link = new ResourceLink();
                link.setMovieId(movieId);
                link.setCreatedAt(now);
            }
            MovieMetadata movie = movieService.getById(movieId);
            String movieTitle = movie == null ? movieId : firstText(movie.getTitleCn(), movie.getTitleEn(), movieId);
            String quality = firstText(
                    stringValue(item.get("quality")),
                    stringValue(item.get("resolution")),
                    extractQuality(rawTitle));
            String displayTitle = rawTitle;
            if (!hasText(displayTitle) || displayTitle.equalsIgnoreCase("Magnet Link")
                    || displayTitle.equalsIgnoreCase("Torrent File")
                    || displayTitle.toUpperCase(Locale.ROOT).startsWith("GYING BT ")) {
                String label = "MAGNET".equals(type) ? "磁力资源" : "种子资源";
                displayTitle = "《" + movieTitle + "》" + label;
            }
            if (hasText(quality) && !displayTitle.contains(quality)) {
                displayTitle = displayTitle + " [" + quality + "]";
            }
            if (hasText(sourceRef) && (displayTitle.equals("《" + movieTitle + "》磁力资源")
                    || displayTitle.equals("《" + movieTitle + "》种子资源"))) {
                displayTitle = displayTitle + " #" + sourceRef;
            }
            link.setName(trim(displayTitle, 255));
            link.setQuality(trim(quality, 50));
            String subtitle = "MAGNET".equals(type) && hasText(sourceRef)
                    && archiveChineseVersions.contains(sourceRef + ":" + quality)
                    ? "中文字幕（来源标注）" : stringValue(item.get("subtitle"));
            link.setSubtitle(trim(subtitle, 50));
            link.setType(type);
            link.setProvider("P2P");
            link.setUrl(url);
            link.setUrlHash(urlHash);
            link.setCode(firstText(stringValue(item.get("code")), null));
            link.setAuditStatus(1);
            link.setStatus("ACTIVE");
            link.setLinkStatus("NORMAL");
            link.setReportCount(0);
            link.setSource("GYING");
            link.setSourceRef(sourceRef);
            link.setSourceUrl(firstText(stringValue(item.get("source_url")),
                    "https://www.xn--wcv59z.com/" + typeCode + "/" + mid));
            link.setAutoCollected(true);
            link.setValidatedAt(now);
            link.setLastCheckError(null);
            link.setUpdatedAt(now);
            link.setDeletedAt(null);
            if (!(link.getId() == null ? resourceLinkService.save(link) : resourceLinkService.updateById(link))) {
                throw new IllegalStateException("GYING P2P resource was not persisted");
            }
            saved++;
            selected.add(link);
        }
        if (!selected.isEmpty()) {
            List<ResourceLink> torrentDescriptors = selected.stream()
                    .filter(link -> "MAGNET".equals(link.getType()) && archiveTorrentRefs.contains(link.getSourceRef()))
                    .filter(link -> selected.stream().noneMatch(other -> "TORRENT".equals(other.getType())
                            && Objects.equals(other.getSourceRef(), link.getSourceRef())))
                    .map(P2pArchiveTaskService::torrentDescriptor).toList();
            selected.addAll(torrentDescriptors);
        }
        return new P2pCollection(movieId, null, typeCode, mid, saved, selected);
    }

    private boolean hasActiveDiskResource(String movieId) {
        return resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("type", "DISK")
                .eq("status", "ACTIVE")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status")
                        .or().notIn("link_status", List.of("INVALID", "SUSPECTED_INVALID")))) > 0;
    }

    public List<Map<String, Object>> catalogCandidates(String typeCode, String sort, int page, int limit) {
        String safeType = normalizeTypeCode(typeCode);
        String safeSort = Set.of("score", "time", "hits", "cscore").contains(sort) ? sort : "score";
        int safePage = Math.min(Math.max(page, 1), MAX_CATALOG_PAGES);
        int safeLimit = Math.min(Math.max(limit, 1), 60);
        List<Map<String, Object>> items = fetchCatalogCandidates(
                safeType, safeSort, safePage, safeLimit);
        items.forEach(this::enrichCandidate);
        return items;
    }

    private List<Map<String, Object>> fetchCatalogCandidates(
            String typeCode, String sort, int page, int limit) {
        return mapList(gyingSourceClient.get(
                "/catalog?typeCode=" + typeCode + "&sort=" + sort
                        + "&page=" + page + "&limit=" + limit).get("items"));
    }

    public Map<String, Object> ensureCatalogPage(String typeCode, String sort, int page, int limit) {
        List<Map<String, Object>> candidates = catalogCandidates(typeCode, sort, page, limit);
        return ensureMovieResources(candidates);
    }

    public Map<String, Object> ensureMovieResources(List<Map<String, Object>> requestedCandidates) {
        if (requestedCandidates == null || requestedCandidates.isEmpty()) {
            throw new IllegalArgumentException("At least one GYING movie is required");
        }
        List<Map<String, Object>> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> candidate : requestedCandidates) {
            if (candidate == null) {
                continue;
            }
            String typeCode = normalizeTypeCode(stringValue(candidate.get("typeCode")));
            String mid = required(stringValue(candidate.get("mid")), "GYING movie id");
            if (seen.add(siteKey(typeCode, mid))) {
                candidates.add(Map.of("typeCode", typeCode, "mid", mid));
            }
            if (candidates.size() >= 60) {
                break;
            }
        }
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("At least one valid GYING movie is required");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        int succeeded = 0;
        int partial = 0;
        int failed = 0;
        for (Map<String, Object> candidate : candidates) {
            try {
                items.add(ensureMovieResource(
                        stringValue(candidate.get("typeCode")),
                        stringValue(candidate.get("mid"))));
                String status = stringValue(items.get(items.size() - 1).get("status"));
                if ("FAILED".equals(status)) failed++;
                else if (Set.of("PARTIAL", "CHECK_REQUIRED", "NO_TRANSFERABLE_RESOURCE").contains(status)) partial++;
                else succeeded++;
            } catch (Exception error) {
                Map<String, Object> failedItem = new LinkedHashMap<>(candidate);
                failedItem.put("status", "FAILED");
                failedItem.put("error", safeText(error.getMessage()));
                items.add(failedItem);
                failed++;
            }
        }
        return Map.of("checked", candidates.size(), "succeeded", succeeded, "partial", partial,
                "failed", failed, "items", items);
    }

    public Map<String, Object> ensureRemainingSeasons(String movieId, int maxPages) {
        MovieMetadata movie = movieService.getById(required(movieId, "local movie id"));
        if (movie == null || movie.getDeletedAt() != null || "DELETED".equalsIgnoreCase(movie.getStatus())) {
            throw new IllegalArgumentException("Movie not found: " + movieId);
        }
        if ("mv".equals(movie.getCategory()) || "movie".equals(movie.getTmdbType())) {
            return new MovieCollectionCompletion(tmdbClient, posterStorageService, movieService, sourceIdentityService)
                    .complete(movie, () -> loadGyingSeries(movie, maxPages));
        }
        return seasonMetadataCompletion.complete(movie, existingSeasons -> loadGyingSeries(movie, maxPages));
    }

    private List<MovieMetadata> loadGyingSeries(MovieMetadata movie, int maxPages) {
        MovieSourceIdentity identity = findGyingIdentity(movie.getId());
        if (identity == null) identity = discoverGyingIdentity(movie, maxPages);
        if (identity == null) throw new IllegalStateException("No exact GYING series match found");
        MovieMetadata anchor = ingestMovieMetadata(identity.getSourceType(), identity.getExternalId(), false).movie();
        List<Map<String, Object>> members = mapList(gyingSourceClient.get(
                "/series?typeCode=" + identity.getSourceType() + "&mid=" + identity.getExternalId()
                        + "&maxPages=" + Math.min(Math.max(maxPages, 1), 50)).get("items"));
        List<MovieMetadata> imported = new ArrayList<>();
        imported.add(anchor);
        Set<String> seen = new LinkedHashSet<>(); seen.add(identity.getSourceType() + "/" + identity.getExternalId());
        for (Map<String, Object> item : members) {
            String type = firstText(stringValue(item.get("typeCode")), identity.getSourceType());
            String mid = stringValue(item.get("mid"));
            if (!hasText(mid) || !seen.add(type + "/" + mid)) continue;
            if (!type.equals(identity.getSourceType())) continue;
            String family = stringValue(item.get("seriesName"));
            if (!hasText(family) || !MovieTitleMatcher.normalizedEquals(family, anchor.getSeriesName())) continue;
            try {
                // Refresh existing seasons too: bind both source IDs and replace series-wide artwork.
                imported.add(ingestMovieMetadata(type, mid, false).movie());
            } catch (Exception ignored) {
                // Successful imports remain; missing metadata can fall back to TMDB.
            }
        }
        return imported;
    }

    public Map<String, Object> syncMovieMetadata(String movieId) {
        MovieMetadata movie = movieService.getById(required(movieId, "local movie id"));
        if (movie == null || movie.getDeletedAt() != null || "DELETED".equals(movie.getStatus()))
            throw new IllegalArgumentException("Movie not found");
        MovieSourceIdentity identity = findGyingIdentity(movieId);
        if (identity == null) identity = discoverGyingIdentity(movie, 0);
        if (identity == null) return Map.of("status", "SKIPPED", "reason", "未找到唯一可信的 GYING 对应影片，保留原元数据");
        GyingMovieMetadata ingested = ingestMovieMetadata(identity.getSourceType(), identity.getExternalId(), false);
        Map<String,Object> result = movieMetadataResult(ingested);
        result.put("status", "UPDATED");
        return result;
    }

    private List<Map<String, Object>> panSouCandidates(MovieMetadata movie, int limit) {
        Map<String, Map<String, Object>> ranked = new LinkedHashMap<>();
        for (String keyword : panSouKeywords(movie)) {
            if (ranked.size() >= limit) {
                break;
            }
            List<DiscoveredResource> found = new ArrayList<>();
            if (DriveTransferPolicy.allowed(movie, "QUARK") && resourceHubProperties.isDriveShareCollectionEnabled("QUARK")) {
                found.addAll(panSouClient.searchQuark(keyword, limit));
            }
            if (resourceHubProperties.isDriveShareCollectionEnabled("XUNLEI")) {
                found.addAll(panSouClient.searchClouds(keyword, Set.of("XUNLEI"), limit));
            }
            if (resourceHubProperties.isDriveShareCollectionEnabled("BAIDU")) {
                found.addAll(panSouClient.searchClouds(keyword, Set.of("BAIDU"), limit));
            }
            for (DiscoveredResource resource : found) {
                if (resource == null || !hasText(resource.getUrl()) || !DriveTransferPolicy.allowed(movie, resource.getProvider())) {
                    continue;
                }
                if (!ResourceTitleMatcher.isRelevant(movie, resource.getTitle(), keyword)) {
                    continue;
                }
                String key = normalizedUrl(resource.getUrl());
                if (!hasText(key) || ranked.containsKey(key)) {
                    continue;
                }
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("url", resource.getUrl());
                candidate.put("title", firstText(resource.getTitle(), movie.getTitleCn(), movie.getTitleEn()));
                candidate.put("provider", firstText(resource.getProvider(), "QUARK").toUpperCase(Locale.ROOT));
                candidate.put("code", firstText(resource.getCode(), ""));
                candidate.put("source", "PANSOU");
                candidate.put("source_id", firstText(resource.getSourceRef(), ""));
                candidate.put("keyword", keyword);
                ranked.put(key, candidate);
            }
        }
        return ranked.values().stream()
                .sorted((left, right) -> qualityScore(stringValue(right.get("title")))
                        - qualityScore(stringValue(left.get("title"))))
                .limit(limit)
                .toList();
    }

    private List<String> panSouKeywords(MovieMetadata movie) {
        Set<String> keywords = new LinkedHashSet<>();
        String titleCn = stringValue(movie.getTitleCn());
        String titleEn = stringValue(movie.getTitleEn());
        Integer season = movie.getSeason();
        if (season != null && season > 0) {
            if (hasText(titleCn)) {
                keywords.addAll(SeasonSearchUtils.searchVariants(
                        titleCn, SeasonSearchUtils.seasonQualifiedTitle(titleCn, season)));
            }
            if (hasText(titleEn) && !titleEn.equalsIgnoreCase(titleCn)) {
                String baseEn = SeasonSearchUtils.baseTitle(titleEn);
                keywords.add(baseEn + " Season " + season);
                keywords.add(baseEn + " S" + String.format("%02d", season));
            }
        } else {
            if (hasText(titleCn)) {
                keywords.add(titleCn);
            }
            if (hasText(titleEn) && !titleEn.equalsIgnoreCase(titleCn)) {
                keywords.add(titleEn);
            }
        }
        if (hasText(movie.getSeriesName())) {
            keywords.add(movie.getSeriesName());
        }
        return keywords.stream()
                .filter(this::hasText)
                .map(String::trim)
                .limit(MAX_PANSOU_SEARCH_KEYWORDS)
                .toList();
    }

    public Map<String, Object> repairMoviePoster(String movieId) {
        MovieMetadata movie = movieService.getById(required(movieId, "local movie id"));
        if (movie == null || "DELETED".equalsIgnoreCase(movie.getStatus())) {
            throw new IllegalArgumentException("Movie not found: " + movieId);
        }
        // GYING artwork is per installment and takes precedence even for TMDB-origin rows.
        try {
            MovieSourceIdentity identity = findGyingIdentity(movie.getId());
            if (identity == null) identity = discoverGyingIdentity(movie, 0);
            if (identity != null) {
                saveLocalTmdbIdentity(movie);
                Map<String,Object> result = gyingSourceClient.post("/poster", Map.of(
                        "typeCode", identity.getSourceType(), "mid", identity.getExternalId(), "targetMovieId", movie.getId()));
                if ("UPDATED".equalsIgnoreCase(stringValue(result.get("status")))
                        && hasText(stringValue(result.get("posterUrl")))) return result;
            }
        } catch (Exception unavailable) {
            // A GYING outage must not prevent any item in a batch from falling back to TMDB.
        }
        if (movie.getTmdbId() != null && Set.of("movie", "tv").contains(firstText(movie.getTmdbType(), ""))) {
            try {
                String poster = storeMovieTmdbPoster(movie, movie.getTmdbType(), movie.getTmdbId());
                if (hasText(poster)) {
                    movie.setPosterUrl(poster); movie.setUpdatedAt(LocalDateTime.now());
                    movieService.updateById(movie); saveLocalTmdbIdentity(movie);
                    return Map.of("movieId", movie.getId(), "source", "TMDB", "posterUrl", poster, "status", "UPDATED");
                }
            } catch (Exception unavailable) { /* Try exact title lookup below. */ }
        }
        Map<String,Object> searched = repairPosterViaTmdbSearch(movie);
        return searched != null ? searched : Map.of("movieId", movie.getId(), "status", "SKIPPED",
                "reason", "GYING/TMDB 暂无可信的本季海报，保留原图");
    }

    private String storeMovieTmdbPoster(MovieMetadata movie, String type, Long id) {
        if ("tv".equals(type)) {
            int number = movie.getSeason() == null ? 1 : movie.getSeason();
            JsonNode season = tmdbClient.fetchSeasonDetails(id, number);
            if (season == null || season.path("season_number").asInt(-1) != number) return null;
            return posterStorageService.storeTmdbSeasonPoster(id, number, season.path("poster_path").asText(null));
        }
        JsonNode details = tmdbClient.fetchDetails(type, id);
        if (details == null || details.path("id").asLong() != id) return null;
        return posterStorageService.storeTmdbPoster(type, id, details.path("poster_path").asText(null));
    }

    /**
     * Poster fallback that searches TMDB by title when the local row has no TMDB
     * identity yet, so a GYING outage no longer blocks poster repair.
     */
    private Map<String, Object> repairPosterViaTmdbSearch(MovieMetadata movie) {
        String keyword = firstText(movie.getTitleCn(), movie.getTitleEn());
        if (!hasText(keyword)) {
            return null;
        }
        List<TmdbListItem> items;
        try {
            items = tmdbClient.searchMulti(keyword, 5);
        } catch (Exception ignored) {
            return null;
        }
        if (items == null) {
            return null;
        }
        List<TmdbListItem> matched = items.stream()
                .filter(item -> matchesTmdbSearchResult(movie, item))
                .sorted(Comparator.comparingInt((TmdbListItem item) -> tmdbSearchMatchScore(movie, item)).reversed())
                .toList();
        if (matched.size() > 1 && tmdbSearchMatchScore(movie, matched.get(0))
                == tmdbSearchMatchScore(movie, matched.get(1))) return null;
        for (TmdbListItem item : matched) {
            try {
                String posterObject = storeMovieTmdbPoster(movie, item.getMediaType(), item.getTmdbId());
                if (!hasText(posterObject)) {
                    continue;
                }
                String mediaType = item.getMediaType().trim().toLowerCase(Locale.ROOT);
                if (movie.getTmdbId() != null && (!movie.getTmdbId().equals(item.getTmdbId())
                        || !mediaType.equals(movie.getTmdbType()))) continue;
                movie.setTmdbId(item.getTmdbId());
                movie.setTmdbType(mediaType);
                movie.setPosterUrl(posterObject);
                movie.setUpdatedAt(LocalDateTime.now());
                movieService.updateById(movie);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("movieId", movie.getId());
                saveLocalTmdbIdentity(movie);
                result.put("source", "TMDB_SEARCH");
                result.put("tmdbId", item.getTmdbId());
                result.put("tmdbType", mediaType);
                result.put("posterUrl", posterObject);
                result.put("status", "UPDATED");
                return result;
            } catch (Exception ignored) {
                // Try the next TMDB search candidate.
            }
        }
        return null;
    }

    private boolean matchesTmdbSearchResult(MovieMetadata movie, TmdbListItem item) {
        return tmdbSearchMatchScore(movie, item) > 0;
    }

    private int tmdbSearchMatchScore(MovieMetadata movie, TmdbListItem item) {
        if (item == null || item.getTmdbId() == null || !hasText(item.getMediaType())) {
            return 0;
        }
        String category = firstText(movie.getCategory(), "").toLowerCase(Locale.ROOT);
        boolean typeCompatible = "tv".equalsIgnoreCase(item.getMediaType())
                ? Set.of("tv", "ac").contains(category)
                : Set.of("mv", "ac").contains(category);
        if (!typeCompatible) {
            return 0;
        }

        List<String> expected = titleVariants(movie.getTitleCn(), movie.getTitleEn());
        List<String> candidates = titleVariants(item.getTitle(), item.getOriginalTitle());
        int score = 0;
        for (String left : expected) {
            for (String right : candidates) {
                if (MovieTitleMatcher.normalizedEquals(left, right)) {
                    score = Math.max(score, 100);
                }
            }
        }
        if (score == 0) {
            return 0;
        }

        Integer movieYear = movie.getYear();
        Integer itemYear = parseReleaseYear(item.getReleaseDate());
        if (movieYear != null && itemYear != null) {
            if (movieYear.equals(itemYear)) {
                score += 30;
            } else if ("mv".equals(category)) {
                return 0;
            } else {
                score -= 10;
            }
        }
        if (item.getPopularity() != null) {
            score += Math.min((int) Math.round(item.getPopularity() / 20.0), 15);
        }
        return Math.max(score, 0);
    }

    private Integer parseReleaseYear(String value) {
        if (!hasText(value) || value.length() < 4) {
            return null;
        }
        Matcher matcher = RELEASE_YEAR_PATTERN.matcher(value);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.valueOf(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static List<String> titleVariants(String... values) {
        List<String> variants = new ArrayList<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String trimmed = value.trim();
            variants.add(trimmed);
            variants.add(SeasonSearchUtils.baseTitle(trimmed));
        }
        return variants;
    }

    public Map<String, Object> repairMissingPosters(int limit) {
        return repairMissingPosters(limit, null, false);
    }

    public Map<String, Object> repairMissingPosters(int limit, List<String> movieIds, boolean refreshExisting) {
        if (movieIds != null && (movieIds.isEmpty() || movieIds.size() > 100
                || movieIds.stream().anyMatch(id -> id == null || id.isBlank())))
            throw new IllegalArgumentException("请选择 1–100 部有效影片");
        if (refreshExisting && movieIds == null) throw new IllegalArgumentException("刷新已有海报必须选择影片");
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        QueryWrapper<MovieMetadata> query = new QueryWrapper<MovieMetadata>()
                .ne("status", "DELETED").isNull("deleted_at");
        if (movieIds != null) query.in("id", movieIds);
        if (!refreshExisting) query.and(filter -> filter.isNull("poster_url").or().eq("poster_url", ""));
        List<MovieMetadata> movies = movieService.list(query.orderByDesc("updated_at")
                .last("LIMIT " + (movieIds == null ? safeLimit : movieIds.size())));
        List<Map<String, Object>> items = new ArrayList<>();
        int repaired = 0;
        int skipped = 0;
        int failed = 0;
        for (MovieMetadata movie : movies) {
            try {
                Map<String, Object> result = repairMoviePoster(movie.getId());
                items.add(result);
                String status = stringValue(result.get("status"));
                if ("UPDATED".equals(status)) repaired++;
                else if ("SKIPPED".equals(status)) {
                    skipped++;
                } else failed++;
            } catch (Exception error) {
                if (isUpstreamUnavailable(error)) {
                    skipped++;
                    items.add(skippedForUnavailableSource(movie.getId(), GYING_UNAVAILABLE_REASON));
                    continue;
                }
                failed++;
                items.add(Map.of("movieId", movie.getId(), "status", "FAILED", "error", safeText(error.getMessage())));
            }
        }
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("checked", movies.size());
        batch.put("repaired", repaired);
        batch.put("skipped", skipped);
        batch.put("failed", failed);
        if (repaired == 0 && failed == 0 && skipped > 0) {
            batch.put("status", "SKIPPED");
            batch.put("reason", GYING_UNAVAILABLE_REASON);
        }
        batch.put("items", items);
        return batch;
    }
    public List<Map<String, Object>> trailerCandidates(int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        List<Map<String, Object>> recent = mapList(
                gyingSourceClient.get("/recent?limit=100").get("items"));
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> siteKeys = new LinkedHashSet<>();
        for (Map<String, Object> item : recent) {
            MovieMetadata movie = resolveLocalMovie(
                    stringValue(item.get("typeCode")),
                    stringValue(item.get("mid")),
                    stringValue(item.get("title")),
                    integerValue(item.get("year")));
            if (movie == null || !"TRAILER".equalsIgnoreCase(movie.getResourceStatus())) {
                continue;
            }
            enrichCandidate(item, movie);
            items.add(item);
            siteKeys.add(siteKey(stringValue(item.get("typeCode")), stringValue(item.get("mid"))));
            if (items.size() >= safeLimit) {
                return items;
            }
        }

        List<MovieMetadata> movies = movieService.list(new QueryWrapper<MovieMetadata>()
                .eq("resource_status", "TRAILER")
                .ne("status", "DELETED")
                .notLikeRight("id", "tmdb_")
                .orderByDesc("updated_at")
                .last("LIMIT " + safeLimit));
        for (MovieMetadata movie : movies) {
            if (!TYPE_CODES.contains(movie.getCategory())) {
                continue;
            }
            String key = siteKey(movie.getCategory(), movie.getId());
            if (siteKeys.contains(key)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("typeCode", movie.getCategory());
            item.put("mid", movie.getId());
            item.put("title", firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getId()));
            item.put("year", movie.getYear());
            enrichCandidate(item, movie);
            items.add(item);
            if (items.size() >= safeLimit) {
                break;
            }
        }
        return items;
    }

    public Map<String, Object> ensureMovieMetadataByIds(List<Map<String, String>> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("At least one GYING movie id is required");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int succeeded = 0;
        int failed = 0;
        for (Map<String, String> request : requests) {
            String typeCode = normalizeTypeCode(stringValue(request == null ? null : request.get("typeCode")));
            String mid = required(stringValue(request == null ? null : request.get("mid")), "GYING movie id");
            String key = siteKey(typeCode, mid);
            if (!seen.add(key)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("typeCode", typeCode);
            item.put("mid", mid);
            try {
                item.putAll(ensureMovieMetadata(typeCode, mid));
                succeeded++;
            } catch (Exception error) {
                item.put("status", "FAILED");
                item.put("error", safeText(error.getMessage()));
                failed++;
            }
            items.add(item);
        }
        return Map.of("requested", seen.size(), "succeeded", succeeded, "failed", failed, "items", items);
    }

    public Map<String, Object> ensureMovieMetadata(String typeCode, String mid) {
        GyingMovieMetadata ingested = ingestMovieMetadata(typeCode, mid, false);
        Map<String, Object> result = movieMetadataResult(ingested);
        result.put("status", "METADATA_READY");
        return result;
    }

    /** Strict weekly chart input; never substitute all-time catalog or another chart. */
    public List<Map<String, Object>> weeklyPopularCandidates(String typeCode, int limit) {
        String type = normalizeTypeCode(typeCode);
        return mapList(gyingSourceClient.get("/weekly-popular?typeCode=" + type
                + "&limit=" + Math.min(Math.max(limit, 1), 20)).get("items"));
    }

    /** Reuse one existing share; do not fill every provider and consume duplicate cloud storage. */
    public Map<String, Object> ensureWeeklyMovieResource(String typeCode, String mid) {
        return ensurePrimaryMovieResource(typeCode, mid, true);
    }

    /** Both manual entry points complete each video provider and collect P2P metadata. */
    public Map<String, Object> ensureMovieResource(String typeCode, String mid) {
        GyingMovieMetadata ingested = ingestMovieMetadata(typeCode, mid, false);
        Map<String, Object> result = movieMetadataResult(ingested);
        List<String> errors = new ArrayList<>();
        try {
            int saved = syncGyingDirectResources(ingested.movie().getId(), ingested.typeCode(), ingested.mid());
            result.put("directResourceLinks", saved);
            result.put("p2pStatus", saved == 0 ? "NO_RESOURCE" : "SYNCED");
        } catch (Exception error) {
            result.put("directResourceLinks", 0);
            result.put("p2pStatus", "FAILED");
            errors.add("P2P: " + safeText(error.getMessage()));
        }
        List<Map<String, Object>> providerResults = new ArrayList<>();
        for (String provider : List.of("QUARK", "XUNLEI", "BAIDU")) {
            try {
                providerResults.add(ensureVideoProvider(ingested, provider));
            } catch (ShareCheckUnavailableException error) {
                providerResults.add(new LinkedHashMap<>(Map.of("provider", provider, "status", "CHECK_REQUIRED",
                        "unclear", 1, "error", safeText(error.getMessage()))));
            } catch (Exception error) {
                providerResults.add(new LinkedHashMap<>(Map.of("provider", provider, "status", "FAILED",
                        "failed", 1, "error", safeText(error.getMessage()))));
            }
        }
        int published = 0;
        int repaired = 0;
        int reshared = 0;
        int retransferred = 0;
        int skipped = 0;
        int providerFailures = 0;
        int unclear = 0;
        int missing = 0;
        boolean available = false;
        for (Map<String, Object> item : providerResults) {
            String status = stringValue(item.get("status"));
            int valid = countValue(item, "valid");
            int itemRepaired = countValue(item, "repaired");
            if ("PUBLISHED".equals(status) || valid > 0 || itemRepaired > 0) available = true;
            if ("PUBLISHED".equals(status)) published++;
            if ("NO_CANDIDATE".equals(status)) missing++;
            skipped += valid;
            repaired += itemRepaired;
            reshared += countValue(item, "reshared");
            retransferred += countValue(item, "retransferred");
            providerFailures += countValue(item, "failed");
            unclear += countValue(item, "unclear");
            if ("FAILED".equals(status)) {
                errors.add(item.get("provider") + ": " + safeText(stringValue(item.get("error"))));
            }
            if (Set.of("PUBLISHED", "REPAIRED").contains(status) && !result.containsKey("resourceId")) {
                for (String field : List.of("resourceId", "sourceId", "transferMode", "sourceCandidateId", "transferErrors")) {
                    if (item.containsKey(field)) result.put(field, item.get(field));
                }
            }
        }
        if (available) markMovieAvailable(ingested.movie());
        int failed = providerFailures + ("FAILED".equals(result.get("p2pStatus")) ? 1 : 0);
        result.put("providerResults", providerResults);
        result.put("providersPublished", published);
        result.put("providersMissing", missing);
        result.put("providerFailures", providerFailures);
        result.put("repaired", repaired + published);
        result.put("reshared", reshared);
        result.put("retransferred", retransferred);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("unclear", unclear);
        result.put("errors", errors);
        result.put("status", failed > 0 ? (available ? "PARTIAL" : "FAILED")
                : unclear > 0 ? "CHECK_REQUIRED"
                : missing > 0 ? (available ? "PARTIAL" : "NO_TRANSFERABLE_RESOURCE")
                : published > 0 || repaired > 0 ? "PUBLISHED" : "ALREADY_PUBLISHED");
        return result;
    }

    private int countValue(Map<String, Object> result, String field) {
        Integer value = integerValue(result.get(field));
        return value == null ? 0 : value;
    }

    private Map<String, Object> ensurePrimaryMovieResource(String typeCode, String mid, boolean weekly) {
        GyingMovieMetadata ingested = ingestMovieMetadata(typeCode, mid, true);
        String safeType = ingested.typeCode();
        String safeMid = ingested.mid();
        Map<String, Object> snapshot = ingested.snapshot();
        MovieMetadata movie = ingested.movie();
        List<Map<String, Object>> allResources = thirdPartyResources(snapshot);
        List<Map<String, Object>> ownResources = mapList(snapshot.get("ownResources"));

        Map<String, Object> result = movieMetadataResult(ingested);

        ownResources = ownResources.stream().filter(item -> DriveTransferPolicy.allowed(movie, resourceProvider(item))).toList();
        if (!ownResources.isEmpty()) {
            ownResources = ownResources.stream().filter(this::isVideoResource)
                    .filter(item -> resourceHubProperties.isDriveVideoEnabled(resourceProvider(item))).toList();
            if (ownResources.isEmpty()) { result.put("status", "DISABLED"); return result; }
            String ownState = ownResourceState(ownResources);
            ResourceLink own = findResourceBySourceIds(movie.getId(),
                    ownResources.stream().map(item -> stringValue(item.get("source_id"))).toList());
            result.put("status", ownState);
            result.put("resourceId", own == null ? null : own.getId());
            result.put("sourceId", stringValue(ownResources.get(0).get("source_id")));
            if ("ALREADY_PUBLISHED".equals(ownState)) {
                markMovieAvailable(movie);
            } else if ("ALREADY_PUBLISHED_NEEDS_REPAIR".equals(ownState)) {
                result.put("repairRequired", true);
                result.put("repairHint", "Use the published-resource health repair action");
            } else {
                result.put("healthCheckRequired", true);
            }
            return result;
        }

        ResourceLink local = findPublishableLocalResource(movie.getId());
        if (local != null && (!DriveTransferPolicy.allowed(movie, local.getProvider())
                || !resourceHubProperties.isDriveVideoEnabled(local.getProvider())
                || !resourceHubProperties.isDriveGyingPublishEnabled(local.getProvider()))) {
            local = null;
            for (var provider : com.gying.movie.config.CloudDriveProvider.values()) {
                if (DriveTransferPolicy.allowed(movie, provider.name()) && resourceHubProperties.isDriveVideoEnabled(provider.name())
                        && resourceHubProperties.isDriveGyingPublishEnabled(provider.name())) {
                    local = findPublishableLocalResource(movie.getId(), provider.name());
                    if (local != null) break;
                }
            }
        }
        if (local == null) {
            List<Map<String, Object>> candidates = selectTransferCandidates(allResources.stream()
                    .filter(item -> DriveTransferPolicy.allowed(movie, resourceProvider(item)))
                    .filter(item -> resourceHubProperties.isDriveVideoEnabled(resourceProvider(item)))
                    .filter(item -> resourceHubProperties.isDriveShareCollectionEnabled(resourceProvider(item)))
                    .filter(item -> resourceHubProperties.isDriveShareTransferEnabled(resourceProvider(item)))
                    .filter(item -> resourceHubProperties.isDriveShareEnabled(resourceProvider(item)))
                    .filter(item -> resourceHubProperties.isDriveGyingPublishEnabled(resourceProvider(item))).toList());
            if (candidates.isEmpty()) {
                if (!DriveTransferPolicy.allowed(movie, "QUARK")) {
                    boolean alternativeEnabled = List.of("BAIDU", "XUNLEI").stream().anyMatch(provider ->
                            resourceHubProperties.isDriveShareCollectionEnabled(provider)
                                    && resourceHubProperties.isDriveShareTransferEnabled(provider)
                                    && resourceHubProperties.isDriveShareEnabled(provider)
                                    && resourceHubProperties.isDriveGyingPublishEnabled(provider));
                    result.put("status", alternativeEnabled ? "NO_TRANSFERABLE_RESOURCE" : "DISABLED");
                    result.put("reason", DriveTransferPolicy.userMessage(movie, "QUARK")
                            + (alternativeEnabled ? "；未找到符合当前工作流的百度或迅雷来源" : "；百度和迅雷当前未开启可执行的完整工作流"));
                    return result;
                }
                if (java.util.Arrays.stream(com.gying.movie.config.CloudDriveProvider.values())
                        .filter(com.gying.movie.config.CloudDriveProvider::isSupported)
                        .anyMatch(provider -> !resourceHubProperties.isDriveShareCollectionEnabled(provider.name())
                                || !resourceHubProperties.isDriveShareTransferEnabled(provider.name())
                                || !resourceHubProperties.isDriveShareEnabled(provider.name())
                                || !resourceHubProperties.isDriveGyingPublishEnabled(provider.name()))) {
                    result.put("status", "DISABLED");
                    return result;
                }
                result.put("status", "NO_TRANSFERABLE_RESOURCE");
                markMovieTrailer(movie);
                return result;
            }
            List<String> transferErrors = new ArrayList<>();
            Map<String, Object> selected = null;
            for (Map<String, Object> candidate : candidates) {
                try {
                    local = transferAndPublishLocally(movie, candidate, weekly);
                    selected = candidate;
                    break;
                } catch (Exception error) {
                    transferErrors.add(firstText(stringValue(candidate.get("source_id")), "unknown")
                            + ": " + safeText(error.getMessage()));
                }
            }
            if (local == null || selected == null) {
                throw new IllegalStateException("All GYING transfer candidates failed: "
                        + String.join("; ", transferErrors));
            }
            result.put("sourceCandidateId", selected.get("source_id"));
            result.put("sourceCandidateUrl", selected.get("url"));
            result.put("transferAttempts", transferErrors.size() + 1);
            result.put("transferErrors", transferErrors);
            result.put("transferMode", true);
        } else {
            result.put("transferMode", false);
        }

        Map<String, Object> published = publishLocalResource(safeType, safeMid, movie, local);
        String publishedSourceId = required(stringValue(published.get("sourceId")), "published GYING source id");
        verifyPublishedUpdate(safeType, safeMid, publishedSourceId, local.getUrl());
        recordVerifiedPublication(local);
        result.put("status", "PUBLISHED");
        result.put("resourceId", local.getId());
        result.put("sourceId", publishedSourceId);
        result.put("site", published.get("site"));
        markMovieAvailable(movie);
        return result;
    }

    private Map<String, Object> ensureVideoProvider(GyingMovieMetadata ingested, String provider) {
        if (!resourceHubProperties.isDriveVideoEnabled(provider) || !resourceHubProperties.isDriveGyingPublishEnabled(provider)) {
            return new LinkedHashMap<>(Map.of("provider", provider, "status", "DISABLED"));
        }
        MovieMetadata movie = ingested.movie();
        if (!DriveTransferPolicy.allowed(movie, provider)) return new LinkedHashMap<>(Map.of(
                "provider", provider, "status", "DISABLED", "reason", DriveTransferPolicy.userMessage(movie, provider)));
        List<Map<String, Object>> own = mapList(ingested.snapshot().get("ownResources")).stream()
                .filter(item -> provider.equals(resourceProvider(item)))
                .filter(this::isVideoResource).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", provider);
        if (!own.isEmpty()) {
            Map<String, Object> checked = checkMoviePublishedResources(ingested.typeCode(), ingested.mid(), own);
            result.putAll(checked);
            if (countValue(checked, "invalid") > 0) {
                Map<String, Object> repair = repairCheckedPublishedResources(checked);
                result.putAll(repair);
                int failed = countValue(repair, "failed") + countValue(repair, "skipped");
                int unclear = countValue(checked, "unclear") + countValue(repair, "unclear");
                result.put("failed", failed);
                result.put("unclear", unclear);
                result.put("status", failed > 0 ? "FAILED" : unclear > 0 ? "CHECK_REQUIRED" : "REPAIRED");
                if (failed > 0) result.put("error", firstText(
                        String.join("; ", stringList(repair.get("errors"))),
                        mapList(repair.get("items")).stream()
                                .map(item -> stringValue(item.get("repairError"))).filter(this::hasText)
                                .findFirst().orElse(null), "Invalid published share could not be repaired"));
            } else {
                result.put("status", countValue(checked, "unclear") > 0 ? "CHECK_REQUIRED" : "ALREADY_PUBLISHED");
            }
            // An existing unknown/failed share is never treated as missing and duplicated.
            return result;
        }

        ResourceLink local = findPublishableLocalResource(movie.getId(), provider);
        if (local != null) {
            Map<String, Object> localItem = new LinkedHashMap<>();
            localItem.put("url", local.getUrl());
            localItem.put("provider", provider);
            LinkCheckResult check = checkShareLinks(List.of(localItem)).get(local.getUrl());
            updatePublishedLinkHealth(local, check);
            if (check == null || !check.checked()) {
                result.put("status", "CHECK_REQUIRED");
                result.put("unclear", 1);
                result.put("resourceId", local.getId());
                return result;
            }
            if (!check.valid()) local = null;
        }
        boolean transferred = false;
        if (local == null) {
            if (!resourceHubProperties.isDriveShareEnabled(provider)
                    || !resourceHubProperties.isDriveShareTransferEnabled(provider)
                    || !resourceHubProperties.isDriveShareCollectionEnabled(provider)) {
                result.put("status", "DISABLED");
                return result;
            }
            List<Map<String, Object>> candidates = selectTransferCandidates(thirdPartyResources(ingested.snapshot()).stream()
                    .filter(item -> provider.equals(resourceProvider(item)))
                    .filter(this::isVideoResource).toList());
            if (candidates.isEmpty()) {
                result.put("status", "NO_CANDIDATE");
                return result;
            }
            List<String> transferErrors = new ArrayList<>();
            for (Map<String, Object> candidate : candidates) {
                try {
                    local = transferAndPublishLocally(movie, candidate);
                    result.put("sourceCandidateId", candidate.get("source_id"));
                    transferred = true;
                    break;
                } catch (ShareCheckUnavailableException error) {
                    throw error;
                } catch (Exception error) {
                    transferErrors.add(firstText(stringValue(candidate.get("source_id")), "unknown")
                            + ": " + safeText(error.getMessage()));
                }
            }
            result.put("transferErrors", transferErrors);
            if (local == null) throw new IllegalStateException("All " + provider + " transfer candidates failed: "
                    + String.join("; ", transferErrors));
        }
        requireConfirmedValid(local.getUrl(), provider);
        Map<String, Object> published = publishLocalResource(ingested.typeCode(), ingested.mid(), movie, local);
        String sourceId = required(stringValue(published.get("sourceId")), "published GYING source id");
        verifyPublishedUpdate(ingested.typeCode(), ingested.mid(), sourceId, local.getUrl());
        recordVerifiedPublication(local);
        result.put("status", "PUBLISHED");
        result.put("resourceId", local.getId());
        result.put("sourceId", sourceId);
        result.put("transferMode", transferred);
        result.put("url", local.getUrl());
        result.put("retransferred", transferred ? 1 : 0);
        return result;
    }

    private boolean isVideoResource(Map<String, Object> item) {
        String type = stringValue(item.get("type"));
        return !hasText(type) || "DISK".equalsIgnoreCase(type);
    }

    private Map<String, LinkCheckResult> checkShareLinks(List<Map<String, Object>> items) {
        Map<String, String> links = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            String url = stringValue(item.get("url"));
            if (hasText(url)) links.putIfAbsent(url, resourceProvider(item));
        }
        if (links.isEmpty()) return Map.of();
        var checks = new LinkedHashMap<String, LinkCheckResult>();
        var legacy = new LinkedHashMap<String, String>();
        for (var entry : links.entrySet()) {
            if (!"BAIDU".equalsIgnoreCase(entry.getValue())) { legacy.put(entry.getKey(), entry.getValue()); continue; }
            try {
                if (baiduWebClient != null) checks.put(entry.getKey(), new LinkCheckResult(entry.getKey(), true,
                        baiduWebClient.validateOwnShare(entry.getKey()), "Baidu own account verification"));
            } catch (Exception unavailable) {
                checks.put(entry.getKey(), new LinkCheckResult(entry.getKey(), false, false, "BAIDU_CHECK_UNAVAILABLE"));
            }
        }
        if (!legacy.isEmpty()) {
            try {
                var results = panSouClient.checkLinksByProvider(legacy);
                if (results != null) checks.putAll(results);
            } catch (Exception unavailable) { /* Other provider results remain usable. */ }
            verifyNonEmptyQuarkShares(legacy, checks);
        }
        return checks;
    }

    private void verifyNonEmptyQuarkShares(Map<String, String> linksByProvider, Map<String, LinkCheckResult> checks) {
        if (quarkShareClient == null || linksByProvider == null || linksByProvider.isEmpty() || checks == null) return;
        for (var entry : linksByProvider.entrySet()) {
            if (!"QUARK".equalsIgnoreCase(entry.getValue())) continue;
            LinkCheckResult existing = checks.get(entry.getKey());
            if (existing != null && existing.checked() && existing.valid()) {
                LinkCheckResult contentCheck = quarkShareClient.verifyAnonymousShareNotEmpty(entry.getKey());
                if (contentCheck != null && contentCheck.checked() && !contentCheck.valid()) {
                    checks.put(entry.getKey(), contentCheck);
                }
            }
        }
    }

    private Map<String, Object> checkMoviePublishedResources(
            String typeCode, String mid, List<Map<String, Object>> own) {
        Map<String, LinkCheckResult> checks = checkShareLinks(own);
        List<Map<String, Object>> items = new ArrayList<>();
        int valid = 0;
        int invalid = 0;
        int unclear = 0;
        for (Map<String, Object> source : own) {
            Map<String, Object> item = new LinkedHashMap<>(source);
            item.put("type_code", typeCode);
            item.put("mid", mid);
            item.put("provider", resourceProvider(source));
            LinkCheckResult check = checks.get(stringValue(source.get("url")));
            String status = check == null || !check.checked() ? "UNCLEAR" : check.valid() ? "VALID" : "INVALID";
            item.put("checkStatus", status);
            item.put("checkMessage", check == null ? null : safeText(check.message()));
            if ("VALID".equals(status)) valid++;
            else if ("INVALID".equals(status)) invalid++;
            else unclear++;
            ResourceLink local = findLocalPublishedResource(item);
            updatePublishedLinkHealth(local, check);
            items.add(item);
        }
        return new LinkedHashMap<>(Map.of("items", items, "checked", items.size(),
                "valid", valid, "invalid", invalid, "unclear", unclear));
    }

    private void updatePublishedLinkHealth(ResourceLink local, LinkCheckResult check) {
        if (local == null || check == null || !check.checked()) return;
        local.setLinkStatus(check.valid() ? "NORMAL" : "INVALID");
        local.setValidatedAt(LocalDateTime.now());
        local.setLastCheckError(check.valid() ? null : safeText(check.message()));
        local.setUpdatedAt(LocalDateTime.now());
        if (!resourceLinkService.updateById(local)) throw new IllegalStateException("Share health was not persisted");
    }

    private GyingMovieMetadata ingestMovieMetadata(
            String typeCode,
            String mid,
            boolean includeResources) {
        String safeType = normalizeTypeCode(typeCode);
        String safeMid = required(mid, "GYING movie id");
        MovieSourceIdentity known = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                .eq("source", "GYING").eq("source_type", safeType).eq("external_id", safeMid)
                .apply("BINARY external_id = BINARY {0}", safeMid).last("LIMIT 1"), false);
        MovieMetadata owned = known == null ? movieService.getById(safeMid) : movieService.getById(known.getMovieId());
        if (owned != null && (owned.getDeletedAt() != null || "DELETED".equalsIgnoreCase(owned.getStatus())))
            throw new IllegalArgumentException("Deleted canonical metadata is not restored by series completion");
        Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + safeType + "/" + safeMid);

        GyingMetadataMatcher.SourceMetadata sourceMetadata = sourceMetadata(safeType, snapshot);
        MovieMetadata canonical = resolveLocalMovie(
                safeType, safeMid, sourceMetadata.title(), sourceMetadata.year());
        MovieMetadata seriesTemplate = canonical == null && !"mv".equals(safeType) ? findSeriesTemplate(sourceMetadata) : null;
        String localMovieId = canonical != null
                ? canonical.getId()
                : seriesTemplate != null ? seasonMovieId(seriesTemplate, sourceMetadata.season()) : safeMid;
        gyingSourceClient.post("/ingest", Map.of(
                "typeCode", safeType,
                "mid", safeMid,
                "targetMovieId", localMovieId,
                "uploadPoster", true,
                "includeResources", includeResources));
        MovieMetadata movie = movieService.getById(localMovieId);
        if (movie == null) {
            throw new IllegalStateException("Movie was not saved after GYING ingest: " + localMovieId);
        }
        if (seriesTemplate != null) {
            movie.setTmdbId(seriesTemplate.getTmdbId());
            movie.setTmdbType(seriesTemplate.getTmdbType());
            movie.setSeriesName(firstText(
                    SeasonSearchUtils.baseTitle(sourceMetadata.title()),
                    seriesTemplate.getSeriesName()));
            movie.setSeason(sourceMetadata.season());
            movie.setUpdatedAt(LocalDateTime.now());
            movieService.updateById(movie);
        }
        String seriesName = stringValue(snapshot.get("seriesName"));
        Integer season = integerValue(snapshot.get("season"));
        if (hasText(seriesName)) movie.setSeriesName(seriesName);
        if (season != null && season > 0 && season <= 99) movie.setSeason(season);
        if (canonical != null && "ac".equals(canonical.getCategory())) movie.setCategory("ac");
        movieService.updateById(movie);
        bindSourceIdentities(movie, safeType, safeMid, sourceMetadata);
        if (movie.getTmdbId() == null) bindExactTmdbIdentity(movie);
        return new GyingMovieMetadata(safeType, safeMid, snapshot, movie);
    }

    private void bindExactTmdbIdentity(MovieMetadata movie) {
        try {
            String query = "mv".equals(movie.getCategory()) ? movie.getTitleCn()
                    : firstText(movie.getSeriesName(), movie.getTitleCn());
            List<TmdbListItem> matches = tmdbClient.searchMulti(query, 20).stream()
                    .filter(item -> matchesTmdbSearchResult(movie, item)).toList();
            if (matches.size() != 1) return;
            TmdbListItem match = matches.get(0);
            int season = "movie".equals(match.getMediaType()) ? 0 : movie.getSeason() == null ? 1 : movie.getSeason();
            MovieSourceIdentity owner = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                    .eq("source", "TMDB").eq("source_type", match.getMediaType())
                    .eq("external_id", match.getTmdbId().toString()).eq("season", season).last("LIMIT 1"), false);
            if (owner != null && !movie.getId().equals(owner.getMovieId())) return;
            movie.setTmdbId(match.getTmdbId()); movie.setTmdbType(match.getMediaType());
            movieService.updateById(movie); saveLocalTmdbIdentity(movie);
        } catch (Exception unavailable) { /* GYING sync remains useful without TMDB. */ }
    }

    private Map<String, Object> movieMetadataResult(GyingMovieMetadata ingested) {
        Map<String, Object> snapshot = ingested.snapshot();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("typeCode", ingested.typeCode());
        result.put("mid", ingested.mid());
        result.put("localMovieId", ingested.movie().getId());
        result.put("seriesName", ingested.movie().getSeriesName());
        result.put("season", ingested.movie().getSeason());
        result.put("title", firstText(
                ingested.movie().getTitleCn(),
                stringValue(snapshot.get("title")),
                ingested.mid()));
        result.put("siteResourceCount", mapList(snapshot.get("resources")).size());
        result.put("ownSiteResourceCount", mapList(snapshot.get("ownResources")).size());
        return result;
    }

    public Map<String, Object> ensureLocalMovieResource(String movieId) {
        MovieMetadata movie = movieService.getById(required(movieId, "local movie id"));
        if (movie == null || "DELETED".equalsIgnoreCase(movie.getStatus())) {
            throw new IllegalArgumentException("Movie not found: " + movieId);
        }
        MovieSourceIdentity identity = findGyingIdentity(movie.getId());
        if (identity != null) {
            return ensureMovieResource(identity.getSourceType(), identity.getExternalId());
        }
        Map<String, Object> candidate = recentCandidates(100).stream()
                .filter(item -> movie.getId().equals(stringValue(item.get("localMovieId"))))
                .findFirst()
                .orElse(null);
        if (candidate != null) {
            return ensureMovieResource(
                    required(stringValue(candidate.get("typeCode")), "GYING type code"),
                    required(stringValue(candidate.get("mid")), "GYING movie id"));
        }
        identity = discoverGyingIdentity(movie, 20);
        if (identity == null) {
            throw new IllegalStateException(
                    "No exact GYING recent-update or catalog match found for "
                            + firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getId()));
        }
        return ensureMovieResource(identity.getSourceType(), identity.getExternalId());
    }

    /** Publishes an already stored Resource Hub share to its mapped GYING movie. */
    public boolean publishResourceToGying(ResourceLink resource) {
        return publishResourceToGying(resource, null, false);
    }

    static String confirmationVersion(ResourceLink resource, MovieSourceIdentity identity) {
        return resource.getUpdatedAt() + "/" + identity.getSourceType() + "/" + identity.getExternalId();
    }

    // Only the admin's selected film may use this confirmation. No provider setting is changed.
    boolean syncSelectedResource(ResourceLink resource, String version, boolean once) {
        if (!hasText(version) || resource == null || resource.getUpdatedAt() == null
                || !("RESOURCE_HUB".equals(resource.getSource()) || "GYING_PUBLISHED".equals(resource.getSource())
                     || "ADMIN_MANUAL".equals(resource.getSource()))) return false;
        return publishResourceToGying(resource, version, once);
    }

    private boolean publishResourceToGying(ResourceLink resource, String version, boolean once) {
        if (resource == null || isTemporaryResource(resource)
                || version == null && "ADMIN_MANUAL".equals(resource.getSource())
                || resource.getId() == null || !hasText(resource.getUrl())
                || !"DISK".equalsIgnoreCase(resource.getType())) return false;
        boolean enabled = resourceHubProperties.isDriveGyingPublishEnabled(resource.getProvider());
        if (once ? (enabled || version == null) : !enabled) return false;
        MovieSourceIdentity identity = findGyingIdentity(resource.getMovieId());
        if (identity == null || version != null && !version.equals(confirmationVersion(resource, identity))) {
            return false;
        }
        Map<String, Object> snapshot = gyingSourceClient.get(
                "/movie/" + identity.getSourceType() + "/" + identity.getExternalId()
                        + "?strictResources=1");
        if (!(snapshot.get("ownResources") instanceof List<?>)) {
            throw new IllegalStateException("Missing GYING publication history");
        }
        List<Map<String, Object>> publishedMatches = matchingOwnResources(snapshot, resource);
        if ("GYING_PUBLISHED".equals(resource.getSource()) && publishedMatches.isEmpty()) {
            throw new IllegalStateException("Existing GYING publication requires review");
        }
        if (!publishedMatches.isEmpty()) {
            // Reusing an existing share during ordinary publishing must never edit it.
            if (publishedMatches.size() != 1) throw new IllegalStateException("Ambiguous owned GYING resource");
            var existing = publishedMatches.get(0);
            String sourceId = required(stringValue(existing.get("source_id")), "published GYING source id");
            if ("GYING_PUBLISHED".equals(resource.getSource()) && hasText(resource.getSourceRef())
                    && !sourceId.equals(resource.getSourceRef())) return false;
            if (version == null) return true;
            if (protectedPublication(resource, existing)) throw new SharedPublicationException();
            MovieMetadata movie = movieService.getById(resource.getMovieId());
            if (movie == null) return false;
            String name = resourceName(movie, resource);
            if (!name.equals(existing.get("title"))) {
                synchronizePublishedName(identity, resource, name, renameContext(identity, resource, publishedMatches, true));
            }
            recordVerifiedPublication(resource, "GYING_SYNC");
        } else {
            Map<String, Object> published = publishLocalResource(
                    identity.getSourceType(), identity.getExternalId(),
                    movieService.getById(resource.getMovieId()), resource, once);
            String sourceId = required(stringValue(published.get("sourceId")), "published GYING source id");
            verifyPublishedUpdate(identity.getSourceType(), identity.getExternalId(), sourceId, resource.getUrl());
            recordVerifiedPublication(resource);
        }
        return true;
    }

    public static final class SharedPublicationException extends IllegalStateException {
        public SharedPublicationException() {
            super("合集或跨影片共享资源已保护，请在 GYING 核对原记录");
        }
    }

    private boolean protectedPublication(ResourceLink local, Map<String, Object> item) {
        if (item.containsKey("bind_count") && !Integer.valueOf(1).equals(item.get("bind_count"))) return true;
        return GyingPublicationScope.shared(resourceLinkService, local, stringValue(item.get("source_id")),
                stringValue(item.get("url")), stringValue(item.get("title")));
    }

    private Map<String, Object> accountRow(String sourceId, boolean backgroundSync) {
        var account = backgroundSync ? gyingSourceClient.getOwnedResource(sourceId)
                : gyingSourceClient.get("/my-resources", Map.of("limit", 1000, "sourceIds", sourceId));
        var rows = mapList(account.get("items")).stream()
                .filter(row -> sourceId.equals(stringValue(row.get("source_id")))).toList();
        if (rows.size() != 1) throw new IllegalStateException("Owned GYING row could not be confirmed");
        return rows.get(0);
    }

    // Movie detail rows lack binding counts. Only an exact, single-film account row can authorize an edit.
    private void requireEditableRow(ResourceLink local, Map<String, Object> row, String type, String mid,
            String provider, String expectedUrl) {
        if (!Integer.valueOf(1).equals(row.get("bind_count")) || protectedPublication(local, row)) {
            throw new SharedPublicationException();
        }
        if (!type.equals(row.get("type_code")) || !mid.equals(row.get("mid"))
                || !hasText(stringValue(row.get("title"))) || !hasText(stringValue(row.get("url")))
                || !(row.get("account_page") instanceof Integer page) || page < 1 || page > 100
                || !resourceProvider(row).equalsIgnoreCase(provider)
                || expectedUrl != null && !normalizedUrl(expectedUrl).equals(normalizedUrl(stringValue(row.get("url"))))) {
            throw new IllegalStateException("Owned GYING resource context changed");
        }
    }

    private Map<String, Object> editOwnedRow(Map<String, Object> row, Map<String, Object> fields) {
        var payload = new LinkedHashMap<>(fields);
        payload.put("accountPage", row.get("account_page"));
        payload.put("expectedTitle", row.get("title"));
        payload.put("expectedUrl", row.get("url"));
        return gyingSourceClient.post("/update", payload);
    }

    /** The legacy admin endpoint also needs proof of the account row and movie before editing. */
    public Map<String, Object> updateSelectedPublication(ResourceLink resource) {
        if (!"GYING_PUBLISHED".equals(resource.getSource()) || !hasText(resource.getSourceRef())
                || GyingPublicationScope.shared(resourceLinkService, resource)) throw new SharedPublicationException();
        MovieSourceIdentity identity = findGyingIdentity(resource.getMovieId());
        if (identity == null) throw new IllegalStateException("Missing GYING movie mapping");
        String sourceId = resource.getSourceRef();
        var row = accountRow(sourceId, false);
        String type = required(identity.getSourceType(), "GYING type");
        String mid = required(identity.getExternalId(), "GYING movie id");
        Integer visible = integerValue(row.get("login_visible"));
        requireEditableRow(resource, row, type, mid, resource.getProvider(), null);
        if (visible == null || !Set.of(0, 1).contains(visible)) throw new IllegalStateException("Missing visibility");
        return editOwnedRow(row, Map.of("sourceId", sourceId, "typeCode", type,
                "mid", mid, "title", required(resource.getName(), "resource name"),
                "panurl", required(resource.getUrl(), "share URL"), "panpw", Objects.toString(resource.getCode(), ""),
                "is", visible));
    }

    /** Rename only an existing local resource and, when present, its exact existing GYING row. */
    public Map<String, Object> synchronizeStoredResourceName(ResourceLink requested) {
        if (requested == null || requested.getId() == null) throw new IllegalArgumentException("Resource id is required");
        ResourceLink resource = resourceLinkService.getById(requested.getId());
        if (resource == null || resource.getDeletedAt() != null || !"ACTIVE".equalsIgnoreCase(resource.getStatus())
                || !"DISK".equalsIgnoreCase(resource.getType()) || isTemporaryResource(resource)) {
            throw new IllegalStateException("Stored permanent disk resource is required");
        }
        MovieMetadata movie = movieService.getById(resource.getMovieId());
        if (movie == null || movie.getDeletedAt() != null || !"ACTIVE".equalsIgnoreCase(movie.getStatus())) {
            throw new IllegalStateException("Active resource movie is required");
        }
        if (GyingPublicationScope.shared(resourceLinkService, resource)) return protectedNameResult(resource);
        boolean enabled = resourceHubProperties.isDriveGyingPublishEnabled(resource.getProvider());
        MovieSourceIdentity identity = enabled ? findGyingIdentity(resource.getMovieId()) : null;
        List<Map<String, Object>> matches = List.of();
        if (identity != null) {
            Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + identity.getSourceType() + "/" + identity.getExternalId());
            matches = matchingOwnResources(snapshot, resource);
            if (matches.stream().anyMatch(row -> protectedPublication(resource, row))) return protectedNameResult(resource);
        }
        String name = trim(resourceName(movie, resource), 255);
        boolean localUpdated = !Objects.equals(name, resource.getName());
        Map<String, Object> original = null;
        if (!matches.isEmpty() && (localUpdated || !name.equals(matches.get(0).get("title")))) {
            try {
                original = renameContext(identity, resource, matches, false);
            } catch (SharedPublicationException shared) {
                return protectedNameResult(resource);
            } catch (RuntimeException unconfirmed) {
                var result = new LinkedHashMap<>(protectedNameResult(resource));
                result.put("gyingStatus", "UNCONFIRMED");
                return result;
            }
        }
        if (localUpdated) {
            UpdateWrapper<ResourceLink> update = new UpdateWrapper<ResourceLink>()
                    .eq("id", resource.getId()).eq("movie_id", resource.getMovieId())
                    .eq("provider", resource.getProvider()).eq("url", resource.getUrl())
                    .eq("status", resource.getStatus()).isNull("deleted_at");
            if (resource.getName() == null) update.isNull("name"); else update.eq("name", resource.getName());
            if (!resourceLinkService.update(update.set("name", name).set("updated_at", LocalDateTime.now()))) {
                throw new IllegalStateException("Stored resource changed during rename");
            }
            resource.setName(name);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resourceId", resource.getId()); result.put("name", name); result.put("localUpdated", localUpdated);
        result.put("gyingUpdated", false);
        if (!enabled) { result.put("gyingStatus", "DISABLED"); return result; }
        if (identity == null) { result.put("gyingStatus", "UNMAPPED"); return result; }
        try {
            if (matches.isEmpty()) { result.put("gyingStatus", "NOT_PUBLISHED"); return result; }
            boolean changed = original != null && synchronizePublishedName(identity, resource, name, original);
            result.put("gyingUpdated", changed); result.put("gyingStatus", changed ? "UPDATED" : "ALREADY_CURRENT");
        } catch (RuntimeException unconfirmed) {
            // A local correction stays visible even when the remote edit could not be confirmed.
            result.put("gyingStatus", "UNCONFIRMED");
            result.put("gyingError", unconfirmed.getClass().getSimpleName());
        }
        return result;
    }

    private Map<String, Object> protectedNameResult(ResourceLink resource) {
        return Map.of("resourceId", resource.getId(), "name", Objects.toString(resource.getName(), ""),
                "localUpdated", false, "gyingUpdated", false, "gyingStatus", "SHARED_RESOURCE");
    }

    private List<Map<String, Object>> matchingOwnResources(Map<String, Object> snapshot, ResourceLink resource) {
        return mapList(snapshot.get("ownResources")).stream()
                .filter(item -> normalizedUrl(resource.getUrl()).equals(normalizedUrl(stringValue(item.get("url")))))
                .toList();
    }

    private Map<String, Object> renameContext(MovieSourceIdentity identity, ResourceLink resource,
            List<Map<String, Object>> matches, boolean backgroundSync) {
        if (matches.size() != 1) throw new IllegalStateException("Ambiguous owned GYING resource");
        Map<String, Object> item = matches.get(0);
        String sourceId = required(stringValue(item.get("source_id")), "published GYING source id");
        if ("GYING_PUBLISHED".equalsIgnoreCase(resource.getSource()) && hasText(resource.getSourceRef())
                && !sourceId.equals(resource.getSourceRef())) throw new IllegalStateException("GYING resource identity changed");
        var original = accountRow(sourceId, backgroundSync);
        requireEditableRow(resource, original, required(identity.getSourceType(), "GYING type"),
                required(identity.getExternalId(), "GYING movie id"), resource.getProvider(), resource.getUrl());
        return original;
    }

    private boolean synchronizePublishedName(MovieSourceIdentity identity, ResourceLink resource, String name,
            Map<String, Object> original) {
        String sourceId = required(stringValue(original.get("source_id")), "published GYING source id");
        String typeCode = identity.getSourceType();
        String mid = identity.getExternalId();
        Integer visible = integerValue(original.get("login_visible"));
        if (visible == null || !Set.of(0, 1).contains(visible)) throw new IllegalStateException("Missing visibility");
        if (name.equals(stringValue(original.get("title")))) return false;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sourceId", sourceId); payload.put("typeCode", typeCode); payload.put("mid", mid);
        payload.put("title", name); payload.put("panurl", required(stringValue(original.get("url")), "published URL"));
        payload.put("panpw", Objects.toString(original.get("code"), "")); payload.put("is", visible);
        RuntimeException writeFailure = null;
        try { editOwnedRow(original, payload); }
        catch (RuntimeException uncertain) { writeFailure = uncertain; }
        try {
            Map<String, Object> fresh = gyingSourceClient.get("/movie/" + typeCode + "/" + mid);
            List<Map<String, Object>> confirmed = matchingOwnResources(fresh, resource);
            if (confirmed.size() == 1 && sourceId.equals(stringValue(confirmed.get(0).get("source_id")))
                    && name.equals(stringValue(confirmed.get(0).get("title")))) return true;
        } catch (RuntimeException unreadable) {
            if (writeFailure == null) writeFailure = unreadable;
        }
        throw new IllegalStateException("GYING resource rename could not be verified", writeFailure);
    }

    private String resourceName(MovieMetadata movie, ResourceLink resource) {
        ResourceDiscoveryResult stored = discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                .and(query -> query.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .and(q -> q.isNull("source").or().ne("source", ResourceDiscoveryServiceImpl.ORIGINAL_LINK_SOURCE))
                .eq("movie_id", resource.getMovieId()).eq("provider", resource.getProvider())
                .and(query -> {
                    query.eq("resource_link_id", resource.getId());
                    if (hasText(resource.getUrlHash())) query.or().eq("share_url_hash", resource.getUrlHash());
                    if (hasText(resource.getUrl())) query.or().eq("share_url", resource.getUrl());
                }).orderByDesc("updated_at", "id").last("LIMIT 1"), false);
        ResourceDiscoveryResult evidence = new ResourceDiscoveryResult();
        evidence.setTitle(firstText(stored == null ? null : stored.getTitle(), resource.getName()));
        evidence.setQuality(firstText(resource.getQuality(), stored == null ? null : stored.getQuality()));
        evidence.setSubtitle(firstText(resource.getSubtitle(), stored == null ? null : stored.getSubtitle()));
        evidence.setVersionNote(String.join(" ", Objects.toString(resource.getVersionNote(), ""),
                stored == null ? "" : Objects.toString(stored.getVersionNote(), ""), Objects.toString(resource.getName(), "")));
        return ResourceNamingUtils.resourceName(movie, evidence);
    }

    public Map<String, Object> ensureTrailerResources(int limit) {
        List<Map<String, Object>> candidates = trailerCandidates(limit);
        List<Map<String, Object>> items = new ArrayList<>();
        int published = 0;
        int alreadyPublished = 0;
        int noResource = 0;
        int failed = 0;
        for (Map<String, Object> candidate : candidates) {
            try {
                Map<String, Object> result = ensureMovieResource(
                        stringValue(candidate.get("typeCode")),
                        stringValue(candidate.get("mid")));
                items.add(result);
                String status = stringValue(result.get("status"));
                if ("PUBLISHED".equals(status)) {
                    published++;
                } else if ("ALREADY_PUBLISHED".equals(status)) {
                    alreadyPublished++;
                } else {
                    noResource++;
                }
            } catch (Exception error) {
                failed++;
                Map<String, Object> item = new LinkedHashMap<>(candidate);
                item.put("status", "FAILED");
                item.put("error", safeText(error.getMessage()));
                items.add(item);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", candidates.size());
        result.put("published", published);
        result.put("alreadyPublished", alreadyPublished);
        result.put("noResource", noResource);
        result.put("failed", failed);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> checkPublishedResources(int limit, boolean updateLocal) {
        return checkPublishedResources(limit, Set.of(), updateLocal);
    }

    public Map<String, Object> syncMyPublishedResources(int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 1000);
        List<Map<String, Object>> published = mapList(
                gyingSourceClient.get("/my-resources?limit=" + safeLimit).get("items"));
        Map<String, MovieMetadata> movies = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        int imported = 0;
        int skipped = 0;
        int failed = 0;
        List<String> errors = new ArrayList<>();

        for (Map<String, Object> sourceItem : published) {
            Map<String, Object> item = new LinkedHashMap<>(sourceItem);
            try {
                ResourceLink existing = findLocalPublishedResource(item);
                if (existing != null) {
                    item.put("status", "SKIPPED");
                    item.put("resourceId", existing.getId());
                    item.put("localMovieId", existing.getMovieId());
                    skipped++;
                    items.add(item);
                    continue;
                }
                String typeCode = normalizeTypeCode(stringValue(item.get("type_code")));
                String mid = required(stringValue(item.get("mid")), "GYING movie id");
                String movieKey = siteKey(typeCode, mid);
                MovieMetadata movie = movies.get(movieKey);
                if (movie == null) {
                    movie = ingestMovieMetadata(typeCode, mid, false).movie();
                    movies.put(movieKey, movie);
                }
                String url = required(stringValue(item.get("url")), "published resource URL");
                String title = firstText(stringValue(item.get("title")), movie.getTitleCn(), movie.getTitleEn(), mid);
                String provider = firstText(stringValue(item.get("provider")), "QUARK");
                ResourceLink resource = new ResourceLink();
                applyRepairedLink(resource, item, movie, title, url, provider);
                resource.setCode(trim(stringValue(item.get("code")), 50));
                resourceLinkService.save(resource);
                markMovieAvailable(movie);
                item.put("status", "IMPORTED");
                item.put("resourceId", resource.getId());
                item.put("localMovieId", movie.getId());
                imported++;
            } catch (Exception error) {
                failed++;
                item.put("status", "FAILED");
                item.put("error", safeText(error.getMessage()));
                if (errors.size() < 20) {
                    errors.add(firstText(stringValue(item.get("source_id")), "unknown") + ": "
                            + safeText(error.getMessage()));
                }
            }
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", published.size());
        result.put("imported", imported);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("items", items);
        result.put("errors", errors);
        return result;
    }

    public Map<String, Object> checkPublishedResourcesBySourceIds(
            List<String> sourceIds, boolean updateLocal) {
        Set<String> normalizedIds = normalizeSourceIds(sourceIds);
        return checkPublishedResources(1000, normalizedIds, updateLocal);
    }

    private Map<String, Object> checkPublishedResources(
            int limit, Set<String> sourceIds, boolean updateLocal) {
        int safeLimit = Math.min(Math.max(limit, 1), 500);
        if (!sourceIds.isEmpty()) {
            safeLimit = 1000;
        }
        Map<String, Object> response = sourceIds.isEmpty()
                ? gyingSourceClient.get("/my-resources?limit=" + safeLimit)
                : gyingSourceClient.get("/my-resources", Map.of(
                        "limit", safeLimit,
                        "sourceIds", String.join(",", sourceIds)));
        List<Map<String, Object>> items = mapList(response.get("items"));
        if (!sourceIds.isEmpty()) {
            items = items.stream()
                    .filter(item -> sourceIds.contains(stringValue(item.get("source_id"))))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        }
        Map<String, String> linksByProvider = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            String url = stringValue(item.get("url"));
            if (hasText(url)) {
                linksByProvider.putIfAbsent(url, firstText(stringValue(item.get("provider")), "QUARK"));
            }
        }
        Map<String, LinkCheckResult> checks = new LinkedHashMap<>();
        Map<String, LinkCheckResult> rawChecks = panSouClient.checkLinksByProvider(linksByProvider);
        if (rawChecks != null) checks.putAll(rawChecks);
        verifyNonEmptyQuarkShares(linksByProvider, checks);
        int valid = 0;
        int invalid = 0;
        int unclear = 0;
        for (Map<String, Object> item : items) {
            String url = stringValue(item.get("url"));
            LinkCheckResult check = checks.get(url);
            String status;
            if (check != null && check.checked()) {
                status = check.valid() ? "VALID" : "INVALID";
            } else {
                status = "UNCLEAR";
            }
            item.put("checkStatus", status);
            item.put("checkMessage", check == null ? null : check.message());
            ResourceLink local = findLocalPublishedResource(item);
            String provider = firstText(stringValue(item.get("provider")),
                    local == null ? "QUARK" : local.getProvider()).toUpperCase(Locale.ROOT);
            QuarkTransferTask transfer = "QUARK".equals(provider) ? findRepairTransfer(local, item) : null;
            XunleiTransferTask xunleiTransfer = "XUNLEI".equals(provider)
                    ? findRepairXunleiTransfer(local, item) : null;
            boolean canRetransfer = hasText(stringValue(item.get("mid")))
                    && TYPE_CODES.contains(stringValue(item.get("type_code")).toLowerCase(Locale.ROOT));
            String typeCode = stringValue(item.get("type_code"));
            String mid = stringValue(item.get("mid"));
            if (hasText(typeCode) && hasText(mid)) {
                item.put("gyingResourceId", normalizeTypeCode(typeCode) + "/" + mid);
            }
            item.put("resourceId", local == null ? null : local.getId());
            item.put("localMovieId", local == null ? null : local.getMovieId());
            boolean shared = "INVALID".equals(status) && protectedPublication(local, item);
            item.put("repairable", !shared && (transfer != null || xunleiTransfer != null || canRetransfer));
            item.put("repairMode", shared ? "SHARED_RESOURCE" : transfer != null || xunleiTransfer != null
                    ? "RESHARE" : canRetransfer ? "RETRANSFER" : "NONE");
            if ("VALID".equals(status)) {
                valid++;
            } else if ("INVALID".equals(status)) {
                invalid++;
            } else {
                unclear++;
            }
            if (updateLocal && local != null && check != null && check.checked()) {
                local.setLinkStatus(check.valid() ? "NORMAL" : "INVALID");
                local.setValidatedAt(LocalDateTime.now());
                local.setLastCheckError(check.valid() ? null : safeText(check.message()));
                local.setUpdatedAt(LocalDateTime.now());
                resourceLinkService.updateById(local);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", items.size());
        result.put("valid", valid);
        result.put("invalid", invalid);
        result.put("unclear", unclear);
        result.put("items", items);
        if (!sourceIds.isEmpty()) {
            Set<String> foundIds = items.stream()
                    .map(item -> stringValue(item.get("source_id")))
                    .filter(this::hasText)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            result.put("requested", sourceIds.size());
            result.put("notFound", sourceIds.stream().filter(id -> !foundIds.contains(id)).toList());
        }
        return result;
    }

    public Map<String, Object> repairPublishedResources(int limit) {
        Map<String, Object> checked = checkPublishedResources(limit, true);
        return repairCheckedPublishedResources(checked);
    }

    public Map<String, Object> repairPublishedResourcesBySourceIds(List<String> sourceIds) {
        Map<String, Object> checked = checkPublishedResourcesBySourceIds(sourceIds, true);
        return repairCheckedPublishedResources(checked);
    }

    /** Complete each selected movie using the same workflow as the ensure action. */
    public Map<String, Object> repairPublishedResourcesByMovieKeys(List<String> movieKeys) {
        if (movieKeys == null || movieKeys.isEmpty()) {
            throw new IllegalArgumentException("At least one movie key is required");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        int repaired = 0;
        int failed = 0;
        int skipped = 0;
        int reshared = 0;
        int retransferred = 0;
        int unclear = 0;
        List<String> errors = new ArrayList<>();
        if (movieKeys.size() > 100) throw new IllegalArgumentException("At most 100 movie keys are allowed");
        for (String key : new LinkedHashSet<>(movieKeys)) {
            try {
                String[] parts = requiredMovieKey(key);
                Map<String, Object> item = repairOneMovie(parts[0], parts[1]);
                items.add(item);
                repaired += integerValue(item.get("repaired")) == null ? 0 : integerValue(item.get("repaired"));
                reshared += integerValue(item.get("reshared")) == null ? 0 : integerValue(item.get("reshared"));
                retransferred += integerValue(item.get("retransferred")) == null ? 0 : integerValue(item.get("retransferred"));
                skipped += integerValue(item.get("skipped")) == null ? 0 : integerValue(item.get("skipped"));
                failed += integerValue(item.get("failed")) == null ? 0 : integerValue(item.get("failed"));
                unclear += countValue(item, "unclear");
                if (hasText(stringValue(item.get("repairError"))) && errors.size() < 20) {
                    errors.add(key + ": " + stringValue(item.get("repairError")));
                }
            } catch (Exception error) {
                failed++;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("movieKey", key);
                item.put("repairStatus", "FAILED");
                item.put("repairError", safeText(error.getMessage()));
                items.add(item);
                if (errors.size() < 20) errors.add(key + ": " + safeText(error.getMessage()));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", items.size());
        result.put("repaired", repaired);
        result.put("reshared", reshared);
        result.put("retransferred", retransferred);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("unclear", unclear);
        result.put("items", items);
        result.put("errors", errors);
        return result;
    }

    /** Resolve resource IDs to their owning movie, and complete each movie only once. */
    public Map<String, Object> repairPublishedResourcesByKeys(List<String> keys) {
        if (keys == null || keys.isEmpty() || keys.size() > 100) {
            throw new IllegalArgumentException("Between 1 and 100 resource IDs or movie keys are required");
        }
        Set<String> movieKeys = new LinkedHashSet<>();
        List<String> sourceIds = new ArrayList<>();
        for (String value : keys) {
            String key = required(value, "resource ID or movie key").trim();
            if (key.matches("(?i)(mv|tv|ac)/.+")) {
                String[] parts = requiredMovieKey(key);
                movieKeys.add(parts[0] + "/" + parts[1]);
            } else sourceIds.add(requiredSourceId(key));
        }
        List<String> notFound = new ArrayList<>();
        if (!sourceIds.isEmpty()) {
            Set<String> normalized = normalizeSourceIds(sourceIds);
            Map<String, Object> response = gyingSourceClient.get("/my-resources", Map.of(
                    "limit", 1000, "sourceIds", String.join(",", normalized)));
            Set<String> found = new LinkedHashSet<>();
            for (Map<String, Object> item : mapList(response.get("items"))) {
                String id = stringValue(item.get("source_id"));
                if (!normalized.contains(id)) continue;
                String[] parts = requiredMovieKey(stringValue(item.get("type_code")) + "/" + stringValue(item.get("mid")));
                movieKeys.add(parts[0] + "/" + parts[1]);
                found.add(id);
            }
            normalized.stream().filter(id -> !found.contains(id)).forEach(notFound::add);
        }
        Map<String, Object> result = movieKeys.isEmpty()
                ? new LinkedHashMap<>(Map.of("checked", 0, "repaired", 0, "reshared", 0, "retransferred", 0,
                        "skipped", 0, "failed", 0, "unclear", 0, "items", List.of(), "errors", List.of()))
                : repairPublishedResourcesByMovieKeys(new ArrayList<>(movieKeys));
        List<Map<String, Object>> movies = mapList(result.get("items"));
        List<Map<String, Object>> resources = new ArrayList<>();
        for (Map<String, Object> movie : movies) {
            for (Map<String, Object> provider : mapList(movie.get("providerResults"))) {
                for (Map<String, Object> checked : mapList(provider.get("items"))) {
                    Map<String, Object> item = new LinkedHashMap<>(checked);
                    item.put("gyingResourceId", movie.get("movieKey"));
                    item.put("movie_title", movie.get("title"));
                    if ("REPAIRED".equals(item.get("repairStatus"))) {
                        item.put("url", item.get("newUrl"));
                        item.put("checkStatus", "VALID");
                    }
                    resources.add(item);
                }
                if ("PUBLISHED".equals(provider.get("status"))) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("source_id", provider.get("sourceId"));
                    item.put("resourceId", provider.get("resourceId"));
                    item.put("type_code", movie.get("typeCode"));
                    item.put("mid", movie.get("mid"));
                    item.put("gyingResourceId", movie.get("movieKey"));
                    item.put("title", movie.get("title"));
                    item.put("movie_title", movie.get("title"));
                    item.put("provider", provider.get("provider"));
                    item.put("url", provider.get("url"));
                    item.put("checkStatus", "VALID");
                    item.put("repairStatus", "REPAIRED");
                    resources.add(item);
                }
            }
        }
        result.put("movieResults", movies);
        result.put("items", resources);
        result.put("valid", resources.stream().filter(item -> "VALID".equals(item.get("checkStatus"))).count());
        result.put("invalid", resources.stream().filter(item -> "INVALID".equals(item.get("checkStatus"))).count());
        result.put("requested", new LinkedHashSet<>(keys).size());
        result.put("notFound", notFound);
        return result;
    }

    private String[] requiredMovieKey(String value) {
        String key = required(value, "movie key").trim();
        String[] parts = key.split("/", 2);
        if (parts.length != 2 || !TYPE_CODES.contains(parts[0].toLowerCase(Locale.ROOT))
                || !hasText(parts[1])) {
            throw new IllegalArgumentException("Movie key must be mv|tv|ac/{GYING movie id}");
        }
        return new String[] { parts[0].toLowerCase(Locale.ROOT), parts[1].trim() };
    }

    private Map<String, Object> repairOneMovie(String typeCode, String mid) {
        Map<String, Object> result = ensureMovieResource(typeCode, mid);
        result.put("movieKey", typeCode + "/" + mid);
        result.put("repairStatus", result.get("status"));
        if (!stringList(result.get("errors")).isEmpty()) {
            result.put("repairError", String.join("; ", stringList(result.get("errors"))));
        }
        return result;
    }

    private Map<String, Object> repairCheckedPublishedResources(Map<String, Object> checked) {
        List<Map<String, Object>> items = mapList(checked.get("items"));
        int repaired = 0;
        int reshared = 0;
        int retransferred = 0;
        int skipped = 0;
        int failed = 0;
        int unclear = 0;
        List<String> errors = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (!"INVALID".equals(stringValue(item.get("checkStatus")))) {
                continue;
            }
            try {
                ResourceLink local = findLocalPublishedResource(item);
                if ("SHARED_RESOURCE".equals(item.get("repairMode")) || protectedPublication(local, item)) {
                    skipped++;
                    item.put("repairStatus", "SKIPPED");
                    item.put("repairError", "合集或跨影片共享资源已保护，未换链或改名");
                    continue;
                }
                String provider = firstText(stringValue(item.get("provider")), local == null ? "QUARK" : local.getProvider()).toUpperCase(Locale.ROOT);
                if (!resourceHubProperties.isDriveVideoEnabled(provider) || !resourceHubProperties.isDriveGyingPublishEnabled(provider)
                        || !resourceHubProperties.isDriveShareTransferEnabled(provider)
                        || !resourceHubProperties.isDriveShareEnabled(provider)) {
                    skipped++;
                    item.put("repairStatus", "SKIPPED");
                    item.put("repairError", "该网盘转存或 GYING 发布已关闭");
                    continue;
                }
                QuarkTransferTask transfer = "QUARK".equals(provider) ? findRepairTransfer(local, item) : null;
                XunleiTransferTask xunleiTransfer = "XUNLEI".equals(provider) ? findRepairXunleiTransfer(local, item) : null;
                MovieMetadata movie = local == null ? null : movieService.getById(local.getMovieId());
                if (movie == null && transfer != null) {
                    movie = movieService.getById(transfer.getMovieId());
                }
                if (!DriveTransferPolicy.allowed(movie, provider)) {
                    skipped++; item.put("repairStatus", "SKIPPED");
                    item.put("repairError", DriveTransferPolicy.userMessage(movie, provider));
                    continue;
                }
                String sourceId = required(stringValue(item.get("source_id")), "GYING source id");
                String typeCode = normalizeTypeCode(stringValue(item.get("type_code")));
                String mid = required(stringValue(item.get("mid")), "GYING movie id");
                var original = item.containsKey("bind_count") ? item : accountRow(sourceId, true);
                requireEditableRow(local, original, typeCode, mid, provider, required(stringValue(item.get("url")), "share URL"));
                TransferOutcome transferOutcome = null;
                String newUrl = null;
                String repairMode = null;
                String reshareError = null;

                if (transfer != null && hasText(transfer.getSavedPath())) {
                    try {
                        transfer.setShareUrl(null);
                        transfer.setShareUrlHash(null);
                        transfer.setStatus("SUBMITTED");
                        transfer.setLastError(null);
                        transfer.setUpdatedAt(LocalDateTime.now());
                        if (!transferTaskService.updateById(transfer)) {
                            throw new IllegalStateException("Quark repair task was not persisted");
                        }
                        newUrl = quarkShareService.ensureShareUrl(transfer);
                        requireConfirmedValid(newUrl, "QUARK");
                        repairMode = "RESHARED";
                    } catch (ShareCheckUnavailableException error) {
                        throw error;
                    } catch (Exception error) {
                        reshareError = safeText(error.getMessage());
                        newUrl = null;
                    }
                }

                if (!hasText(newUrl) && xunleiTransfer != null && hasText(xunleiTransfer.getSavedPath())) {
                    try {
                        xunleiTransfer.setShareUrl(null);
                        xunleiTransfer.setShareUrlHash(null);
                        xunleiTransfer.setStatus("WAITING_SHARE");
                        xunleiTransfer.setLastError(null);
                        xunleiTransfer.setUpdatedAt(LocalDateTime.now());
                        if (!xunleiTransferTaskService.updateById(xunleiTransfer)) {
                            throw new IllegalStateException("Xunlei repair task was not persisted");
                        }
                        xunleiTransferRunnerService.submitOne(xunleiTransfer.getId());
                        xunleiTransfer = xunleiTransferTaskService.getById(xunleiTransfer.getId());
                        newUrl = xunleiTransfer == null ? null : xunleiTransfer.getShareUrl();
                        if (hasText(newUrl)) {
                            requireConfirmedValid(newUrl, "XUNLEI");
                            repairMode = "RESHARED";
                        }
                    } catch (ShareCheckUnavailableException error) {
                        throw error;
                    } catch (Exception error) {
                        reshareError = safeText(error.getMessage());
                        newUrl = null;
                    }
                }

                if (!hasText(newUrl)) {
                    Map<String, Object> snapshot = gyingSourceClient.get("/movie/"
                            + normalizeTypeCode(stringValue(item.get("type_code")))
                            + "/" + required(stringValue(item.get("mid")), "GYING movie id"));
                    if (movie == null) {
                        movie = ingestSiteMovie(item, snapshot);
                        if (local == null) {
                            local = findLocalPublishedResource(item);
                        }
                    }
                    List<Map<String, Object>> providerResources = thirdPartyResources(snapshot).stream()
                            .filter(candidate -> provider.equals(resourceProvider(candidate)))
                            .filter(this::isVideoResource).toList();
                    List<Map<String, Object>> candidates = selectTransferCandidates(providerResources);
                    List<String> candidateErrors = new ArrayList<>();
                    for (Map<String, Object> candidate : candidates) {
                        try {
                            transferOutcome = transferCandidate(movie, candidate);
                            requireConfirmedValid(transferOutcome.shareUrl(), resourceProvider(candidate));
                            newUrl = transferOutcome.shareUrl();
                            repairMode = "RETRANSFERRED";
                            break;
                        } catch (ShareCheckUnavailableException error) {
                            throw error;
                        } catch (Exception error) {
                            candidateErrors.add(firstText(stringValue(candidate.get("source_id")), "unknown")
                                    + ": " + safeText(error.getMessage()));
                        }
                    }
                    if (!hasText(newUrl)) {
                        skipped++;
                        item.put("repairStatus", "SKIPPED");
                        item.put("repairError", firstText(
                                candidateErrors.isEmpty() ? null : String.join("; ", candidateErrors),
                                reshareError,
                                "No reusable saved path or transferable GYING resource"));
                        continue;
                    }
                }

                // A repair changes the share only. Keep the owner's original name and visibility.
                String title = stringValue(original.get("title"));
                if (protectedPublication(local, original)) throw new SharedPublicationException();
                editOwnedRow(original, Map.of(
                        "sourceId", sourceId,
                        "typeCode", typeCode,
                        "mid", mid,
                        "title", title,
                        "panurl", newUrl,
                        "panpw", "XUNLEI".equalsIgnoreCase(provider)
                                ? Objects.toString(XunleiClient.extractShareCode(newUrl), "") : "BAIDU".equalsIgnoreCase(provider)
                                        ? Objects.toString(BaiduWebClient.extractShareCode(newUrl), "") : "",
                        "is", original.getOrDefault("login_visible", 0)));
                verifyPublishedUpdate(typeCode, mid, sourceId, newUrl);
                ResourceLink updated = local == null ? new ResourceLink() : local;
                applyRepairedLink(updated, item, movie, title, newUrl,
                        transferOutcome == null ? provider : transferOutcome.discovery().getProvider());
                if (!(updated.getId() == null ? resourceLinkService.save(updated) : resourceLinkService.updateById(updated))) {
                    throw new IllegalStateException("Repaired resource was not persisted");
                }
                recordVerifiedPublication(updated);
                if (transferOutcome != null) {
                    bindDiscoveryToResource(transferOutcome.discovery(), updated);
                }
                item.put("resourceId", updated.getId());
                item.put("localMovieId", updated.getMovieId());
                item.put("newUrl", newUrl);
                item.put("repairStatus", "REPAIRED");
                item.put("repairMode", repairMode);
                repaired++;
                if ("RESHARED".equals(repairMode)) {
                    reshared++;
                } else {
                    retransferred++;
                }
            } catch (SharedPublicationException shared) {
                skipped++;
                item.put("repairStatus", "SKIPPED");
                item.put("repairError", shared.getMessage());
            } catch (ShareCheckUnavailableException error) {
                unclear++;
                item.put("repairStatus", "CHECK_REQUIRED");
                item.put("repairError", safeText(error.getMessage()));
            } catch (Exception error) {
                failed++;
                item.put("repairStatus", "FAILED");
                item.put("repairError", safeText(error.getMessage()));
                if (errors.size() < 20) {
                    errors.add(firstText(stringValue(item.get("source_id")), "unknown") + ": "
                            + safeText(error.getMessage()));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", checked.get("checked"));
        result.put("invalid", checked.get("invalid"));
        result.put("repaired", repaired);
        result.put("reshared", reshared);
        result.put("retransferred", retransferred);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("unclear", unclear);
        result.put("items", items);
        result.put("errors", errors);
        if (checked.containsKey("requested")) {
            result.put("requested", checked.get("requested"));
            result.put("notFound", checked.get("notFound"));
        }
        return result;
    }

    private Set<String> normalizeSourceIds(List<String> sourceIds) {
        if (sourceIds == null || sourceIds.isEmpty()) {
            throw new IllegalArgumentException("At least one GYING resource id is required");
        }
        Set<String> normalized = sourceIds.stream()
                .map(this::requiredSourceId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (normalized.size() > 100) {
            throw new IllegalArgumentException("At most 100 GYING resource ids can be processed at once");
        }
        return normalized;
    }

    private String requiredSourceId(String value) {
        String sourceId = required(value, "GYING resource id");
        if (!sourceId.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("Invalid GYING resource id: " + sourceId);
        }
        return sourceId;
    }

    private ResourceLink transferAndPublishLocally(MovieMetadata movie, Map<String, Object> candidate) {
        return transferAndPublishLocally(movie, candidate, false);
    }

    private ResourceLink transferAndPublishLocally(MovieMetadata movie, Map<String, Object> candidate, boolean weekly) {
        TransferOutcome outcome = transferCandidate(movie, candidate, weekly);
        if (outcome.discovery() == null || !"DISK".equalsIgnoreCase(outcome.discovery().getResourceType())) {
            throw new IllegalStateException("Selected share contains metadata files only; no video resource to publish");
        }
        if (!weekly) requireConfirmedValid(outcome.shareUrl(), resourceProvider(candidate));
        ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(outcome.discovery().getId());
        if (publishResult.getFailed() > 0 || publishResult.getResourceIds().isEmpty()) {
            throw new IllegalStateException(firstText(
                    publishResult.getErrors().isEmpty() ? null : publishResult.getErrors().get(0),
                    "Local resource publish failed"));
        }
        return permanentResource(resourceLinkService.getById(publishResult.getResourceIds().get(0)));
    }

    private TransferOutcome transferCandidate(MovieMetadata movie, Map<String, Object> candidate) {
        return transferCandidate(movie, candidate, false);
    }

    private TransferOutcome transferCandidate(MovieMetadata movie, Map<String, Object> candidate, boolean weekly) {
        String originalUrl = required(stringValue(candidate.get("url")), "GYING source URL");
        String provider = resourceProvider(candidate);
        if (ResourceDiscoveryServiceImpl.isOriginalLinkSource(resourceSource(candidate))) {
            throw new IllegalStateException("ORIGINAL_LINK_NOT_TRANSFERABLE");
        }
        DriveTransferPolicy.requireAllowed(movie, provider);
        if (!resourceHubProperties.isDriveShareTransferEnabled(provider)) {
            throw new IllegalStateException("该网盘尚未接入或转存已关闭: " + provider);
        }
        if ("XUNLEI".equals(provider)) {
            if (xunleiTransferTaskService == null || xunleiTransferRunnerService == null) {
                throw new IllegalStateException("Xunlei transfer service unavailable");
            }
            return transferXunleiCandidate(movie, candidate, originalUrl);
        }
        if ("BAIDU".equals(provider)) return transferBaiduCandidate(movie, candidate, originalUrl);
        if (!"QUARK".equals(provider)) throw new IllegalStateException("Unsupported cloud drive provider");
        String urlHash = ResourceHubHashUtils.sha256(originalUrl);
        ResourceDiscoveryResult discovery = permanentDiscovery(discoveryResultService.getOne(
                new QueryWrapper<ResourceDiscoveryResult>()
                        .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .and(q -> q.isNull("source").or().ne("source", ResourceDiscoveryServiceImpl.ORIGINAL_LINK_SOURCE))
                        .eq("movie_id", movie.getId())
                        .eq("original_url_hash", urlHash)
                        .orderByDesc("updated_at")
                        .last("LIMIT 1"),
                false));
        LocalDateTime now = LocalDateTime.now();
        String title = buildResourceTitle(movie, stringValue(candidate.get("title")),
                stringValue(candidate.get("provider")));
        if (discovery == null) {
            discovery = new ResourceDiscoveryResult();
            discovery.setMovieId(movie.getId());
            discovery.setSource(resourceSource(candidate));
            discovery.setSourceRef(trim(stringValue(candidate.get("source_id")), 100));
            discovery.setOriginalUrl(originalUrl);
            discovery.setOriginalUrlHash(urlHash);
            discovery.setCreatedAt(now);
        }
        discovery.setTitle(trim(title, 255));
        discovery.setProvider(provider);
        discovery.setResourceType("DISK");
        discovery.setCode(trim(stringValue(candidate.get("code")), 50));
        discovery.setQuality(trim(extractQuality(title), 50));
        discovery.setConfidence(BigDecimal.valueOf(95));
        discovery.setStatus("DISCOVERED");
        discovery.setFailureReason(null);
        discovery.setUpdatedAt(now);
        if (discovery.getId() == null) {
            discoveryResultService.save(discovery);
        } else {
            discoveryResultService.updateById(discovery);
        }

        QuarkTransferTask transfer = transferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
        if (transfer == null) {
            transfer = new QuarkTransferTask();
            transfer.setDiscoveryResultId(discovery.getId());
            transfer.setMovieId(movie.getId());
            transfer.setOriginalUrl(originalUrl);
            transfer.setOriginalUrlHash(urlHash);
            transfer.setStatus("PENDING");
            transfer.setAttempts(0);
            transfer.setCreatedAt(now);
            transfer.setUpdatedAt(now);
            transferTaskService.save(transfer);
        }
        if (!hasText(transfer.getShareUrl())) {
            if (weekly) {
                // Do not register daily follow-ups for a weekly chart transfer.
                transfer.setRequestPayload("{\"origin\":\"GYING_WEEKLY_ONE_SHOT\"}");
                if (!transferTaskService.updateById(transfer)) {
                    throw new IllegalStateException("Weekly one-shot transfer policy was not persisted");
                }
            }
            QuarkTransferRunResult transferResult = transferRunnerService.submitOne(transfer.getId());
            if (transferResult.getFailed() > 0) {
                throw new IllegalStateException(firstText(
                        transferResult.getErrors().isEmpty() ? null : transferResult.getErrors().get(0),
                        "Quark transfer failed"));
            }
        }
        transfer = transferTaskService.getById(transfer.getId());
        if (transfer == null) {
            throw new IllegalStateException("Quark transfer task disappeared after submission");
        }
        String shareUrl = transfer.getShareUrl();
        if (!hasText(shareUrl)) {
            shareUrl = quarkShareService.ensureShareUrl(transfer);
        }
        if (!hasText(shareUrl)) {
            throw new IllegalStateException("Quark transfer did not create an own share URL");
        }
        return new TransferOutcome(discovery, transfer, shareUrl);
    }

    private TransferOutcome transferXunleiCandidate(MovieMetadata movie, Map<String, Object> candidate, String originalUrl) {
        originalUrl = XunleiClient.normalizeShareUrl(originalUrl, stringValue(candidate.get("code")));
        String urlHash = ResourceHubHashUtils.sha256(originalUrl);
        LocalDateTime now = LocalDateTime.now();
        ResourceDiscoveryResult discovery = permanentDiscovery(discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .and(q -> q.isNull("source").or().ne("source", ResourceDiscoveryServiceImpl.ORIGINAL_LINK_SOURCE))
                .eq("movie_id", movie.getId()).eq("original_url_hash", urlHash).orderByDesc("updated_at").last("LIMIT 1"), false));
        if (discovery == null) {
            discovery = new ResourceDiscoveryResult(); discovery.setMovieId(movie.getId()); discovery.setSource(resourceSource(candidate));
            discovery.setSourceRef(trim(stringValue(candidate.get("source_id")), 100)); discovery.setOriginalUrl(originalUrl);
            discovery.setOriginalUrlHash(urlHash); discovery.setCreatedAt(now);
        }
        discovery.setTitle(trim(buildResourceTitle(movie, stringValue(candidate.get("title")), "XUNLEI"), 255));
        discovery.setProvider("XUNLEI"); discovery.setResourceType("DISK"); discovery.setCode(trim(stringValue(candidate.get("code")), 50));
        discovery.setStatus("DISCOVERED"); discovery.setUpdatedAt(now);
        if (discovery.getId() == null) discoveryResultService.save(discovery); else discoveryResultService.updateById(discovery);
        XunleiTransferTask transfer = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("discovery_result_id", discovery.getId()).orderByDesc("updated_at").last("LIMIT 1"), false);
        if (transfer == null) {
            transfer = new XunleiTransferTask(); transfer.setDiscoveryResultId(discovery.getId()); transfer.setMovieId(movie.getId());
            transfer.setOriginalUrl(originalUrl); transfer.setOriginalUrlHash(urlHash); transfer.setStatus("PENDING"); transfer.setAttempts(0);
            transfer.setCreatedAt(now); transfer.setUpdatedAt(now); xunleiTransferTaskService.save(transfer);
        }
        if (!hasText(transfer.getShareUrl())) xunleiTransferRunnerService.submitOne(transfer.getId());
        transfer = xunleiTransferTaskService.getById(transfer.getId());
        if (transfer == null || !hasText(transfer.getShareUrl())) throw new IllegalStateException("Xunlei transfer succeeded without an own share URL");
        return new TransferOutcome(discovery, null, transfer.getShareUrl());
    }

    private TransferOutcome transferBaiduCandidate(MovieMetadata movie, Map<String, Object> candidate, String originalUrl) {
        if (baiduTransferTaskService == null || baiduTransferRunnerService == null || baiduWebClient == null) {
            throw new IllegalStateException("Baidu transfer service unavailable");
        }
        originalUrl = BaiduWebClient.normalizeShareUrl(originalUrl, stringValue(candidate.get("code")));
        String urlHash = ResourceHubHashUtils.sha256(originalUrl);
        LocalDateTime now = LocalDateTime.now();
        var discovery = permanentDiscovery(discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                .and(q -> q.isNull("source").or().ne("source", ResourceDiscoveryServiceImpl.ORIGINAL_LINK_SOURCE))
                .eq("movie_id", movie.getId()).eq("provider", "BAIDU").eq("original_url_hash", urlHash)
                .orderByDesc("updated_at").last("LIMIT 1"), false));
        if (discovery == null) {
            discovery = new ResourceDiscoveryResult(); discovery.setMovieId(movie.getId()); discovery.setSource(resourceSource(candidate));
            discovery.setSourceRef(trim(stringValue(candidate.get("source_id")), 100)); discovery.setOriginalUrl(originalUrl);
            discovery.setOriginalUrlHash(urlHash); discovery.setCreatedAt(now);
            discovery.setTitle(trim(buildResourceTitle(movie, stringValue(candidate.get("title")), "BAIDU"), 255));
            discovery.setProvider("BAIDU"); discovery.setResourceType("DISK");
            discovery.setCode(trim(stringValue(candidate.get("code")), 50)); discovery.setStatus("DISCOVERED");
            discovery.setUpdatedAt(now);
            if (!discoveryResultService.save(discovery)) throw new IllegalStateException("Baidu discovery not persisted");
        }
        var transfer = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                .eq("movie_id", movie.getId()).eq("original_url_hash", urlHash).last("LIMIT 1"), false);
        if (transfer == null) {
            transfer = new BaiduTransferTask(); transfer.setScopeKey(BaiduTemporaryScope.PERMANENT);
            transfer.setDiscoveryResultId(discovery.getId()); transfer.setMovieId(movie.getId());
            transfer.setOriginalUrl(originalUrl); transfer.setOriginalUrlHash(urlHash); transfer.setStatus("PENDING");
            transfer.setPhase("NEW"); transfer.setAttempts(0); transfer.setCreatedAt(now); transfer.setUpdatedAt(now);
            try {
                if (!baiduTransferTaskService.save(transfer)) throw new IllegalStateException("Baidu task not persisted");
            } catch (org.springframework.dao.DuplicateKeyException raced) {
                transfer = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                        .eq("movie_id", movie.getId()).eq("original_url_hash", urlHash).last("LIMIT 1"), false);
                if (!BaiduTemporaryScope.isPermanent(transfer)) throw raced;
            }
        }
        if (!BaiduTemporaryScope.isPermanent(transfer)) {
            throw new IllegalStateException("BAIDU_TEMPORARY_TASK_NOT_ARCHIVABLE");
        }
        var result = baiduTransferRunnerService.submitOne(transfer.getId());
        if (result.getFailed() > 0) throw new IllegalStateException("Baidu transfer requires review: "
                + (result.getErrors().isEmpty() ? "BAIDU_NOT_READY" : result.getErrors().get(0)));
        transfer = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>()
                .eq("scope_key", BaiduTemporaryScope.PERMANENT).eq("id", transfer.getId()), false);
        discovery = discoveryResultService.getById(discovery.getId());
        if (!BaiduTemporaryScope.isPermanent(transfer) || discovery == null
                || BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                || !"SUCCEEDED".equals(transfer.getStatus()) || !hasText(transfer.getShareUrl())
                || !baiduWebClient.validateOwnShare(transfer.getShareUrl())) {
            throw new IllegalStateException("Baidu own share is not ready");
        }
        return new TransferOutcome(discovery, null, transfer.getShareUrl());
    }

    private Map<String, Object> publishLocalResource(
            String typeCode,
            String siteMid,
            MovieMetadata movie,
            ResourceLink resource) {
        return publishLocalResource(typeCode, siteMid, movie, resource, false);
    }

    private Map<String, Object> publishLocalResource(String typeCode, String siteMid, MovieMetadata movie,
            ResourceLink resource, boolean once) {
        if (isTemporaryResource(resource)) {
            throw new IllegalStateException("BAIDU_TEMPORARY_RESOURCE_NOT_PUBLISHABLE");
        }
        if (GyingPublicationScope.shared(resourceLinkService, resource)) throw new SharedPublicationException();
        if (!once && !resourceHubProperties.isDriveGyingPublishEnabled(resource.getProvider())) {
            throw new IllegalStateException("该网盘 GYING 发布已关闭");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("resourceId", resource.getId());
        payload.put("typeCode", normalizeTypeCode(typeCode));
        payload.put("mid", required(siteMid, "GYING movie id"));
        payload.put("title", resourceName(movie, resource));
        payload.put("panurl", resource.getUrl());
        String provider = firstText(resource.getProvider(), "").toUpperCase(Locale.ROOT);
        payload.put("panpw", "XUNLEI".equals(provider)
                ? firstText(XunleiClient.extractShareCode(resource.getUrl()),
                        "ADMIN_MANUAL".equals(resource.getSource()) ? resource.getCode() : "", "")
                : firstText(resource.getCode(), ""));
        payload.put("is", 0);
        return gyingSourceClient.post("/publish", payload);
    }

    private boolean isTemporaryResource(ResourceLink resource) {
        return resource != null && BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(resource.getSource());
    }

    private ResourceLink permanentResource(ResourceLink resource) {
        return isTemporaryResource(resource) ? null : resource;
    }

    private ResourceDiscoveryResult permanentDiscovery(ResourceDiscoveryResult discovery) {
        return BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                || (discovery != null && ResourceDiscoveryServiceImpl.isOriginalLinkSource(discovery.getSource()))
                ? null : discovery;
    }

    private List<Map<String, Object>> thirdPartyResources(Map<String, Object> snapshot) {
        Set<String> ownUrls = new LinkedHashSet<>();
        Set<String> ownSourceIds = new LinkedHashSet<>();
        for (Map<String, Object> owned : mapList(snapshot.get("ownResources"))) {
            String url = normalizedUrl(stringValue(owned.get("url")));
            String sourceId = stringValue(owned.get("source_id"));
            if (hasText(url)) ownUrls.add(url);
            if (hasText(sourceId)) ownSourceIds.add(sourceId.trim());
        }
        return mapList(snapshot.get("resources")).stream()
                .filter(item -> !isOwnResource(item))
                .filter(item -> !ownUrls.contains(normalizedUrl(stringValue(item.get("url")))))
                .filter(item -> {
                    String sourceId = stringValue(item.get("source_id"));
                    return !hasText(sourceId) || !ownSourceIds.contains(sourceId.trim());
                })
                .toList();
    }

    private boolean isOwnResource(Map<String, Object> item) {
        Object value = item == null ? null : item.get("is_own");
        if (value instanceof Boolean owned) return owned;
        if (value instanceof Number owned) return owned.doubleValue() != 0;
        return value != null && Set.of("true", "1", "yes", "y", "on")
                .contains(String.valueOf(value).trim().toLowerCase(Locale.ROOT));
    }

    private List<Map<String, Object>> selectOriginalLinkCandidates(List<Map<String, Object>> resources) {
        return resources.stream()
                .filter(item -> !isOwnResource(item))
                .filter(item -> List.of("QUARK", "XUNLEI", "BAIDU").contains(resourceProvider(item)))
                .filter(item -> hasText(stringValue(item.get("url"))))
                .sorted((left, right) -> qualityScore(stringValue(right.get("title")))
                        - qualityScore(stringValue(left.get("title"))))
                .limit(300)
                .toList();
    }

    private List<Map<String, Object>> selectTransferCandidates(List<Map<String, Object>> resources) {
        List<Map<String, Object>> ordered = resources.stream()
                .filter(item -> !isOwnResource(item))
                .filter(item -> List.of("QUARK", "XUNLEI", "BAIDU").contains(resourceProvider(item)))
                .filter(item -> hasText(stringValue(item.get("url"))))
                .sorted((left, right) -> qualityScore(stringValue(right.get("title")))
                        - qualityScore(stringValue(left.get("title"))))
                .limit(20)
                .toList();
        Map<String, String> links = new LinkedHashMap<>();
        ordered.forEach(item -> links.put(stringValue(item.get("url")), resourceProvider(item)));
        Map<String, LinkCheckResult> checks;
        try {
            checks = panSouClient.checkLinksByProvider(links);
        } catch (Exception ignored) {
            checks = Map.of();
        }
        Map<String, LinkCheckResult> resolvedChecks = checks;
        return ordered.stream()
                .filter(item -> {
                    if ("XUNLEI".equals(resourceProvider(item))) {
                        return true;
                    }
                    LinkCheckResult check = resolvedChecks.get(stringValue(item.get("url")));
                    return check == null || !check.checked() || check.valid();
                })
                .limit(MAX_TRANSFER_CANDIDATES)
                .toList();
    }

    private ResourceLink findPublishableLocalResource(String movieId) {
        return findPublishableLocalResource(movieId, null);
    }

    private ResourceLink findPublishableLocalResource(String movieId, String preferredProvider) {
        QueryWrapper<ResourceLink> wrapper = new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("status", "ACTIVE")
                .eq("audit_status", 1)
                .eq("type", "DISK")
                .isNull("deleted_at")
                .and(condition -> condition.isNull("source").or().ne("source", "GYING"))
                .and(condition -> condition.isNull("link_status")
                        .or().in("link_status", List.of("NORMAL", "UNKNOWN")));
        if (hasText(preferredProvider)) {
            wrapper.eq("provider", preferredProvider.toUpperCase(Locale.ROOT));
        }
        return permanentResource(resourceLinkService.getOne(wrapper
                .last("ORDER BY CASE WHEN provider='QUARK' THEN 0 WHEN provider='XUNLEI' THEN 1 ELSE 2 END, updated_at DESC LIMIT 1"), false));
    }

    private ResourceLink findResourceBySourceIds(String movieId, List<String> sourceIds) {
        List<String> ids = sourceIds.stream().filter(this::hasText).toList();
        if (ids.isEmpty()) {
            return null;
        }
        return permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .in("source_ref", ids)
                .eq("status", "ACTIVE")
                .last("LIMIT 1"), false));
    }

    private ResourceLink findLocalPublishedResource(Map<String, Object> item) {
        String sourceId = stringValue(item.get("source_id"));
        if (hasText(sourceId)) {
            ResourceLink bySource = permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                    .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                    .eq("source_ref", sourceId)
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false));
            if (bySource != null) {
                return bySource;
            }
        }
        String url = stringValue(item.get("url"));
        return hasText(url) ? permanentResource(resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("url", url)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false)) : null;
    }

    private QuarkTransferTask findRepairTransfer(ResourceLink local, Map<String, Object> item) {
        String url = stringValue(item.get("url"));
        if (hasText(url)) {
            QuarkTransferTask byUrl = transferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                    .eq("share_url", url)
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (byUrl != null && hasText(byUrl.getSavedPath())) {
                return byUrl;
            }
        }
        if (local == null || !hasText(local.getMovieId())) {
            return null;
        }
        return transferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", local.getMovieId())
                .isNotNull("saved_path")
                .in("status", List.of("SUBMITTED", "FAILED"))
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private XunleiTransferTask findRepairXunleiTransfer(ResourceLink local, Map<String, Object> item) {
        String url = stringValue(item.get("url"));
        if (hasText(url)) {
            XunleiTransferTask byUrl = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                    .eq("share_url", url).orderByDesc("updated_at").last("LIMIT 1"), false);
            if (byUrl != null && hasText(byUrl.getSavedPath())) return byUrl;
        }
        if (local == null || !hasText(local.getMovieId())) return null;
        return xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("movie_id", local.getMovieId()).isNotNull("saved_path")
                .in("status", List.of("SUBMITTED", "FAILED", "WAITING_SHARE"))
                .orderByDesc("updated_at").last("LIMIT 1"), false);
    }

    private String ownResourceState(List<Map<String, Object>> ownResources) {
        Map<String, String> links = new LinkedHashMap<>();
        for (Map<String, Object> item : ownResources) {
            String url = stringValue(item.get("url"));
            if (hasText(url)) links.putIfAbsent(url, firstText(stringValue(item.get("provider")), "QUARK"));
        }
        if (links.isEmpty()) return "ALREADY_PUBLISHED_CHECK_REQUIRED";
        try {
            Map<String, LinkCheckResult> checks = checkShareLinks(ownResources);
            if (checks.values().stream().anyMatch(check -> check != null && check.checked() && check.valid())) {
                return "ALREADY_PUBLISHED";
            }
            if (checks.values().stream().anyMatch(check -> check != null && check.checked() && !check.valid())) {
                return "ALREADY_PUBLISHED_NEEDS_REPAIR";
            }
            return "ALREADY_PUBLISHED_CHECK_REQUIRED";
        } catch (Exception ignored) {
            return "ALREADY_PUBLISHED_CHECK_REQUIRED";
        }
    }

    private void applyRepairedLink(
            ResourceLink link,
            Map<String, Object> item,
            MovieMetadata movie,
            String title,
            String newUrl,
            String provider) {
        LocalDateTime now = LocalDateTime.now();
        boolean creating = link.getId() == null;
        if (creating || !hasText(link.getMovieId())) {
            link.setMovieId(movie == null
                    ? required(stringValue(item.get("mid")), "movie id")
                    : movie.getId());
        }
        ResourceDiscoveryResult naming = new ResourceDiscoveryResult();
        naming.setTitle(firstText(title, stringValue(item.get("title")), "GYING Resource"));
        naming.setQuality(firstText(link.getQuality(), stringValue(item.get("quality"))));
        naming.setSubtitle(firstText(link.getSubtitle(), stringValue(item.get("subtitle"))));
        naming.setVersionNote(String.join(" ", Objects.toString(item.get("title"), ""),
                Objects.toString(link.getVersionNote(), "")));
        link.setName(trim(movie == null || !Integer.valueOf(1).equals(item.get("bind_count"))
                || GyingPublicationScope.collectionTitle(naming.getTitle())
                ? naming.getTitle() : ResourceNamingUtils.resourceName(movie, naming), 255));
        link.setType("DISK");
        link.setProvider(firstText(provider, "QUARK").toUpperCase(Locale.ROOT));
        link.setUrl(newUrl);
        link.setUrlHash(ResourceHubHashUtils.sha256(newUrl));
        link.setCode("XUNLEI".equalsIgnoreCase(provider)
                ? XunleiClient.extractShareCode(newUrl) : "BAIDU".equalsIgnoreCase(provider)
                    ? BaiduWebClient.extractShareCode(newUrl) : null);
        link.setAuditStatus(1);
        link.setStatus("ACTIVE");
        link.setLinkStatus("NORMAL");
        link.setReportCount(0);
        link.setSource("GYING_PUBLISHED");
        link.setSourceRef(trim(stringValue(item.get("source_id")), 100));
        link.setSourceUrl("https://www.xn--wcv59z.com/" + normalizeTypeCode(stringValue(item.get("type_code")))
                + "/" + required(stringValue(item.get("mid")), "GYING movie id"));
        link.setAutoCollected(true);
        link.setValidatedAt(now);
        link.setLastCheckError(null);
        link.setQuality(trim(extractQuality(link.getName()), 50));
        link.setUpdatedAt(now);
        link.setDeletedAt(null);
        if (creating) {
            link.setCreatedAt(now);
        }
    }

    private MovieMetadata ingestSiteMovie(Map<String, Object> item, Map<String, Object> snapshot) {
        String typeCode = normalizeTypeCode(stringValue(item.get("type_code")));
        String mid = required(stringValue(item.get("mid")), "GYING movie id");
        MovieMetadata movie = resolveLocalMovie(
                typeCode,
                mid,
                firstText(stringValue(snapshot.get("title")), stringValue(item.get("movie_title"))),
                integerValue(snapshot.get("year")));
        String targetMovieId = movie == null ? mid : movie.getId();
        gyingSourceClient.post("/ingest", Map.of(
                "typeCode", typeCode,
                "mid", mid,
                "targetMovieId", targetMovieId,
                "uploadPoster", true));
        MovieMetadata saved = movieService.getById(targetMovieId);
        if (saved == null) {
            throw new IllegalStateException("Movie was not saved after GYING ingest: " + targetMovieId);
        }
        return saved;
    }

    private void requireConfirmedValid(String url, String provider) {
        String safeUrl = required(url, "new cloud share URL");
        String safeProvider = firstText(provider, "QUARK").toUpperCase(Locale.ROOT);
        if ("BAIDU".equals(safeProvider)) {
            if (baiduWebClient == null || !baiduWebClient.validateOwnShare(safeUrl)) {
                throw new ShareCheckUnavailableException("BAIDU_SHARE_UNAVAILABLE");
            }
            return;
        }
        LinkCheckResult check = checkShareLinks(List.of(Map.of("url", safeUrl, "provider", safeProvider))).get(safeUrl);
        if (check == null || !check.checked()) {
            throw new ShareCheckUnavailableException("Unable to confirm new " + safeProvider + " share: "
                    + (check == null ? "missing link check result" : safeText(check.message())));
        }
        if (!check.valid()) {
            throw new IllegalStateException("New " + safeProvider + " share is invalid: " + safeText(check.message()));
        }
    }

    private static class ShareCheckUnavailableException extends IllegalStateException {
        ShareCheckUnavailableException(String message) { super(message); }
    }

    private void verifyPublishedUpdate(String typeCode, String mid, String sourceId, String expectedUrl) {
        Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + typeCode + "/" + mid);
        boolean matched = mapList(snapshot.get("ownResources")).stream()
                .anyMatch(item -> sourceId.equals(stringValue(item.get("source_id")))
                        && normalizedUrl(expectedUrl).equals(normalizedUrl(stringValue(item.get("url")))));
        if (!matched) {
            throw new IllegalStateException("GYING update could not be verified for source " + sourceId);
        }
    }

    private void bindDiscoveryToResource(ResourceDiscoveryResult discovery, ResourceLink resource) {
        discovery.setResourceLinkId(resource.getId());
        discovery.setShareUrl(resource.getUrl());
        discovery.setShareUrlHash(resource.getUrlHash());
        discovery.setStatus("SAVED");
        discovery.setFailureReason(null);
        discovery.setUpdatedAt(LocalDateTime.now());
        discoveryResultService.updateById(discovery);
    }

    private void enrichCandidate(Map<String, Object> item) {
        MovieMetadata movie = resolveLocalMovie(
                stringValue(item.get("typeCode")),
                stringValue(item.get("mid")),
                stringValue(item.get("title")),
                integerValue(item.get("year")));
        enrichCandidate(item, movie);
    }

    private void enrichCandidate(Map<String, Object> item, MovieMetadata movie) {
        item.put("localMovie", movie != null);
        item.put("localMovieId", movie == null ? null : movie.getId());
        item.put("resourceStatus", movie == null ? null : movie.getResourceStatus());
        item.put("activeResourceCount", movie == null ? 0 : activeResourceCount(movie.getId()));
    }

    private MovieMetadata resolveLocalMovie(String typeCode, String mid, String title, Integer year) {
        String normalizedType = normalizeTypeCode(typeCode);
        if (hasText(mid)) {
            MovieSourceIdentity identity = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                    .eq("source", "GYING")
                    .eq("source_type", normalizedType)
                    .eq("external_id", mid)
                    .apply("BINARY external_id = BINARY {0}", mid)
                    .in("match_status", List.of("AUTO", "CONFIRMED"))
                    .orderByDesc("confidence")
                    .last("LIMIT 1"), false);
            if (identity != null) {
                MovieMetadata mapped = movieService.getById(identity.getMovieId());
                if (mapped != null && mapped.getDeletedAt() == null && !"DELETED".equalsIgnoreCase(mapped.getStatus())) {
                    return mapped;
                }
            }
        }
        MovieMetadata byId = hasText(mid) ? movieService.getById(mid) : null;
        if (byId != null && mid.equals(byId.getId()) && byId.getDeletedAt() == null && !"DELETED".equalsIgnoreCase(byId.getStatus())) {
            return byId;
        }
        if (!hasText(title)) {
            return null;
        }
        SeasonSearchUtils.SeasonQuery parsed = SeasonSearchUtils.parse(title);
        String baseTitle = parsed == null ? title : parsed.baseTitle();
        List<MovieMetadata> candidates = movieService.list(new QueryWrapper<MovieMetadata>()
                .ne("status", "DELETED")
                .and(query -> query.eq("title_cn", title)
                        .or().eq("title_en", title)
                        .or().eq("series_name", title)
                        .or().eq("title_cn", baseTitle)
                        .or().eq("title_en", baseTitle)
                        .or().eq("series_name", baseTitle)
                        .or().like("aliases", title)
                        .or().like("aliases", baseTitle))
                .last("LIMIT 30"));
        GyingMetadataMatcher.SourceMetadata source = new GyingMetadataMatcher.SourceMetadata(
                normalizedType, title, year, parsed == null ? null : parsed.season(), List.of(), List.of());
        List<ScoredMovie> scored = candidates.stream()
                .map(movie -> new ScoredMovie(movie, GyingMetadataMatcher.score(movie, source)))
                .filter(item -> item.evidence().autoMatch())
                .sorted((left, right) -> Integer.compare(right.evidence().score(), left.evidence().score()))
                .toList();
        if (scored.isEmpty()) {
            return null;
        }
        if (scored.size() > 1
                && scored.get(0).evidence().score() - scored.get(1).evidence().score() < 10) {
            return null;
        }
        return scored.get(0).movie();
    }

    private GyingMetadataMatcher.SourceMetadata sourceMetadata(String typeCode, Map<String, Object> snapshot) {
        return new GyingMetadataMatcher.SourceMetadata(
                typeCode,
                stringValue(snapshot.get("title")),
                integerValue(snapshot.get("year")),
                "mv".equalsIgnoreCase(typeCode) ? null : integerValue(snapshot.get("season")),
                stringList(snapshot.get("directors")),
                stringList(snapshot.get("actors")));
    }

    private MovieMetadata findSeriesTemplate(GyingMetadataMatcher.SourceMetadata source) {
        if (source.season() == null || source.season() <= 1 || !hasText(source.title())) {
            return null;
        }
        String baseTitle = SeasonSearchUtils.baseTitle(source.title());
        return movieService.list(new QueryWrapper<MovieMetadata>()
                        .ne("status", "DELETED")
                        .isNotNull("tmdb_id")
                        .and(query -> query.eq("series_name", baseTitle)
                                .or().eq("title_cn", baseTitle)
                                .or().eq("title_en", baseTitle)
                                .or().like("aliases", baseTitle))
                        .last("LIMIT 20"))
                .stream()
                .filter(movie -> "tv".equals(movie.getTmdbType()))
                .filter(movie -> GyingMetadataMatcher.typeCompatible(movie.getCategory(), source.typeCode()))
                .filter(movie -> MovieTitleMatcher.isExactMatch(movie, baseTitle))
                .sorted(Comparator.comparing(movie -> movie.getSeason() == null ? 999 : movie.getSeason()))
                .findFirst()
                .orElse(null);
    }

    private String seasonMovieId(MovieMetadata template, Integer season) {
        String value = template.getTmdbId() != null
                ? "tmdb_" + firstText(template.getTmdbType(), "tv") + "_" + template.getTmdbId() + "_s" + season
                : template.getId() + "_s" + season;
        return value.length() <= 64 ? value : value.substring(0, 64);
    }

    private static boolean isUpstreamUnavailable(Throwable error) {
        Set<Throwable> seen = new LinkedHashSet<>();
        for (Throwable current = error; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof ResponseStatusException status && status.getStatusCode().value() == 503) {
                return true;
            }
            if (current instanceof ResourceAccessException) {
                return true;
            }
            if (current instanceof RestClientResponseException response) {
                int code = response.getStatusCode().value();
                if (code >= 500 || code == 429 || code == 401 || code == 403) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, Object> skippedForUnavailableSource(String movieId, String reason) {
        Map<String, Object> skipped = new LinkedHashMap<>();
        skipped.put("movieId", movieId);
        skipped.put("source", "GYING");
        skipped.put("status", "SKIPPED");
        skipped.put("skipped", true);
        skipped.put("reason", reason);
        return skipped;
    }

    private static Map<String, Object> skippedSeasonItem(Map<String, Object> season, String reason) {
        Map<String, Object> item = new LinkedHashMap<>(season);
        item.put("status", "SKIPPED");
        item.put("reason", reason);
        return item;
    }

    /** Automatic TMDB follow-up only: exact anchors, aggregate uniqueness, and search-only discovery. */
    public MovieSourceIdentity resolveTmdbUpdateGyingIdentity(String movieId) {
        MovieMetadata movie = movieService.getById(required(movieId, "local movie id"));
        if (!strictAutomaticMovie(movie)) throw new IllegalStateException("GYING_STRICT_LOCAL_METADATA_REQUIRED");
        List<MovieSourceIdentity> known = sourceIdentityService.list(new QueryWrapper<MovieSourceIdentity>()
                .eq("movie_id", movieId).eq("source", "GYING").in("match_status", List.of("AUTO", "CONFIRMED")));
        if (!known.isEmpty()) {
            if (known.size() != 1 || !strictAutomaticIdentity(movie, known.get(0)))
                throw new IllegalStateException("GYING_STRICT_IDENTITY_REVIEW_REQUIRED");
            MovieSourceIdentity identity = known.get(0);
            Map<String, Object> snapshot = gyingSourceClient.get("/movie/" + identity.getSourceType() + "/" + identity.getExternalId());
            if (snapshot == null || !identity.getExternalId().equals(snapshot.get("mid"))
                    || !identity.getSourceType().equals(snapshot.get("typeCode")))
                throw new IllegalStateException("GYING_STRICT_DETAIL_IDENTITY_CHANGED");
            if (!strictAutomaticCandidate(movie, snapshot, identity.getSourceType()) || !strictAutomaticCanonical(movie, snapshot))
                throw new IllegalStateException("GYING_STRICT_DETAIL_REVIEW_REQUIRED");
            return identity;
        }
        LinkedHashSet<String> queries = new LinkedHashSet<>();
        for (String title : new String[] {movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()})
            if (hasText(title)) queries.add(title.trim());
        Map<String, Map<String, Object>> matches = new LinkedHashMap<>();
        for (String type : gyingTypeCodes(movie)) {
            for (String query : queries) {
                Map<String, Object> response = gyingSourceClient.get("/search", Map.of("q", query, "typeCode", type, "mode", 3, "limit", 20));
                if (response == null || !(response.get("items") instanceof List<?> items))
                    throw new IllegalStateException("GYING_SEARCH_RESPONSE_INVALID");
                for (Object raw : items) {
                    if (!(raw instanceof Map<?, ?>)) throw new IllegalStateException("GYING_SEARCH_ITEM_INVALID");
                    @SuppressWarnings("unchecked") Map<String, Object> candidate = (Map<String, Object>) raw;
                    if (!strictAutomaticCandidate(movie, candidate, type)) continue;
                    String key = type + "/" + candidate.get("mid");
                    Map<String, Object> previous = matches.putIfAbsent(key, candidate);
                    if (previous != null && (!Objects.equals(previous.get("year"), candidate.get("year"))
                            || !Objects.equals(previous.get("season"), candidate.get("season"))))
                        throw new IllegalStateException("GYING_SEARCH_METADATA_CONFLICT");
                }
            }
        }
        if (matches.isEmpty()) throw new IllegalStateException("GYING_NO_STRICT_MATCH");
        if (matches.size() != 1) throw new IllegalStateException("GYING_AMBIGUOUS_STRICT_MATCH");
        Map<String, Object> candidate = matches.values().iterator().next();
        if (!strictAutomaticCanonical(movie, candidate)) throw new IllegalStateException("GYING_CANONICAL_REVIEW_REQUIRED");
        String type = (String) candidate.get("typeCode");
        String mid = (String) candidate.get("mid");
        MovieSourceIdentity saved = saveIdentity(movie.getId(), "GYING", type, mid,
                "mv".equals(type) ? 0 : strictAutomaticInteger(candidate.get("season")), 100,
                "TMDB_UPDATE_EXACT_SEARCH", "AUTO", List.of("EXACT_TITLE", "EXACT_TYPE", "EXACT_YEAR", "EXACT_SEASON", "UNIQUE_MID", "CANONICAL"));
        if (saved.getId() == null) throw new IllegalStateException("GYING_IDENTITY_NOT_PERSISTED");
        MovieSourceIdentity persisted = sourceIdentityService.getById(saved.getId());
        if (!strictAutomaticIdentity(movie, persisted) || !type.equals(persisted.getSourceType()) || !mid.equals(persisted.getExternalId()))
            throw new IllegalStateException("GYING_IDENTITY_ACK_INVALID");
        return persisted;
    }

    private boolean strictAutomaticMovie(MovieMetadata movie) {
        return movie != null && hasText(movie.getId()) && movie.getDeletedAt() == null && "ACTIVE".equals(movie.getStatus())
                && movie.getTmdbId() != null && movie.getTmdbId() > 0 && movie.getTmdbLastSyncAt() != null
                && movie.getYear() != null && movie.getYear() >= 1801 && movie.getYear() <= LocalDateTime.now().getYear() + 5
                && (("movie".equals(movie.getTmdbType()) && "mv".equals(movie.getCategory()))
                    || ("tv".equals(movie.getTmdbType()) && Set.of("tv", "ac").contains(Objects.toString(movie.getCategory(), ""))
                        && GyingMetadataMatcher.validSeason(movie.getSeason()) != null));
    }

    private boolean strictAutomaticIdentity(MovieMetadata movie, MovieSourceIdentity identity) {
        if (identity == null || identity.getId() == null || !movie.getId().equals(identity.getMovieId())
                || !"GYING".equals(identity.getSource()) || !Set.of("AUTO", "CONFIRMED").contains(Objects.toString(identity.getMatchStatus(), ""))
                || !gyingTypeCodes(movie).contains(identity.getSourceType()) || identity.getExternalId() == null
                || !identity.getExternalId().matches("[A-Za-z0-9]{1,100}")
                || !Objects.equals("mv".equals(identity.getSourceType()) ? 0 : movie.getSeason(), identity.getSeason())) return false;
        List<MovieSourceIdentity> owners = sourceIdentityService.list(new QueryWrapper<MovieSourceIdentity>()
                .eq("source", "GYING").eq("external_id", identity.getExternalId())
                .apply("BINARY external_id = BINARY {0}", identity.getExternalId())
                .eq("season", identity.getSeason()).in("match_status", List.of("AUTO", "CONFIRMED")));
        return owners.size() == 1 && Objects.equals(identity.getId(), owners.get(0).getId())
                && movie.getId().equals(owners.get(0).getMovieId()) && identity.getSourceType().equals(owners.get(0).getSourceType())
                && "GYING".equals(owners.get(0).getSource()) && identity.getExternalId().equals(owners.get(0).getExternalId())
                && Objects.equals(identity.getSeason(), owners.get(0).getSeason())
                && Set.of("AUTO", "CONFIRMED").contains(Objects.toString(owners.get(0).getMatchStatus(), ""));
    }

    private Integer strictAutomaticInteger(Object value) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) return null;
        long number = ((Number) value).longValue();
        return number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE ? (int) number : null;
    }

    private boolean strictAutomaticCandidate(MovieMetadata movie, Map<String, Object> candidate, String requestedType) {
        Integer year = strictAutomaticInteger(candidate.get("year"));
        Integer season = strictAutomaticInteger(candidate.get("season"));
        return requestedType.equals(candidate.get("typeCode")) && gyingTypeCodes(movie).contains(requestedType)
                && candidate.get("mid") instanceof String mid && mid.matches("[A-Za-z0-9]{1,100}")
                && candidate.get("title") instanceof String title && MovieTitleMatcher.isExactMatch(movie, title)
                && year != null && year.equals(movie.getYear())
                && ("mv".equals(requestedType) ? true
                    : season != null && season >= 1 && season <= 99 && season.equals(movie.getSeason()));
    }

    /** Recheck all canonical owners using the same exact anchors before creating any binding. */
    private String strictAutomaticNormalizedTitle(String value) {
        return value.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]+", "");
    }

    private boolean strictAutomaticCanonical(MovieMetadata movie, Map<String, Object> candidate) {
        String mid = (String) candidate.get("mid");
        String type = (String) candidate.get("typeCode");
        int season = "mv".equals(type) ? 0 : strictAutomaticInteger(candidate.get("season"));
        List<MovieSourceIdentity> owners = sourceIdentityService.list(new QueryWrapper<MovieSourceIdentity>()
                .eq("source", "GYING").eq("external_id", mid).apply("BINARY external_id = BINARY {0}", mid).eq("season", season));
        if (owners.stream().anyMatch(owner -> !movie.getId().equals(owner.getMovieId()) || !type.equals(owner.getSourceType())
                || !"GYING".equals(owner.getSource()) || !mid.equals(owner.getExternalId()) || !Objects.equals(season, owner.getSeason()))) return false;
        MovieMetadata byId = movieService.getById(mid);
        if (byId != null && !movie.getId().equals(byId.getId())) return false;
        String title = (String) candidate.get("title");
        SeasonSearchUtils.SeasonQuery parsed = SeasonSearchUtils.parse(title);
        String base = parsed == null ? title : parsed.baseTitle();
        String normalized = strictAutomaticNormalizedTitle(title);
        String normalizedBase = strictAutomaticNormalizedTitle(base);
        String normalizeSql = "LOWER(REGEXP_REPLACE(COALESCE(%s,''), '[[:space:][:punct:]，。！？、：；（）《》【】「」『』·]+', ''))";
        List<MovieMetadata> local = movieService.list(new QueryWrapper<MovieMetadata>().eq("status", "ACTIVE").isNull("deleted_at")
                .eq("year", movie.getYear()).in("category", gyingTypeCodes(movie))
                .and(q -> q.apply(normalizeSql.formatted("title_cn") + " IN ({0},{1})", normalized, normalizedBase)
                        .or().apply(normalizeSql.formatted("title_en") + " IN ({0},{1})", normalized, normalizedBase)
                        .or().apply(normalizeSql.formatted("series_name") + " IN ({0},{1})", normalized, normalizedBase)
                        .or().apply(normalizeSql.formatted("aliases") + " LIKE {0}", "%" + normalized + "%")
                        .or().apply(normalizeSql.formatted("aliases") + " LIKE {0}", "%" + normalizedBase + "%")).last("LIMIT 31"));
        if (local.size() > 30) return false;
        List<MovieMetadata> exact = local.stream().filter(item -> item != null && item.getDeletedAt() == null && "ACTIVE".equals(item.getStatus()))
                .filter(item -> strictAutomaticCandidate(item, candidate, type)).toList();
        return exact.size() == 1 && movie.getId().equals(exact.get(0).getId());
    }

    private MovieSourceIdentity findGyingIdentity(String movieId) {
        return sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                .eq("movie_id", movieId)
                .eq("source", "GYING")
                .in("match_status", List.of("AUTO", "CONFIRMED"))
                .orderByDesc("confidence")
                .last("LIMIT 1"), false);
    }

    private MovieSourceIdentity discoverGyingIdentity(MovieMetadata movie, int maxPages) {
        List<String> typeCodes = gyingTypeCodes(movie);
        MovieSourceIdentity searched = discoverGyingIdentityBySearch(movie, typeCodes);
        if (searched != null) {
            return searched;
        }
        if (maxPages <= 0) return null;
        int pages = Math.min(Math.max(maxPages, 1), 50);
        for (String typeCode : typeCodes) {
            for (int page = 1; page <= pages; page++) {
                List<Map<String, Object>> candidates = fetchCatalogCandidates(
                        typeCode, "score", page, 60);
                if (candidates.isEmpty()) {
                    break;
                }
                for (Map<String, Object> candidate : candidates) {
                    GyingMetadataMatcher.SourceMetadata source = new GyingMetadataMatcher.SourceMetadata(
                            typeCode,
                            stringValue(candidate.get("title")),
                            integerValue(candidate.get("year")),
                            integerValue(candidate.get("season")),
                            List.of(),
                            List.of());
                    GyingMetadataMatcher.MatchEvidence evidence = GyingMetadataMatcher.score(movie, source);
                    if (!evidence.autoMatch()) {
                        continue;
                    }
                    MovieMetadata resolved = resolveLocalMovie(
                            typeCode,
                            stringValue(candidate.get("mid")),
                            source.title(),
                            source.year());
                    if (resolved == null || !movie.getId().equals(resolved.getId())) {
                        continue;
                    }
                    MovieSourceIdentity identity = saveIdentity(
                            movie.getId(),
                            "GYING",
                            typeCode,
                            required(stringValue(candidate.get("mid")), "GYING movie id"),
                            source.season(),
                            evidence.score(),
                            "STRICT_CATALOG_METADATA",
                            "AUTO",
                            evidence.reasons());
                    if (movie.getTmdbId() != null && hasText(movie.getTmdbType())) {
                        saveIdentity(
                                movie.getId(),
                                "TMDB",
                                movie.getTmdbType(),
                                String.valueOf(movie.getTmdbId()),
                                movie.getSeason(),
                                100,
                                "LOCAL_TMDB_FIELDS",
                                "CONFIRMED",
                                List.of("TMDB_ID"));
                    }
                    return identity;
                }
            }
        }
        return null;
    }

    private List<String> gyingTypeCodes(MovieMetadata movie) {
        String category = movie == null || !hasText(movie.getCategory())
                ? ""
                : movie.getCategory().trim().toLowerCase(Locale.ROOT);
        return switch (category) {
            case "mv" -> List.of("mv");
            case "tv" -> List.of("tv", "ac");
            case "ac" -> List.of("ac", "tv");
            default -> List.of();
        };
    }

    private String gyingMovieId(String typeCode, String mid) {
        String value = "gying_" + normalizeTypeCode(typeCode) + "_" + required(mid, "GYING movie id");
        return value.length() <= 64 ? value : value.substring(0, 64);
    }

    private MovieSourceIdentity discoverGyingIdentityBySearch(
            MovieMetadata movie, List<String> typeCodes) {
        LinkedHashSet<String> queries = new LinkedHashSet<>();
        if (movie != null) {
            if (hasText(movie.getSeriesName())) queries.add(movie.getSeriesName().trim());
            if (hasText(movie.getTitleCn())) queries.add(movie.getTitleCn().trim());
            if (hasText(movie.getTitleEn())) queries.add(movie.getTitleEn().trim());
            if (hasText(movie.getSeriesName())) queries.add(movie.getSeriesName().trim());
        }
        for (String typeCode : typeCodes) {
            for (String query : queries) {
                Map<String, Object> response = gyingSourceClient.get("/search", Map.of(
                        "q", query,
                        "typeCode", typeCode,
                        "mode", 3,
                        "limit", 20));
                List<ScoredSource> scored = mapList(
                                response == null ? null : response.get("items")).stream()
                        .map(candidate -> {
                            GyingMetadataMatcher.SourceMetadata source =
                                    new GyingMetadataMatcher.SourceMetadata(
                                            typeCode,
                                            stringValue(candidate.get("title")),
                                            integerValue(candidate.get("year")),
                                            "mv".equals(typeCode)
                                                    ? null
                                                    : integerValue(candidate.get("season")),
                                            stringList(candidate.get("directors")),
                                            stringList(candidate.get("actors")));
                            return new ScoredSource(
                                    candidate,
                                    source,
                                    GyingMetadataMatcher.score(movie, source));
                        })
                        .filter(candidate -> candidate.evidence().autoMatch())
                        .sorted((left, right) -> Integer.compare(
                                right.evidence().score(), left.evidence().score()))
                        .toList();
                if (scored.isEmpty()) {
                    continue;
                }
                if (scored.size() > 1
                        && scored.get(0).evidence().score() - scored.get(1).evidence().score() < 10) {
                    continue;
                }

                ScoredSource best = scored.get(0);
                String mid = required(
                        stringValue(best.candidate().get("mid")), "GYING movie id");
                MovieMetadata resolved = resolveLocalMovie(
                        typeCode, mid, best.source().title(), best.source().year());
                if (resolved == null || !movie.getId().equals(resolved.getId())) {
                    continue;
                }
                MovieSourceIdentity identity = saveIdentity(
                        movie.getId(),
                        "GYING",
                        typeCode,
                        mid,
                        best.source().season(),
                        best.evidence().score(),
                        "STRICT_SEARCH_METADATA",
                        "AUTO",
                        best.evidence().reasons());
                saveLocalTmdbIdentity(movie);
                return identity;
            }
        }
        return null;
    }

    private void saveLocalTmdbIdentity(MovieMetadata movie) {
        if (movie != null && movie.getTmdbId() != null && hasText(movie.getTmdbType())) {
            saveIdentity(
                    movie.getId(),
                    "TMDB",
                    movie.getTmdbType(),
                    String.valueOf(movie.getTmdbId()),
                    movie.getSeason(),
                    100,
                    "LOCAL_TMDB_FIELDS",
                    "CONFIRMED",
                    List.of("TMDB_ID"));
        }
    }

    private void bindSourceIdentities(
            MovieMetadata movie,
            String typeCode,
            String mid,
            GyingMetadataMatcher.SourceMetadata source) {
        GyingMetadataMatcher.MatchEvidence evidence = GyingMetadataMatcher.score(movie, source);
        saveIdentity(movie.getId(), "GYING", typeCode, mid, source.season(),
                evidence.autoMatch() ? evidence.score() : 100,
                evidence.autoMatch() ? "STRICT_METADATA" : "INGEST_TARGET",
                evidence.autoMatch() ? "AUTO" : "CONFIRMED",
                evidence.reasons());
        if (movie.getTmdbId() != null && hasText(movie.getTmdbType())) {
            saveIdentity(movie.getId(), "TMDB", movie.getTmdbType(), String.valueOf(movie.getTmdbId()),
                    movie.getSeason(), 100, "LOCAL_TMDB_FIELDS", "CONFIRMED", List.of("TMDB_ID"));
        }
    }

    private MovieSourceIdentity saveIdentity(
            String movieId, String source, String sourceType, String externalId, Integer season,
            int confidence, String method, String status, List<String> reasons) {
        int safeSeason = isMovieIdentity(source, sourceType)
                || season == null ? 0 : season;
        MovieSourceIdentity identity = sourceIdentityService.getOne(new QueryWrapper<MovieSourceIdentity>()
                .eq("source", source)
                .eq("source_type", sourceType)
                .eq("external_id", externalId)
                .apply("BINARY external_id = BINARY {0}", externalId)
                .eq("season", safeSeason)
                .last("LIMIT 1"), false);
        LocalDateTime now = LocalDateTime.now();
        if (identity != null && !externalId.equals(identity.getExternalId())) {
            throw new IllegalStateException("Case-sensitive source identity collision requires migration");
        }
        if (identity != null && identity.getMovieId() != null && !movieId.equals(identity.getMovieId())) {
            throw new IllegalStateException("Source identity belongs to another canonical movie");
        }
        if (identity == null) {
            identity = new MovieSourceIdentity();
            identity.setCreatedAt(now);
        }
        identity.setMovieId(movieId);
        identity.setSource(source);
        identity.setSourceType(sourceType);
        identity.setExternalId(externalId);
        identity.setSeason(safeSeason);
        identity.setConfidence(BigDecimal.valueOf(confidence));
        identity.setMatchMethod(method);
        identity.setMatchStatus(status);
        ObjectNode evidence = catalogEvidence(identity);
        evidence.put("score", confidence);
        evidence.put("reasons", String.join(",", reasons));
        identity.setEvidenceJson(evidence.toString());
        identity.setUpdatedAt(now);
        if (!(identity.getId() == null ? sourceIdentityService.save(identity) : sourceIdentityService.updateById(identity))) {
            throw new IllegalStateException("Source identity was not persisted");
        }
        return identity;
    }

    private boolean isMovieIdentity(String source, String sourceType) {
        return ("GYING".equalsIgnoreCase(source) && "mv".equalsIgnoreCase(sourceType))
                || ("TMDB".equalsIgnoreCase(source) && "movie".equalsIgnoreCase(sourceType));
    }

    private List<String> stringList(Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().map(this::stringValue).filter(this::hasText).toList();
    }
    private long activeResourceCount(String movieId) {
        return resourceLinkService.count(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("status", "ACTIVE")
                .isNull("deleted_at"));
    }

    private void markMovieAvailable(MovieMetadata movie) {
        updateMovieResourceStatus(movie, "AVAILABLE");
    }

    private void markMovieTrailer(MovieMetadata movie) {
        updateMovieResourceStatus(movie, "TRAILER");
    }

    private void updateMovieResourceStatus(MovieMetadata movie, String status) {
        if (movie == null || status.equalsIgnoreCase(movie.getResourceStatus())) {
            return;
        }
        movie.setResourceStatus(status);
        movie.setUpdatedAt(LocalDateTime.now());
        movieService.updateById(movie);
    }

    private String buildResourceTitle(MovieMetadata movie, String currentTitle, String provider) {
        String movieTitle = firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getId());
        String title = firstText(currentTitle, movieTitle);
        String quality = extractQuality(title);
        if (!title.toLowerCase(Locale.ROOT).contains(movieTitle.toLowerCase(Locale.ROOT))) {
            title = movieTitle + " " + title;
        }
        if (!hasText(quality) && "QUARK".equalsIgnoreCase(provider)) {
            title = title + " 夸克网盘";
        }
        return title.replaceAll("\\s+", " ").trim();
    }

    private String extractQuality(String title) {
        if (!hasText(title)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        Matcher matcher = QUALITY_PATTERN.matcher(title);
        while (matcher.find() && values.size() < 5) {
            String value = matcher.group(1).toUpperCase(Locale.ROOT);
            if (!values.contains(value)) {
                values.add(value);
            }
        }
        return values.isEmpty() ? null : String.join(" / ", values);
    }

    private int qualityScore(String title) {
        String upper = title == null ? "" : title.toUpperCase(Locale.ROOT);
        if (upper.contains("8K")) return 5;
        if (upper.contains("4K") || upper.contains("2160P")) return 4;
        if (upper.contains("1080P")) return 3;
        if (upper.contains("720P")) return 2;
        return 1;
    }

    private int scoreSearchCandidate(String keyword, String title, String originalTitle) {
        String normalizedKeyword = normalizeSearchTitle(keyword);
        int score = scoreSearchTitle(normalizedKeyword, title, 180);
        score = Math.max(score, scoreSearchTitle(normalizedKeyword, originalTitle, 160));
        return score;
    }

    private int scoreSearchTitle(String normalizedKeyword, String value, int exactScore) {
        if (!hasText(value)) {
            return 0;
        }
        String normalizedValue = normalizeSearchTitle(value);
        if (normalizedValue.equals(normalizedKeyword)) {
            return exactScore;
        }
        if (normalizedValue.contains(normalizedKeyword) || normalizedKeyword.contains(normalizedValue)) {
            return exactScore / 2;
        }
        return 0;
    }

    private String normalizeSearchTitle(String value) {
        return hasText(value)
                ? value.trim().toLowerCase(Locale.ROOT)
                        .replaceAll("[\\s\\p{Punct}，。！？、：；（）《》【】「」『』·]+", "")
                : "";
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List<?> values)) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : values) {
            if (item instanceof Map<?, ?> map) {
                result.add(new LinkedHashMap<>((Map<String, Object>) map));
            }
        }
        return result;
    }

    private Integer integerValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (!hasText(stringValue(value))) {
            return null;
        }
        try {
            return Integer.valueOf(stringValue(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String resourceSource(Map<String, Object> candidate) {
        String source = candidate == null ? null : stringValueOf(candidate.get("source"));
        return source == null || source.isBlank() ? "GYING" : source.trim().toUpperCase(Locale.ROOT);
    }

    private static String stringValueOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String normalizedUrl(String value) {
        String url = value == null ? "" : value.trim();
        while (url.endsWith("#")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String resourceProvider(Map<String, Object> item) {
        if (item == null) return "";
        var declared = com.gying.movie.config.CloudDriveProvider.from(stringValue(item.get("provider")));
        if (hasText(stringValue(item.get("provider")))) return declared == null ? "" : declared.name();
        try {
            var uri = java.net.URI.create(stringValue(item.get("url")));
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getPort() != -1) return "";
            return switch (Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT)) {
                case "pan.xunlei.com" -> "XUNLEI";
                case "pan.quark.cn" -> "QUARK";
                case "pan.baidu.com" -> "BAIDU";
                default -> "";
            };
        } catch (Exception invalid) { return ""; }
    }

    private String siteKey(String typeCode, String mid) {
        String safeType = typeCode == null ? "" : typeCode.trim().toLowerCase(Locale.ROOT);
        String safeMid = mid == null ? "" : mid.trim();
        return safeType + ":" + safeMid;
    }

    private String normalizeTypeCode(String value) {
        String normalized = required(value, "type code").toLowerCase(Locale.ROOT);
        if (!TYPE_CODES.contains(normalized)) {
            throw new IllegalArgumentException("Invalid GYING type code: " + value);
        }
        return normalized;
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private String required(String value, String label) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(label + " is required");
        }
        return value.trim();
    }

    private String firstText(String... values) {
        if (values != null) {
            for (String value : values) {
                if (hasText(value)) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private String trim(String value, int maxLength) {
        if (!hasText(value)) {
            return null;
        }
        String text = value.trim();
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private String safeText(String value) {
        return trim(firstText(value, "Unknown error"), 1000);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record ScoredMovie(MovieMetadata movie, GyingMetadataMatcher.MatchEvidence evidence) {
    }

    private record ScoredSource(
            Map<String, Object> candidate,
            GyingMetadataMatcher.SourceMetadata source,
            GyingMetadataMatcher.MatchEvidence evidence) {
    }

    private record GyingMovieMetadata(
            String typeCode,
            String mid,
            Map<String, Object> snapshot,
            MovieMetadata movie) {
    }

    private record TransferOutcome(
            ResourceDiscoveryResult discovery,
            QuarkTransferTask transfer,
            String shareUrl) {
    }
}
