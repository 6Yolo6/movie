package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.ResourceDiscoveryServiceImpl.MANUAL_SOURCE;
import static com.gying.movie.service.impl.ResourceDiscoveryServiceImpl.shareAddress;
import static com.gying.movie.utils.QqSearchIntent.isCandidateSelection;

import jakarta.annotation.PreDestroy;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.client.NapCatClient;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.client.QqOfficialBotClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.MovieSearchCandidate;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.dto.ResourceDiscoveryRequest;
import com.gying.movie.dto.ResourceDiscoveryRunResult;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.QqBotSearchLog;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.impl.BaiduTemporaryTransferService.SourceHistory;
import com.gying.movie.service.IQqBotService;
import com.gying.movie.service.IQqBotSearchLogService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceDiscoveryService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.ITmdbMetadataSyncService;
import com.gying.movie.service.IXunleiTransferRunnerService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.utils.MovieSearchCandidateUtils;
import com.gying.movie.utils.MovieTitleMatcher;
import com.gying.movie.utils.QqResourcePreferenceParser;
import com.gying.movie.utils.QqResourcePreferenceParser.ResourcePreference;
import com.gying.movie.utils.ResourceTitleMatcher;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.QqSearchIntent;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.utils.SeasonSearchUtils;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import com.gying.movie.security.RedisRateLimiter;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class QqBotServiceImpl implements IQqBotService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private QuarkAutoSaveClient quarkCollectionClient;

    private static final Logger log = LoggerFactory.getLogger(QqBotServiceImpl.class);
    private List<String> shareProviders() {
        return guangya.isEnabled() ? List.of("BAIDU", "XUNLEI", "QUARK", "GUANGYA") : List.of("BAIDU", "XUNLEI", "QUARK");
    }

    private boolean pausedProvider(String provider) {
        return !guangya.isEnabled() && "GUANGYA".equalsIgnoreCase(provider);
    }
    private static final Pattern MAGNET_HASH = Pattern.compile(
            "(?i)^magnet:\\?xt=urn:btih:([0-9a-f]{40}|[a-z2-7]{32})(?:&|$)");
    private static final Pattern MAGNET_YEAR_SUFFIX = Pattern.compile(
            "^(.+?)(?:[\\s　]+|[（(【\\[])(18[89]\\d|19\\d{2}|20\\d{2})(?:年|[）)】\\]])?$");
    private static final String PUBLIC_MAGNET = """
            type = 'MAGNET' AND audit_status = 1 AND status = 'ACTIVE' AND deleted_at IS NULL
            AND (source IS NULL OR source <> {0}) AND (link_status IS NULL OR link_status IN ('NORMAL', ''))
            AND url LIKE 'magnet:?xt=urn:btih:%'
            """;
    private static final int MAX_REPLY_RESOURCES = 5;
    private static final int RESOURCE_PAGE_SIZE = 10;
    private static final int MAX_SELECTABLE_RESOURCES = 300;
    private static final int MAX_DISCOVERED_RESOURCE_CANDIDATES = 30;
    private static final int MAX_DISCOVERY_PAGES = 20;
    private static final int MAX_FAILED_DIRECTORY_CHECKS = 2;
    private static final java.util.regex.Pattern VIDEO_ONLY_TYPE_EVIDENCE = java.util.regex.Pattern.compile(
            "(?:^|[;\\s])evidence=video(?=$|[;\\s\"}])");
    private static final int PREFERRED_QUARK_RESOURCE_COUNT = 7;
    private static final int MAX_CANDIDATE_SUGGESTIONS = 10;
    private static final int MAX_GYING_CANDIDATE_SUGGESTIONS = 4;
    private static final Set<String> OWNED_SHARE_PROVIDERS = Set.of("QUARK", "XUNLEI", "BAIDU");
    private static final String ORIGINAL_LINK_SOURCE = "QQ_BOT_ORIGINAL_LINK";
    private static final String ORIGINAL_LINK_NOTICE = "可用资源链接";
    private static final long CANDIDATE_TTL_SECONDS = 300;
    private static final long RESOURCE_CONTEXT_TTL_SECONDS = 300;
    private static final String PERMANENT_LINK_INVALID_REASON = "Re-shared link is still invalid; possible policy violation";

    private final QqBotProperties qqBotProperties;
    @Autowired
    private GuangyaProperties guangya = new GuangyaProperties();
    private final ResourceHubProperties resourceHubProperties;
    private final NapCatClient napCatClient;
    private final PanSouClient panSouClient;
    private final QqOfficialBotClient qqOfficialBotClient;
    private final IMovieMetadataService movieService;
    private final IResourceLinkService resourceLinkService;
    private final IResourceDiscoveryService resourceDiscoveryService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IQuarkShareService quarkShareService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IQuarkTransferRunnerService quarkTransferRunnerService;
    private final IXunleiTransferTaskService xunleiTransferTaskService;
    private final IXunleiTransferRunnerService xunleiTransferRunnerService;
    private final IResourceHubPublishService resourceHubPublishService;
    private final ITmdbMetadataSyncService tmdbMetadataSyncService;
    private final IQqBotSearchLogService qqBotSearchLogService;
    private final GyingSourceWorkflowService gyingSourceWorkflowService;
    private final QqTransferCleanupService transferCleanupService;
    private final RedisRateLimiter rateLimiter;
    private com.gying.movie.service.ISysConfigService searchLimitConfig;
    private final ThreadLocal<String> searchKeywordSnapshot = new ThreadLocal<>();
    private final ThreadLocal<MovieMetadata> originalLinkMovie = new ThreadLocal<>();
    private final ThreadLocal<Boolean> originalLinkRequested = new ThreadLocal<>();
    private final ThreadLocal<Boolean> temporaryQqReply = new ThreadLocal<>();
    private final ThreadLocal<SearchTiming> searchTiming = new ThreadLocal<>();
    private final ThreadLocal<Map<String, Boolean>> baiduValidation = new ThreadLocal<>();
    @Autowired
    private MaterialSearchService materials;
    private BaiduTemporaryTransferService baiduTransfers;
    private GuangyaTemporaryTransferService guangyaTransfers;
    private TransferFailureDiagnosisService transferFailureDiagnosis = new TransferFailureDiagnosisService(null);

    @Autowired
    public void configureTransferFailureDiagnosis(TransferFailureDiagnosisService service) {
        this.transferFailureDiagnosis = service;
    }

    @Autowired
    public void configureBaiduSearch(BaiduTemporaryTransferService service) {
        this.baiduTransfers = service;
    }

    @Autowired
    public void configureGuangyaSearch(GuangyaTemporaryTransferService service) {
        this.guangyaTransfers = service;
    }

    @Autowired
    public void configureSearchLimits(com.gying.movie.service.ISysConfigService config) {
        this.searchLimitConfig = config;
    }

    private final Map<String, MagnetContext> magnetContexts = new ConcurrentHashMap<>();
    private final Map<String, SuggestedCandidates> suggestedCandidates = new ConcurrentHashMap<>();
    private final Map<String, java.time.Instant> originalMovieSuggestions = new ConcurrentHashMap<>();
    private final Map<String, ResourceSearchContext> resourceSearchContexts = new ConcurrentHashMap<>();
    private final Map<String, ResourceCandidates> resourceCandidates = new ConcurrentHashMap<>();
    private final ExecutorService searchExecutor = createSearchExecutor();
    private final ExecutorService candidateIoExecutor = createCandidateIoExecutor();

    private static ExecutorService createSearchExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 4, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                runnable -> {
                    Thread thread = new Thread(runnable, "qq-bot-search");
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ExecutorService createCandidateIoExecutor() {
        java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger(1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 8, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                runnable -> {
                    Thread thread = new Thread(runnable, "qq-bot-io-" + counter.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public QqBotServiceImpl(
            QqBotProperties qqBotProperties,
            ResourceHubProperties resourceHubProperties,
            NapCatClient napCatClient,
            PanSouClient panSouClient,
            QqOfficialBotClient qqOfficialBotClient,
            IMovieMetadataService movieService,
            IResourceLinkService resourceLinkService,
            IResourceDiscoveryService resourceDiscoveryService,
            IResourceDiscoveryResultService discoveryResultService,
            IQuarkShareService quarkShareService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IQuarkTransferRunnerService quarkTransferRunnerService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            IXunleiTransferRunnerService xunleiTransferRunnerService,
            IResourceHubPublishService resourceHubPublishService,
            ITmdbMetadataSyncService tmdbMetadataSyncService,
            IQqBotSearchLogService qqBotSearchLogService,
            GyingSourceWorkflowService gyingSourceWorkflowService) {
        this(qqBotProperties, resourceHubProperties, napCatClient, panSouClient, qqOfficialBotClient,
                movieService, resourceLinkService, resourceDiscoveryService, discoveryResultService,
                quarkShareService, quarkTransferTaskService, quarkTransferRunnerService,
                xunleiTransferTaskService, xunleiTransferRunnerService, resourceHubPublishService,
                tmdbMetadataSyncService, qqBotSearchLogService, gyingSourceWorkflowService, null, null);
    }

    @Autowired
    public QqBotServiceImpl(
            QqBotProperties qqBotProperties,
            ResourceHubProperties resourceHubProperties,
            NapCatClient napCatClient,
            PanSouClient panSouClient,
            QqOfficialBotClient qqOfficialBotClient,
            IMovieMetadataService movieService,
            IResourceLinkService resourceLinkService,
            IResourceDiscoveryService resourceDiscoveryService,
            IResourceDiscoveryResultService discoveryResultService,
            IQuarkShareService quarkShareService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IQuarkTransferRunnerService quarkTransferRunnerService,
            IXunleiTransferTaskService xunleiTransferTaskService,
            IXunleiTransferRunnerService xunleiTransferRunnerService,
            IResourceHubPublishService resourceHubPublishService,
            ITmdbMetadataSyncService tmdbMetadataSyncService,
            IQqBotSearchLogService qqBotSearchLogService,
            GyingSourceWorkflowService gyingSourceWorkflowService,
            QqTransferCleanupService transferCleanupService,
            RedisRateLimiter rateLimiter) {
        this.qqBotProperties = qqBotProperties;
        this.resourceHubProperties = resourceHubProperties;
        this.napCatClient = napCatClient;
        this.panSouClient = panSouClient;
        this.qqOfficialBotClient = qqOfficialBotClient;
        this.movieService = movieService;
        this.resourceLinkService = resourceLinkService;
        this.resourceDiscoveryService = resourceDiscoveryService;
        this.discoveryResultService = discoveryResultService;
        this.quarkShareService = quarkShareService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.quarkTransferRunnerService = quarkTransferRunnerService;
        this.xunleiTransferTaskService = xunleiTransferTaskService;
        this.xunleiTransferRunnerService = xunleiTransferRunnerService;
        this.resourceHubPublishService = resourceHubPublishService;
        this.tmdbMetadataSyncService = tmdbMetadataSyncService;
        this.qqBotSearchLogService = qqBotSearchLogService;
        this.gyingSourceWorkflowService = gyingSourceWorkflowService;
        this.transferCleanupService = transferCleanupService;
        this.rateLimiter = rateLimiter;
    }

    @Override
    public boolean handleOneBotEvent(JsonNode event) {
        if (!qqBotProperties.isEnabled() || event == null || !isGroupMessage(event)) {
            return false;
        }
        Long groupId = number(event.path("group_id"));
        Long userId = number(event.path("user_id"));
        Long selfId = number(event.path("self_id"));
        if (groupId == null || userId == null || isOwnMessage(userId, selfId)
                || !isAllowedGroup(groupId)) {
            return false;
        }

        boolean mentioned = isBotMentioned(event, selfId);
        String text = extractMessageText(event.path("message"));
        String keyword;
        if (mentioned) {
            keyword = extractKeyword(text);
            if (!hasText(keyword) && hasContinuation(text, String.valueOf(userId))) {
                keyword = text;
            } else if (!hasText(keyword) && (MaterialSearchService.isCommand(text) || QqSearchIntent.searchable(text))) {
                keyword = QqSearchIntent.title(text);
            }
        } else {
            if (!hasContinuation(text, String.valueOf(userId))) return false;
            keyword = text;
        }
        if (!hasText(keyword) || keyword.length() > 80) return false;

        String safeKeyword = trim(keyword, 80);
        trySend(groupId, userId, "正在搜索资源，请稍后...");
        try {
            searchExecutor.execute(() -> {
                try {
                    searchAndReply(groupId, userId, safeKeyword, String.valueOf(userId));
                } catch (Throwable error) {
                    log.error("QQ bot async search crashed for keyword {}", safeKeyword, error);
                    trySend(groupId, userId, "\u641c\u7d22\u5931\u8d25\uff1a" + safeError(error.getMessage()));
                }
            });
        } catch (RejectedExecutionException error) {
            log.warn("QQ bot search executor is unavailable for keyword {}", safeKeyword, error);
            trySend(groupId, userId, "\u641c\u7d22\u4efb\u52a1\u8f83\u591a\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5");
        }
        return true;
    }

    @Override
    public boolean hasContinuation(String text, String userKey) {
        if (!hasText(userKey)) return false;
        if (isCandidateSelection(text)) {
            return materials != null && materials.hasChoices(userKey)
                    || activeSuggestedCandidates(userKey) != null || activeResourceCandidates(userKey) != null;
        }
        if (QqSearchIntent.pageDirection(text) != 0 && activeResourceCandidates(userKey) != null) return true;
        return parseResourcePreference(text) != null
                && (materials != null && materials.hasChoices(userKey) || activeResourceSearchContext(userKey) != null);
    }

    @PreDestroy
    void shutdownSearchExecutor() {
        searchExecutor.shutdownNow();
        candidateIoExecutor.shutdownNow();
    }

    @Scheduled(fixedDelay = 300_000L, initialDelay = 300_000L)
    public void pruneExpiredContexts() {
        if (materials != null) materials.prune();
        Instant cutoff = now();
        magnetContexts.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(cutoff));
        suggestedCandidates.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(cutoff));
        originalMovieSuggestions.entrySet().removeIf(entry -> !entry.getValue().isAfter(cutoff));
        resourceSearchContexts.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(cutoff));
        resourceCandidates.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(cutoff));
    }

    Instant now() {
        return Instant.now();
    }

    private void searchAndReply(Long groupId, Long userId, String keyword, String userKey) {
        try {
            trySend(groupId, userId, buildSearchReply(keyword, userKey));
        } catch (Exception e) {
            log.warn("QQ bot resource search failed for keyword {}", keyword, e);
            trySend(groupId, userId, "搜索服务暂不可用，请稍后再试。");
        }
    }

    @Override
    public String buildSearchReply(String keyword) {
        return buildSearchReply(keyword, null);
    }

    @Override
    public void sendGroupMessage(Long groupId, String message) {
        if (groupId == null || !hasText(message)) {
            return;
        }
        try {
            send(groupId, null, message);
        } catch (Exception officialError) {
            if ("qqbot".equalsIgnoreCase(qqBotProperties.getReplyProvider())) {
                log.warn("QQBot proactive send failed; trying NapCat fallback for group {}", groupId, officialError);
                try {
                    napCatClient.sendGroupMessage(groupId, message);
                    return;
                } catch (Exception napcatError) {
                    officialError.addSuppressed(napcatError);
                }
            }
            throw officialError;
        }
    }

    @Override
    public String buildSearchReply(String keyword, String userKey) {
        return search(keyword, userKey).text();
    }

    private String configuredBlockedKeywords() {
        String fallback = java.util.Objects.toString(qqBotProperties.getBlockedKeywords(), "");
        String configured = searchLimitConfig == null ? fallback
                : searchLimitConfig.getConfigValue("qq.bot.blocked_keywords", fallback);
        return configured == null ? fallback : configured;
    }

    @Override
    public SearchReply search(String keyword, String userKey) {
        searchKeywordSnapshot.set(configuredBlockedKeywords());
        originalLinkRequested.set(requestsOriginalQuarkLink(keyword));
        temporaryQqReply.set(transferCleanupService != null && (userKey == null || !userKey.startsWith("web:")));
        SearchTiming timing = new SearchTiming();
        searchTiming.set(timing);
        baiduValidation.set(new java.util.HashMap<>());
        try {
            String input = trim(keyword, 80);
            String command = QqSearchIntent.command(input);
            if (materials != null && isCandidateSelection(input)) {
                SearchReply selected = timedSearchStage("material_selection",
                        () -> materials.choose(userKey, Integer.parseInt(input), searchKeywordSnapshot.get()));
                if (selected != null) {
                    timing.status = "MATERIAL_SELECTION";
                    return selected;
                }
            } else if (materials != null) {
                if (command.equals(input) && materials.hasChoices(userKey)) {
                    ResourcePreference filter = parseResourcePreference(input);
                    if (filter != null) {
                        SearchReply filtered = materials.filter(userKey, filter.provider(), searchKeywordSnapshot.get());
                        if (filtered != null) {
                            timing.status = "MATERIAL_FILTER";
                            return filtered;
                        }
                    }
                }
                materials.clear(userKey);
            }
            if (MaterialSearchService.isCommand(command)) {
                String key = candidateUserKey(userKey);
                suggestedCandidates.remove(key);
                originalMovieSuggestions.remove(key);
                resourceCandidates.remove(key);
                resourceSearchContexts.remove(key);
                if (blocked(command)) return new SearchReply(blockedReply(userKey, command));
                if (!allowSearch(userKey)) return new SearchReply("搜索过于频繁，请稍后再试。");
                timing.status = "MATERIAL";
                return timedSearchStage("material_reply", () -> materials.reply(command, userKey, searchKeywordSnapshot.get()));
            }
            return new SearchReply(buildSearchReplyWithPolicy(command, userKey));
        } finally {
            log.info("event=qq_search_completed status={} elapsed_ms={} stages_ms={} stage_calls={}",
                    timing.status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timing.started),
                    timing.stages, timing.calls);
            searchTiming.remove();
            searchKeywordSnapshot.remove();
            baiduValidation.remove();
            originalLinkMovie.remove();
            originalLinkRequested.remove();
            temporaryQqReply.remove();
        }
    }

    private boolean originalLinksOnly() {
        if (Boolean.TRUE.equals(originalLinkRequested.get())) return true;
        if (searchLimitConfig == null) return false;
        if (Boolean.parseBoolean(searchLimitConfig.getConfigValue("qq.bot.original_links_only", "false"))) return true;
        MovieMetadata movie = originalLinkMovie.get();
        return movie != null && !DriveTransferPolicy.allowed(movie, "QUARK")
                && Boolean.parseBoolean(searchLimitConfig.getConfigValue("qq.bot.domestic_original_links_only", "false"));
    }

    private boolean requestsOriginalQuarkLink(String keyword) {
        String value = java.util.Objects.toString(keyword, "");
        return value.contains("夸克") && (value.contains("原始") || value.contains("原链") || value.contains("源链接") || value.contains("源分享"));
    }

    private String originalQuarkSearchKeyword(String keyword) {
        String value = keyword.replaceAll("(?:原始|原链|源链接|源分享|原链接)(?:分享)?(?:链接)?\\s*夸克(?:网盘)?(?:分享)?(?:链接)?"
                + "|夸克(?:网盘)?\\s*(?:原始|原链|源链接|源分享|原链接)(?:分享)?(?:链接)?", "")
                .replaceAll("^(?:(?:请|我要|要|给我|返回|直接|搜索|搜)\\s*)+", "").trim();
        return value.isBlank() ? "夸克" : value;
    }

    private <T> T timedSearchStage(String stage, java.util.function.Supplier<T> work) {
        return timedSearchStage(searchTiming.get(), stage, work);
    }

    private static <T> T timedSearchStage(SearchTiming timing, String stage, java.util.function.Supplier<T> work) {
        if (timing == null) return work.get();
        long started = System.nanoTime();
        try {
            return work.get();
        } finally {
            timing.stages.merge(stage, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), Long::sum);
            timing.calls.merge(stage, 1, Integer::sum);
        }
    }

    private static class SearchTiming {
        final long started = System.nanoTime();
        final Map<String, Long> stages = Collections.synchronizedMap(new LinkedHashMap<>());
        final Map<String, Integer> calls = Collections.synchronizedMap(new LinkedHashMap<>());
        String status = "ERROR";
    }

    private String buildSearchReplyWithPolicy(String keyword, String userKey) {
        String requestedKeyword = trim(keyword, 80);
        if (!hasText(requestedKeyword)) {
            return finishSearch(userKey, requestedKeyword, "REJECTED", null, 0,
                    defaultHelpReply(), "empty keyword");
        }
        if (blocked(requestedKeyword)) return blockedReply(userKey, requestedKeyword);
        if (Boolean.TRUE.equals(originalLinkRequested.get())) requestedKeyword = originalQuarkSearchKeyword(requestedKeyword);
        ResourcePreference resourcePreference = parseResourcePreference(requestedKeyword);
        if (resourcePreference != null && pausedProvider(resourcePreference.provider())) {
            return "光鸭已暂停，请选择夸克、百度或迅雷。";
        }
        ResourceSearchContext policyContext = activeResourceSearchContext(userKey);
        boolean candidateSelection = isCandidateSelection(requestedKeyword);
        int pageDirection = QqSearchIntent.pageDirection(requestedKeyword);
        if (policyContext != null && (resourcePreference != null || candidateSelection || pageDirection != 0)) {
            MovieMetadata contextMovie = movieService.getById(policyContext.movieId());
            originalLinkMovie.set(contextMovie);
            if (blocked(policyContext.keyword()) || blockedMovie(contextMovie)) {
                return blockedReply(userKey, requestedKeyword);
            }
        }
        if (resourcePreference != null) {
            return buildResourcePreferenceReply(requestedKeyword, userKey, resourcePreference);
        }
        if (candidateSelection && removeExpiredResourceCandidates(userKey)) {
            return finishSearch(userKey, requestedKeyword, "EXPIRED", null, 0,
                    "资源候选已过期，请重新搜索影片并选择资源。",
                    "resource candidates expired");
        }
        ResourceCandidates activeResources = activeResourceCandidates(userKey);
        if (activeResources != null && (candidateSelection || pageDirection != 0)
                && (blocked(activeResources.movieTitle()) || activeResources.allResources().stream()
                        .anyMatch(choice -> blocked(choice.name())))) {
            return blockedReply(userKey, requestedKeyword);
        }
        if (activeResources != null && pageDirection != 0) {
            return changeResourcePage(userKey, requestedKeyword, activeResources, pageDirection);
        }
        if (activeResources != null && candidateSelection) {
            int number = Integer.parseInt(requestedKeyword.trim());
            ResourceChoice selected = activeResources.resources().stream()
                    .filter(choice -> resourceChoiceNumber(activeResources, choice) == number)
                    .findFirst().orElse(null);
            if (selected == null) {
                return finishSearch(userKey, requestedKeyword, "AMBIGUOUS", activeResources.movieId(), 0,
                        "资源序号无效或已选择，请回复当前页剩余序号：" + resourceSelectionNumbers(activeResources) + "。",
                        "invalid resource selection");
            }
            return completeResourceSelection(userKey, requestedKeyword, activeResources, selected);
        }
        if (!candidateSelection) {
            resourceCandidates.remove(candidateUserKey(userKey));
        }
        SuggestedCandidates activeSuggestions = activeSuggestedCandidates(userKey);
        if (candidateSelection && activeSuggestions != null) {
            java.time.Instant rawUntil = originalMovieSuggestions.get(candidateUserKey(userKey));
            if (rawUntil != null && rawUntil.isAfter(now())) originalLinkRequested.set(true);
        } else if (!candidateSelection) originalMovieSuggestions.remove(candidateUserKey(userKey));
        MovieSearchCandidate selectedCandidate = resolveSuggestedCandidate(activeSuggestions, requestedKeyword);
        String selectedKeyword = candidateTitle(selectedCandidate);
        if (candidateSelection && activeSuggestions != null && selectedCandidate == null) {
            return finishSearch(userKey, requestedKeyword, "AMBIGUOUS", null, 0,
                    "序号无效，请回复 1-" + activeSuggestions.candidates().size() + " 之间的序号。",
                    "invalid candidate selection");
        }
        String safeKeyword = firstText(selectedKeyword, requestedKeyword);
        if (safeKeyword.length() < Math.max(qqBotProperties.getMinKeywordLength(), 1)) {
            return finishSearch(userKey, safeKeyword, "REJECTED", null, 0,
                    "搜索词太短，请至少输入 " + Math.max(qqBotProperties.getMinKeywordLength(), 1) + " 个字。",
                    "keyword too short");
        }
        if (blocked(safeKeyword) || selectedCandidate != null && blocked(selectedCandidate.getOriginalTitle())) {
            return blockedReply(userKey, safeKeyword);
        }
        if (!allowSearch(userKey)) {
            return finishSearch(userKey, safeKeyword, "RATE_LIMITED", null, 0,
                    "搜索太频繁，请稍后再试。", "rate limited");
        }
        List<MovieMetadata> localCandidates = timedSearchStage("library_lookup", () -> findMovieCandidates(safeKeyword));
        // Website and legacy callers may use the library directly. QQ temporary
        // replies must select a source before any transfer or cleanup is scheduled.
        String libraryReply = timedSearchStage("library_resources",
                () -> tryBuildLibraryReply(userKey, safeKeyword, selectedCandidate, localCandidates));
        if (libraryReply != null) return libraryReply;
        MovieMetadata movie = resolveSelectedCandidateMovie(selectedCandidate);
        if (selectedCandidate != null && movie == null) {
            return finishSearch(userKey, safeKeyword, "NO_METADATA", null, 0,
                    "所选候选无法建立可信影片元数据：" + safeKeyword
                            + "\n已跳过外部资源搜索，请重新回复其他候选序号。",
                    "selected candidate metadata unavailable");
        }
        if (selectedCandidate == null) {
            MovieMetadata exactLocalMovie = localCandidates.stream()
                    .filter(candidate -> MovieTitleMatcher.isExactMatch(candidate, safeKeyword))
                    .max(Comparator.comparingInt(candidate -> scoreMovie(candidate, safeKeyword)))
                    .orElse(null);
            if (exactLocalMovie != null) {
                List<MovieSearchCandidate> candidates = expandRelatedCandidates(safeKeyword,
                        findSearchCandidates(safeKeyword, localCandidates));
                if (hasDistinctExactCandidate(exactLocalMovie, safeKeyword, candidates)) {
                    rememberSuggestedCandidates(userKey, candidates);
                    return finishSearch(userKey, safeKeyword, "AMBIGUOUS", null, 0,
                            MovieSearchCandidateUtils.formatReply(safeKeyword, candidates),
                            "candidate selection required");
                }
            }
            movie = exactLocalMovie;
        }
        if (movie == null && selectedCandidate == null && SeasonSearchUtils.parse(safeKeyword) == null) {
            // A candidate prompt needs names and identities, not ten full metadata imports.
            List<MovieSearchCandidate> candidates = expandRelatedCandidates(safeKeyword,
                    findSearchCandidates(safeKeyword, localCandidates));
            if (!candidates.isEmpty()) {
                rememberSuggestedCandidates(userKey, candidates);
                return finishSearch(userKey, safeKeyword, "AMBIGUOUS", null, 0,
                        MovieSearchCandidateUtils.formatReply(safeKeyword, candidates), "candidate selection required");
            }
            List<MovieMetadata> suggestions = similarLocalTitles(safeKeyword, localCandidates);
            if (!suggestions.isEmpty()) {
                return localCandidateConfirmation(userKey, safeKeyword, suggestions, Map.of(),
                        "没找到完全一致的片名，片库里有相近的作品。\n", "similar local title confirmation");
            }
            return finishSearch(userKey, safeKeyword, "NO_METADATA", null, 0,
                    "没有找到可信影片元数据：" + safeKeyword + "\n已跳过外部资源搜索，避免误转存无关资源。",
                    "no credible metadata");
        }
        if (movie == null) {
            SeasonSearchUtils.SeasonQuery seasonQuery = SeasonSearchUtils.parse(safeKeyword);
            if (seasonQuery != null) {
                MovieMetadata syncedSeasonMovie = syncExactMovieMetadata(seasonQuery.baseTitle());
                if (MovieTitleMatcher.isExactMatch(syncedSeasonMovie, safeKeyword)) {
                    movie = syncedSeasonMovie;
                }
            }
            if (movie == null) {
                movie = syncExactMovieMetadata(safeKeyword);
            }
            if (movie == null) {
                List<MovieSearchCandidate> candidates = findSearchCandidates(safeKeyword, localCandidates);
                if (!candidates.isEmpty()) {
                    rememberSuggestedCandidates(userKey, candidates);
                    return finishSearch(userKey, safeKeyword, "AMBIGUOUS", null, 0,
                            MovieSearchCandidateUtils.formatReply(safeKeyword, candidates),
                            "candidate selection required");
                }
                return finishSearch(userKey, safeKeyword, "NO_METADATA", null, 0,
                        "没有找到可信影片元数据：" + safeKeyword + "\n已跳过外部资源搜索，避免误转存无关资源。",
                        "no credible metadata");
            }
        } else if (needsMetadataSync(movie)) {
            MovieMetadata syncedMovie = syncExactMovieMetadata(safeKeyword);
            if (MovieTitleMatcher.isExactMatch(syncedMovie, safeKeyword)) {
                movie = syncedMovie;
            } else {
                return finishSearch(userKey, safeKeyword, "NO_METADATA", null, 0,
                        "没有找到可信影片元数据：" + safeKeyword + "\n已跳过外部资源搜索，避免误转存无关资源。",
                        "no credible metadata");
            }
        }
        if (blockedMovie(movie)) return blockedReply(userKey, safeKeyword);
        originalLinkMovie.set(movie);
        if (hasText(selectedKeyword)) {
            suggestedCandidates.remove(candidateUserKey(userKey));
        }
        if (isUpcoming(movie)) {
            markTrailer(movie);
            return finishSearch(userKey, safeKeyword, "TRAILER", movie.getId(), 0, buildUpcomingReply(movie), null);
        }

        rememberResourceSearchContext(userKey, movie, safeKeyword);
        List<String> searchNotes = new ArrayList<>();
        List<ResourceChoice> choices = findResourceChoices(movie, safeKeyword, searchNotes);
        if (!choices.isEmpty()) {
            rememberResourceCandidates(userKey, movie, choices);
            ResourceCandidates saved = activeResourceCandidates(userKey);
            return finishSearch(userKey, safeKeyword, "RESOURCE_SELECTION", movie.getId(), choices.size(),
                    buildResourceSelectionReply(movie, saved, searchNotes), null);
        }
        return finishSearch(userKey, safeKeyword, "NO_RESOURCE", movie.getId(), 0,
                buildNoResourceReply(movie), "no resource candidate");
    }

    /** Native library magnets have their own continuations and never enter the transfer workflow. */
    @Override
    public MagnetSearchReply searchMagnets(String keyword, String userKey) {
        String input = trim(keyword, 80);
        if (input == null) return new MagnetSearchReply("请输入片名搜索磁力资源。");
        String command = QqSearchIntent.title(QqSearchIntent.command(input));
        searchKeywordSnapshot.set(configuredBlockedKeywords());
        try {
            String key = candidateUserKey(userKey);
            if (blocked(command)) {
                magnetContexts.remove(key);
                return new MagnetSearchReply("搜索词包含不支持的内容，请更换关键词。");
            }
            int direction = QqSearchIntent.pageDirection(command);
            if (direction != 0) return continueMagnetSearch(key, command, direction);
            boolean selection = isCandidateSelection(command);
            if (!selection) magnetContexts.remove(key);
            if (!allowSearch(userKey)) return new MagnetSearchReply("搜索太频繁，请稍后再试。");
            if (selection) return continueMagnetSearch(key, command, 0);
            if (MaterialSearchService.isCommand(command)) return new MagnetSearchReply("磁力搜索仅支持按片名查询。");
            MagnetQuery query = MagnetQuery.parse(command);
            int minimum = Math.max(2, qqBotProperties.getMinKeywordLength());
            if (compactTitle(query.title()).length() < minimum) {
                return new MagnetSearchReply("搜索词太短，请至少输入 " + minimum + " 个字。");
            }
            // A bare number can be part of a title (Wonder Woman 1984) instead of its release year.
            if (query.year() != null && command.endsWith(query.year().toString())) {
                MagnetQuery literal = new MagnetQuery(command, null);
                List<MovieMetadata> matches = exactMagnetMovies(literal).stream()
                        .filter(movie -> MovieTitleMatcher.isExactMatch(movie, command)).toList();
                if (!matches.isEmpty()) return findMagnetMovie(key, literal, matches);
            }
            return findMagnetMovie(key, query, exactMagnetMovies(query));
        } finally {
            searchKeywordSnapshot.remove();
        }
    }

    private QueryWrapper<MovieMetadata> magnetMovieQuery(MagnetQuery query) {
        var season = SeasonSearchUtils.parse(query.title());
        return new QueryWrapper<MovieMetadata>().eq("status", "ACTIVE").isNull("deleted_at")
                .eq(query.year() != null, "year", query.year())
                .and(season != null, movie -> movie.eq("season", season.season()).or().isNull("season").or().eq("season", 0))
                .exists("SELECT 1 FROM resource_link WHERE movie_id = movie_metadata.id AND " + PUBLIC_MAGNET,
                        BaiduTemporaryScope.RESOURCE_SOURCE);
    }

    private List<MovieMetadata> exactMagnetMovies(MagnetQuery request) {
        String keyword = request.title();
        String base = SeasonSearchUtils.baseTitle(keyword);
        // Resolve complete titles before a popular shared prefix can fill the 30-row fuzzy window.
        Set<String> titles = new LinkedHashSet<>(SeasonSearchUtils.searchVariants(base, keyword));
        titles.add(base);
        return rankedMovieCandidates(keyword, magnetMovieQuery(request)
                .and(movie -> movie.in("title_cn", titles).or().in("title_en", titles))).stream()
                .filter(movie -> visibleMagnetMovie(movie, request)).toList();
    }

    private MagnetSearchReply findMagnetMovie(String key, MagnetQuery request, List<MovieMetadata> local) {
        String keyword = request.title();
        String base = SeasonSearchUtils.baseTitle(keyword);
        if (local.isEmpty()) {
            local = findMovieCandidates(keyword, magnetMovieQuery(request)).stream()
                    .filter(movie -> visibleMagnetMovie(movie, request)).toList();
        }
        List<MovieMetadata> matches = local.stream().filter(movie -> MovieTitleMatcher.isExactMatch(movie, keyword)
                || isSubtitleStemMatch(movie, keyword) || isUnqualifiedSeriesTitleMatch(movie, base)).toList();
        if (matches.size() == 1) return magnetPage(key, request, matches.get(0), 1);
        if (matches.isEmpty()) {
            String query = compactTitle(base);
            matches = local.stream().filter(movie -> compactTitle(movie.getTitleCn()).contains(query)
                    || compactTitle(movie.getTitleEn()).contains(query)).toList();
            if (matches.isEmpty()) matches = similarLocalTitles(keyword, local);
        }
        if (matches.isEmpty()) return new MagnetSearchReply("暂未找到匹配的磁力资源。");
        List<MovieSearchCandidate> choices = matches.stream().limit(MAX_CANDIDATE_SUGGESTIONS)
                .map(movie -> localCandidate(movie, keyword, magnetTitle(movie))).toList();
        magnetContexts.put(key, new MagnetContext(now().plusSeconds(CANDIDATE_TTL_SECONDS), request,
                choices.stream().map(MovieSearchCandidate::getLocalMovieId).toList(), 0));
        return new MagnetSearchReply(MovieSearchCandidateUtils.formatReply(keyword, choices));
    }

    private boolean visibleMagnetMovie(MovieMetadata movie, MagnetQuery query) {
        if (movie == null || !hasText(movie.getId()) || !"ACTIVE".equalsIgnoreCase(movie.getStatus())
                || movie.getDeletedAt() != null || blockedMovie(movie)) return false;
        if (query.year() != null && !query.year().equals(movie.getYear())) return false;
        var requested = SeasonSearchUtils.parse(query.title());
        if (requested == null) return true;
        if (!"tv".equals(resolveCandidateMediaType(movie))) return false;
        if (SeasonSearchUtils.isSeasonScoped(movie) && movie.getSeason() != requested.season()) return false;
        var season = SeasonSearchUtils.parse(title(movie));
        return season == null || season.season() == requested.season();
    }

    private String magnetTitle(MovieMetadata movie) {
        String name = title(movie);
        return SeasonSearchUtils.isSeasonScoped(movie) && SeasonSearchUtils.parse(name) == null
                ? SeasonSearchUtils.seasonQualifiedTitle(name, movie.getSeason()) : name;
    }

    private MagnetSearchReply continueMagnetSearch(String key, String command, int direction) {
        MagnetContext context = magnetContexts.get(key);
        boolean choosing = direction == 0;
        if (context == null || !context.expiresAt().isAfter(now()) || choosing != (context.page() == 0)) {
            return new MagnetSearchReply("没有可继续的磁力搜索，请重新输入片名。");
        }
        int index = choosing ? Integer.parseInt(command) - 1 : 0;
        if (index >= context.movieIds().size()) return new MagnetSearchReply("请选择列表中的影片序号。");
        String movieId = context.movieIds().get(index);
        MovieMetadata movie = movieService.getById(movieId);
        if (blocked(context.query().title()) || !visibleMagnetMovie(movie, context.query()) || !movieId.equals(movie.getId())) {
            magnetContexts.remove(key);
            return new MagnetSearchReply("所选影片暂不可用，请重新搜索。");
        }
        return magnetPage(key, context.query(), movie, choosing ? 1 : context.page() + direction);
    }

    private MagnetSearchReply magnetPage(String key, MagnetQuery query, MovieMetadata movie, int requestedPage) {
        List<MagnetLink> links = loadLibraryMagnets(movie, query.title());
        int pages = (links.size() + RESOURCE_PAGE_SIZE - 1) / RESOURCE_PAGE_SIZE;
        int current = Math.max(1, Math.min(requestedPage, pages));
        if (pages > 1) {
            magnetContexts.put(key, new MagnetContext(now().plusSeconds(RESOURCE_CONTEXT_TTL_SECONDS),
                    query, List.of(movie.getId()), current));
        } else {
            magnetContexts.remove(key);
        }
        String heading = "片名：" + magnetTitle(movie) + (movie.getYear() == null ? "" : " (" + movie.getYear() + ")");
        if (links.isEmpty()) return new MagnetSearchReply(heading + "\n暂无可用的磁力资源。");
        String summary = heading + "\n共 " + links.size() + " 个磁力版本";
        if (pages > 1) summary += "，当前第 " + current + "/" + pages + " 页";
        int start = (current - 1) * RESOURCE_PAGE_SIZE;
        return new MagnetSearchReply(summary, links.stream().skip(start).limit(RESOURCE_PAGE_SIZE).toList(), current, pages);
    }

    private List<MagnetLink> loadLibraryMagnets(MovieMetadata movie, String keyword) {
        List<ResourceLink> rows = resourceLinkService.list(excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                .select("movie_id", "type", "name", "url", "audit_status", "status", "link_status", "source", "deleted_at")
                .eq("movie_id", movie.getId()).apply(PUBLIC_MAGNET, BaiduTemporaryScope.RESOURCE_SOURCE))
                .orderByDesc("created_at", "id").last("LIMIT " + MAX_SELECTABLE_RESOURCES));
        Map<String, MagnetLink> versions = new LinkedHashMap<>();
        boolean requireSeason = !SeasonSearchUtils.isSeasonScoped(movie) && SeasonSearchUtils.parse(title(movie)) == null;
        for (ResourceLink link : rows) {
            if (link == null || !movie.getId().equals(link.getMovieId()) || !"MAGNET".equalsIgnoreCase(link.getType())
                    || !Integer.valueOf(1).equals(link.getAuditStatus()) || !"ACTIVE".equalsIgnoreCase(link.getStatus())
                    || link.getDeletedAt() != null || !isNormalLink(link) || BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.getSource())
                    || !hasText(link.getUrl()) || link.getUrl().length() > 4096 || blocked(link.getName())
                    || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, link.getName())
                    || requireSeason && !SeasonSearchUtils.matchesRequestedSeason(link.getName(), keyword)) continue;
            String url = link.getUrl().trim();
            Matcher hash = MAGNET_HASH.matcher(url);
            if (!hash.find()) continue;
            try {
                java.net.URI.create(url);
            } catch (IllegalArgumentException invalidUri) {
                continue;
            }
            String name = firstText(link.getName(), magnetTitle(movie));
            versions.putIfAbsent(hash.group(1).toUpperCase(Locale.ROOT), new MagnetLink(name, url));
        }
        return List.copyOf(versions.values());
    }

    private String tryBuildLibraryReply(String userKey, String keyword,
            MovieSearchCandidate selected, List<MovieMetadata> localCandidates) {
        if (originalLinksOnly()) return null;
        List<MovieMetadata> matches;
        if (selected != null && hasText(selected.getLocalMovieId())) {
            MovieMetadata local = movieService.getById(selected.getLocalMovieId());
            matches = local == null ? List.of() : List.of(local);
        } else {
            matches = localCandidates.stream().filter(movie -> selected == null
                    ? MovieTitleMatcher.isExactMatch(movie, keyword) || isSubtitleStemMatch(movie, keyword)
                            || isUnqualifiedSeriesTitleMatch(movie, keyword)
                    : matchesCandidate(movie, selected)).toList();
        }
        matches = matches.stream().filter(movie -> "ACTIVE".equalsIgnoreCase(movie.getStatus())
                && movie.getDeletedAt() == null && !blockedMovie(movie)).toList();
        if (matches.isEmpty()) return null;
        if (selected == null && isUnqualifiedFranchiseKeyword(keyword)
                && (matches.stream().anyMatch(movie -> isSubtitleStemMatch(movie, keyword)
                        || isUnqualifiedSeriesTitleMatch(movie, keyword))
                        || !adaptationTitles(localCandidates, keyword).isEmpty())) {
            List<MovieSearchCandidate> initialCandidates = findSearchCandidates(keyword, localCandidates);
            List<MovieSearchCandidate> expandedCandidates = expandRelatedCandidates(keyword, initialCandidates);
            if (expandedCandidates.size() > 1) {
                rememberSuggestedCandidates(userKey, expandedCandidates);
                return finishSearch(userKey, keyword, "AMBIGUOUS", null, 0,
                        "检索到多个相关影片，请先选择：\n"
                                + MovieSearchCandidateUtils.formatReply(keyword, expandedCandidates),
                        "related candidate expansion");
            }
        }
        if (selected == null) {
            // A sequel can share the original film's series name or alias. An
            // exact primary title wins; genuine same-title/year variants still
            // retain the ambiguity confirmation below.
            List<MovieMetadata> primaryMatches = matches.stream().filter(movie ->
                    MovieTitleMatcher.normalizedEquals(movie.getTitleCn(), keyword)
                            || MovieTitleMatcher.normalizedEquals(movie.getTitleEn(), keyword)).toList();
            boolean sameNamedMediaTypes = SeasonSearchUtils.parse(keyword) == null && matches.stream()
                    .filter(movie -> primaryMatches.contains(movie) || isUnqualifiedSeriesTitleMatch(movie, keyword))
                    .map(this::resolveCandidateMediaType).distinct().count() > 1;
            if (!primaryMatches.isEmpty() && !sameNamedMediaTypes) {
                matches = primaryMatches;
            } else if (primaryMatches.isEmpty()) {
                List<MovieMetadata> subtitleMatches = matches.stream()
                        .filter(movie -> isSubtitleStemMatch(movie, keyword)).toList();
                if (!subtitleMatches.isEmpty()) matches = subtitleMatches;
            }
        }
        // Resolve the destination mode before touching any own share or validation/restore path.
        if (matches.stream().anyMatch(movie -> {
            originalLinkMovie.set(movie);
            return originalLinksOnly();
        })) return null;
        Map<String, List<ResourceLink>> resources = new LinkedHashMap<>();
        for (MovieMetadata movie : matches) {
            List<ResourceLink> links = loadLibraryResources(movie, userKey == null || !userKey.startsWith("web:"))
                    .stream().filter(link -> ResourceTitleMatcher.isCompatibleSeasonResource(movie, link.getName())).toList();
            if (!links.isEmpty()) resources.put(movie.getId(), links);
        }
        if (resources.isEmpty()) {
            if (selected == null && matches.stream().anyMatch(movie -> isSubtitleStemMatch(movie, keyword))) {
                return localCandidateConfirmation(userKey, keyword, matches, resources,
                        "片库中找到匹配片名，请先确认影片后搜索其他资源：\n", "local subtitle title confirmation");
            }
            return null;
        }
        if (matches.size() > 1) {
            // Same title can refer to different years, films or seasons. Never guess.
            return localCandidateConfirmation(userKey, keyword, matches, resources,
                    "片库中有同名影片，请先确认年份或类型：\n", "local title ambiguous");
        }
        MovieMetadata movie = matches.get(0);
        List<ResourceLink> links = resources.get(movie.getId());
        suggestedCandidates.remove(candidateUserKey(userKey));
        resourceCandidates.remove(candidateUserKey(userKey));
        rememberResourceSearchContext(userKey, movie, keyword);
        StringBuilder reply = new StringBuilder("片名：").append(title(movie));
        if (movie.getYear() != null) reply.append(" (").append(movie.getYear()).append(")");
        appendLine(reply, "类型", join(movie.getGenres()));
        appendLine(reply, "地区", join(movie.getRegions()));
        appendLine(reply, "评分", rating(movie));
        appendLine(reply, "简介", trim(movie.getSummary(), 180));
        reply.append("\n\n资源库已有资源：");
        appendGroupedResources(reply, links, title(movie));
        reply.append(userKey != null && userKey.startsWith("web:")
                ? "\n\n需要其他版本或网盘，可点击“搜索其他资源”继续。"
                : "\n\n需要其他版本或网盘，可发送“资源”继续。");
        return finishSearch(userKey, keyword, "LIBRARY_RESOURCE", movie.getId(), links.size(), reply.toString(), null);
    }

    private boolean isUnqualifiedSeriesTitleMatch(MovieMetadata movie, String keyword) {
        if (movie == null || SeasonSearchUtils.parse(keyword) != null
                || !"tv".equals(resolveCandidateMediaType(movie))) return false;
        return isSeriesBaseTitleMatch(movie.getTitleCn(), keyword) || isSeriesBaseTitleMatch(movie.getTitleEn(), keyword);
    }

    private boolean isSeriesBaseTitleMatch(String title, String keyword) {
        SeasonSearchUtils.SeasonQuery season = SeasonSearchUtils.parse(title);
        return season != null && MovieTitleMatcher.normalizedEquals(season.baseTitle(), keyword);
    }

    private boolean isSubtitleStemMatch(MovieMetadata movie, String keyword) {
        // A complete film title before ':' can be a short name. Keep sequel
        // digits and require equality; a shared series name or substring is insufficient.
        if (movie == null || !"movie".equals(resolveCandidateMediaType(movie))) return false;
        for (String value : new String[] { movie.getTitleCn(), movie.getTitleEn() }) {
            if (!hasText(value)) continue;
            int chineseColon = value.indexOf('：');
            int asciiColon = value.indexOf(':');
            int separator = chineseColon < 0 ? asciiColon : asciiColon < 0 ? chineseColon : Math.min(chineseColon, asciiColon);
            if (separator <= 0) continue;
            String stem = value.substring(0, separator).trim();
            if (compactTitle(stem).length() >= 2 && MovieTitleMatcher.normalizedEquals(stem, keyword)) return true;
        }
        return false;
    }

    /**
     * Enrich unqualified franchise candidates with season-level GYING results.
     * This runs for both the local subtitle fast path and the generic candidate
     * path, so the result does not depend on a local library match.
     */
    private List<MovieSearchCandidate> expandRelatedCandidates(
            String keyword,
            List<MovieSearchCandidate> initialCandidates) {
        return timedSearchStage("expand_candidates", () -> {
            if (!isUnqualifiedFranchiseKeyword(keyword) || initialCandidates == null || initialCandidates.isEmpty()) {
                return initialCandidates == null ? List.of() : initialCandidates;
            }
            List<MovieSearchCandidate> relatedCandidates = initialCandidates.stream()
                    .filter(candidate -> isRelatedCandidate(candidate, keyword))
                    .toList();
            if (relatedCandidates.isEmpty()) {
                return initialCandidates;
            }

            LinkedHashSet<String> seriesTitles = new LinkedHashSet<>();
            for (MovieSearchCandidate candidate : relatedCandidates) {
                if (!"tv".equals(normalizeCandidateMediaType(candidate.getMediaType()))
                        || SeasonSearchUtils.parse(candidate.getTitle()) != null) {
                    continue;
                }
                String seriesTitle = firstText(candidate.getTitle(), candidate.getOriginalTitle());
                if (hasText(seriesTitle) && compactTitle(seriesTitle).length() > compactTitle(keyword).length()) {
                    seriesTitles.add(seriesTitle);
                }
                if (seriesTitles.size() >= 3) {
                    break;
                }
            }
            List<MovieSearchCandidate> expandedSeriesCandidates = new ArrayList<>();
            if (seriesTitles.size() == 1) {
                String seriesTitle = seriesTitles.iterator().next();
                try {
                    expandedSeriesCandidates.addAll(gyingSourceWorkflowService.suggestCandidates(
                            seriesTitle, MAX_CANDIDATE_SUGGESTIONS));
                } catch (Exception e) {
                    log.warn("GYING related series candidate search failed for QQ keyword {}", keyword, e);
                }
            } else if (seriesTitles.size() > 1) {
                List<java.util.concurrent.CompletableFuture<List<MovieSearchCandidate>>> futures = new ArrayList<>(seriesTitles.size());
                for (String seriesTitle : seriesTitles) {
                    futures.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return gyingSourceWorkflowService.suggestCandidates(seriesTitle, MAX_CANDIDATE_SUGGESTIONS);
                        } catch (Exception e) {
                            log.warn("GYING related series candidate search failed for QQ keyword {}", keyword, e);
                            return List.of();
                        }
                    }, candidateIoExecutor));
                }
                for (java.util.concurrent.CompletableFuture<List<MovieSearchCandidate>> future : futures) {
                    try {
                        List<MovieSearchCandidate> items = future.get(8, TimeUnit.SECONDS);
                        if (items != null) expandedSeriesCandidates.addAll(items);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        log.warn("GYING related series candidate search timed out for QQ keyword {}", keyword, e);
                    }
                }
            }

            Map<String, MovieSearchCandidate> prioritizedCandidates = new LinkedHashMap<>();
            // Expanded seasons must not crowd out a film/series pair from the first pass.
            relatedCandidates.stream().filter(c -> relatedCandidates.stream().anyMatch(other ->
                    compactTitle(c.getTitle()).equals(compactTitle(other.getTitle()))
                            && !java.util.Objects.equals(normalizeCandidateMediaType(c.getMediaType()),
                                    normalizeCandidateMediaType(other.getMediaType()))))
                    .forEach(c -> addPrioritizedCandidate(prioritizedCandidates, c));
            expandedSeriesCandidates.stream()
                    .filter(candidate -> isRelatedCandidate(candidate, keyword))
                    .forEach(candidate -> addPrioritizedCandidate(prioritizedCandidates, candidate));
            initialCandidates.forEach(candidate -> addPrioritizedCandidate(prioritizedCandidates, candidate));
            return prioritizedCandidates.values().stream()
                    .filter(candidate -> isRelatedCandidate(candidate, keyword))
                    .filter(candidate -> !blocked(candidate.getTitle()) && !blocked(candidate.getOriginalTitle()))
                    .limit(MAX_CANDIDATE_SUGGESTIONS)
                    .toList();
        });
    }

    private void addPrioritizedCandidate(
            Map<String, MovieSearchCandidate> candidates,
            MovieSearchCandidate candidate) {
        if (candidate == null || !hasText(firstText(candidate.getTitle(), candidate.getOriginalTitle()))) {
            return;
        }
        String title = compactTitle(firstText(candidate.getTitle(), candidate.getOriginalTitle()));
        String identity = title + "|" + candidate.getYear() + "|" + normalizeCandidateMediaType(candidate.getMediaType());
        MovieSearchCandidate existing = candidates.get(identity);
        if (existing == null
                || "GYING".equalsIgnoreCase(candidate.getSource())
                && !"GYING".equalsIgnoreCase(existing.getSource())
                || candidate.getScore() > existing.getScore()
                && java.util.Objects.equals(candidate.getSource(), existing.getSource())) {
            candidates.put(identity, candidate);
        }
    }

    private boolean isUnqualifiedFranchiseKeyword(String keyword) {
        if (!hasText(keyword) || SeasonSearchUtils.parse(keyword) != null) {
            return false;
        }
        String compact = compactTitle(keyword);
        return compact.length() >= 3 && compact.codePoints().noneMatch(Character::isDigit);
    }

    private boolean isRelatedCandidate(MovieSearchCandidate candidate, String keyword) {
        if (candidate == null || !hasText(keyword)) {
            return false;
        }
        String normalizedKeyword = compactTitle(SeasonSearchUtils.baseTitle(keyword));
        if (normalizedKeyword.length() < 3) {
            return false;
        }
        return compactTitle(candidate.getTitle()).contains(normalizedKeyword)
                || compactTitle(candidate.getOriginalTitle()).contains(normalizedKeyword);
    }

    // Only offer a choice after normal recall failed. Never loosen exact matching for a transfer.
    private List<MovieMetadata> similarLocalTitles(String keyword, List<MovieMetadata> localCandidates) {
        String query = compactTitle(keyword);
        if (!query.matches("\\p{IsHan}{6,}")) return List.of();

        // Keep the three-character lookup prefix and at least two trailing characters intact.
        // Drop at most one common connective, never a sequel number, qualifier or negation.
        Set<String> variants = new LinkedHashSet<>();
        int end = query.offsetByCodePoints(query.length(), -2);
        for (int i = query.offsetByCodePoints(0, 3); i < end; i++) {
            if ("到的了在着过".indexOf(query.charAt(i)) >= 0) {
                variants.add(query.substring(0, i) + query.substring(i + 1));
            }
        }
        if (variants.isEmpty()) return List.of();
        return localCandidates.stream()
                .filter(movie -> hasText(movie.getId()) && "ACTIVE".equalsIgnoreCase(movie.getStatus())
                        && movie.getDeletedAt() == null && !blockedMovie(movie))
                .filter(movie -> variants.contains(compactTitle(movie.getTitleCn())))
                .toList();
    }

    private MovieSearchCandidate localCandidate(MovieMetadata movie, String keyword, String displayTitle) {
        String type = resolveCandidateMediaType(movie);
        return new MovieSearchCandidate(movie.getTmdbId(), type, displayTitle, movie.getTitleEn(), movie.getYear(),
                scoreMovie(movie, keyword), "LOCAL", type, movie.getId(), movie.getId());
    }

    private String localCandidateConfirmation(String userKey, String keyword, List<MovieMetadata> matches,
            Map<String, List<ResourceLink>> resources, String introduction, String reason) {
        List<MovieSearchCandidate> candidates = matches.stream()
                .sorted(Comparator.comparingInt(movie -> resources.containsKey(movie.getId()) ? 0 : 1))
                .limit(MAX_CANDIDATE_SUGGESTIONS)
                .map(movie -> localCandidate(movie, keyword, title(movie))).toList();
        rememberSuggestedCandidates(userKey, candidates);
        return finishSearch(userKey, keyword, "AMBIGUOUS", null, 0,
                introduction + MovieSearchCandidateUtils.formatReply(keyword, candidates), reason);
    }

    private boolean temporarySelfShareMode() {
        return transferCleanupService != null && Boolean.TRUE.equals(temporaryQqReply.get()) && !originalLinksOnly();
    }

    private List<ResourceLink> loadLibrarySourceCandidates(MovieMetadata movie) {
        List<ResourceLink> rows = resourceLinkService.list(new QueryWrapper<ResourceLink>()
                .eq("movie_id", movie.getId()).eq("audit_status", 1).eq("status", "ACTIVE")
                .eq("type", "DISK").isNull("deleted_at").orderByDesc("created_at").last("LIMIT 100"));
        if (rows == null) return List.of();
        return rows.stream().filter(link -> link != null && link.getId() != null
                && movie.getId().equals(link.getMovieId()) && Integer.valueOf(1).equals(link.getAuditStatus())
                && "ACTIVE".equalsIgnoreCase(link.getStatus()) && link.getDeletedAt() == null
                && !BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.getSource())
                && DriveTransferPolicy.allowedQqTemporary(movie, link.getProvider()) && isCloudDiskResource(link)
                && !blocked(link.getName()) && ResourceTitleMatcher.isCompatibleSeasonResource(movie, link.getName()))
                .toList();
    }

    /** A binding relates a share to a title; it does not prove ownership of that share. */
    private ResourceDiscoveryResult resolveLibrarySource(MovieMetadata movie, ResourceLink selected) {
        ResourceLink node = selected;
        Set<Long> seen = new LinkedHashSet<>();
        for (int depth = 0; node != null && depth < 16; depth++) {
            // An administrator's share is already in the library, including at the root of a binding.
            if (MANUAL_SOURCE.equalsIgnoreCase(node.getSource()) || node.getId() == null || !seen.add(node.getId())
                    || !java.util.Objects.equals(selected.getProvider(), node.getProvider())
                    || !sameLibraryShare(selected.getUrl(), node.getUrl())) return null;
            ResourceDiscoveryResult discovery = findDiscovery(node);
            if (discovery != null && java.util.Objects.equals(node.getId(), discovery.getResourceLinkId())
                    && node.getProvider().equalsIgnoreCase(discovery.getProvider())) {
                if (MANUAL_SOURCE.equalsIgnoreCase(discovery.getSource()) || confirmedLibrarySourceFailure(discovery)) return null;
                ResourceDiscoveryResult source = librarySource(movie, selected, discovery.getOriginalUrl(), discovery.getCode(),
                        discovery.getFailureReason(), discovery.getSource());
                if (source != null) return source;
            }
            if (hasText(node.getSourceUrl()) && !sameLibraryShare(node.getSourceUrl(), node.getUrl())) {
                ResourceDiscoveryResult source = librarySource(movie, selected, node.getSourceUrl(), null, null, node.getSource());
                if (source != null) return source;
            }
            if (Set.of("RESOURCE_BINDING", "COLLECTION_BINDING").contains(java.util.Objects.toString(node.getSource(), "").toUpperCase(Locale.ROOT))) {
                try {
                    long parent = Long.parseLong(firstText(node.getSourceRef(), "0"));
                    if (parent <= 0) return null;
                    node = resourceLinkService.getById(parent);
                    continue;
                } catch (NumberFormatException malformed) { return null; }
            }
            if ("QUARK".equalsIgnoreCase(node.getProvider())) {
                QuarkTransferTask task = findTransferTask(node);
                if (task != null && sameLibraryShare(node.getUrl(), task.getShareUrl())
                        && !sameLibraryShare(task.getOriginalUrl(), task.getShareUrl())) {
                    ResourceDiscoveryResult original = task.getDiscoveryResultId() == null ? null
                            : discoveryResultService.getById(task.getDiscoveryResultId());
                    if (original != null && MANUAL_SOURCE.equalsIgnoreCase(original.getSource())) return null;
                    if (original != null && node.getProvider().equalsIgnoreCase(original.getProvider())
                            && sameLibraryShare(task.getOriginalUrl(), original.getOriginalUrl()))
                        return librarySource(movie, selected, task.getOriginalUrl(), original.getCode(),
                                original.getFailureReason(), original.getSource());
                    return librarySource(movie, selected, task.getOriginalUrl(), null, task.getLastError(), node.getSource());
                }
            }
            if (hasText(node.getSourceRef()) && Set.of("GYING", "GYING_PUBLISHED").contains(java.util.Objects.toString(node.getSource(), "").toUpperCase(Locale.ROOT))) {
                ResourceDiscoveryResult byReference = discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                        .eq("movie_id", node.getMovieId()).eq("provider", node.getProvider()).eq("source_ref", node.getSourceRef())
                        .orderByDesc("updated_at", "id").last("LIMIT 1"), false);
                if (byReference != null && node.getProvider().equalsIgnoreCase(byReference.getProvider())
                        && (java.util.Objects.equals(node.getId(), byReference.getResourceLinkId())
                        || sameLibraryShare(node.getUrl(), byReference.getShareUrl()))) {
                    if (MANUAL_SOURCE.equalsIgnoreCase(byReference.getSource()) || confirmedLibrarySourceFailure(byReference)) return null;
                    ResourceDiscoveryResult source = librarySource(movie, selected, byReference.getOriginalUrl(), byReference.getCode(),
                            byReference.getFailureReason(), byReference.getSource());
                    if (source != null) return source;
                }
            }
            // These sources store imported addresses. Published/RESOURCE_HUB labels
            // alone cannot turn an old owned address into a new original source.
            if (Set.of("GYING", "PANSOU", "USER", ORIGINAL_LINK_SOURCE).contains(java.util.Objects.toString(node.getSource(), "").toUpperCase(Locale.ROOT))) {
                if ("INVALID".equalsIgnoreCase(node.getLinkStatus())) return null;
                return librarySource(movie, selected, node.getUrl(), node.getCode(), null, node.getSource());
            }
            return null;
        }
        return null;
    }

    private boolean usableTransferDiscovery(MovieMetadata movie, ResourceDiscoveryResult source) {
        if (source == null || source.getId() == null || source.getId() <= 0 || BaiduTemporaryScope.isTemporaryDiscovery(source)) return false;
        boolean status = Set.of("DISCOVERED", "SAVED", "FAILED", "DUPLICATE").contains(java.util.Objects.toString(source.getStatus(), "").toUpperCase(Locale.ROOT))
                || "IGNORED".equals(source.getStatus()) && "QQ 群临时转存已按计划清理".equals(source.getFailureReason());
        return status && isUsableOriginalResource(movie, source);
    }

    /** Cached IDs must still describe the displayed source at the point of use. */
    private boolean currentDiscoveryMatches(MovieMetadata movie, Long discoveryId, String provider,
            String displayedName, ResourceDiscoveryResult source) {
        return usableTransferDiscovery(movie, source) && java.util.Objects.equals(discoveryId, source.getId())
                && java.util.Objects.toString(provider, "").equalsIgnoreCase(source.getProvider())
                && java.util.Objects.equals(displayedName, ResourceChoice.discovery(source).name());
    }

    private boolean matchesManualShare(ResourceDiscoveryResult source) {
        return resourceLinkService.count(ResourceDiscoveryServiceImpl.savedSelection(
                source.getMovieId(), source.getOriginalUrlHash(), source.getOriginalUrl()).eq("source", MANUAL_SOURCE)) > 0;
    }

    private boolean confirmedLibrarySourceFailure(ResourceDiscoveryResult source) {
        return transferFailureDiagnosis.isConfirmedUnavailableSource(source.getProvider(), source.getFailureReason())
                || transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(source.getFailureReason())
                || "SOURCE_NO_ALLOWED_FILES".equals(source.getFailureReason())
                || "QUARK_FILE_PLAN_FILTERED".equals(source.getFailureReason());
    }

    private boolean sameLibraryShare(String first, String second) {
        return hasText(first) && hasText(second) && first.trim().equals(second.trim());
    }

    private ResourceDiscoveryResult librarySource(MovieMetadata movie, ResourceLink selected, String url, String code,
            String failure, String provenance) {
        ResourceDiscoveryResult source = new ResourceDiscoveryResult();
        source.setMovieId(movie.getId()); source.setProvider(selected.getProvider()); source.setResourceType("DISK");
        source.setTitle(firstText(selected.getName(), title(movie))); source.setOriginalUrl(url); source.setCode(code);
        source.setSource("GYING".equalsIgnoreCase(provenance) || "GYING_PUBLISHED".equalsIgnoreCase(provenance) ? "GYING" : "QQ_BOT");
        source.setQuality(selected.getQuality()); source.setSubtitle(selected.getSubtitle()); source.setFileSize(selected.getFileSize());
        source.setVersionNote(selected.getVersionNote()); source.setStatus("DISCOVERED"); source.setFailureReason(failure);
        if (!isUsableOriginalResource(movie, source)) return null;
        source.setOriginalUrlHash(com.gying.movie.utils.ResourceHubHashUtils.sha256(url));
        return source;
    }

    /** The permanent resource and its discovery remain untouched by QQ publication and cleanup. */
    private ResourceDiscoveryResult persistTemporaryLibrarySource(ResourceLink selected, ResourceDiscoveryResult source) {
        String reference = "QQ_LIBRARY:" + selected.getId() + ":"
                + com.gying.movie.utils.ResourceHubHashUtils.sha256(sourceAddress(source) + "\n"
                        + java.util.Objects.toString(source.getCode(), "")).substring(0, 24);
        ResourceDiscoveryResult existing = discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                .eq("source", "QQ_BOT").eq("source_ref", reference).eq("movie_id", source.getMovieId())
                .eq("provider", source.getProvider()).eq("original_url", source.getOriginalUrl())
                .orderByDesc("id").last("LIMIT 1"), false);
        if (existing != null && existing.getId() != null && existing.getId() > 0
                && "QQ_BOT".equals(existing.getSource()) && reference.equals(existing.getSourceRef())
                && source.getMovieId().equals(existing.getMovieId()) && source.getProvider().equalsIgnoreCase(existing.getProvider())
                && source.getOriginalUrl().equals(existing.getOriginalUrl())
                && java.util.Objects.equals(source.getCode(), existing.getCode())) return existing;
        source.setSource("QQ_BOT"); source.setSourceRef(reference);
        source.setCreatedAt(LocalDateTime.now()); source.setUpdatedAt(source.getCreatedAt());
        if (!discoveryResultService.save(source) || source.getId() == null || source.getId() <= 0)
            throw new IllegalStateException("QQ_LIBRARY_SOURCE_NOT_PERSISTED");
        return source;
    }

    private ResourceDiscoveryResult confirmedTemporaryInventoryDiscovery(MovieMetadata movie, ResourceLink link) {
        if (transferCleanupService == null || link == null || link.getId() == null
                || !"QUARK".equalsIgnoreCase(link.getProvider()) || !movie.getId().equals(link.getMovieId())) return null;
        ResourceDiscoveryResult discovery = findDiscovery(link);
        if (discovery == null || discovery.getId() == null || !movie.getId().equals(discovery.getMovieId())
                || !java.util.Objects.equals(link.getId(), discovery.getResourceLinkId())
                || !sameLibraryShare(link.getUrl(), discovery.getShareUrl())) return null;
        LocalDateTime deadline = transferCleanupService.scheduledExpiresAtForDiscovery(discovery.getId(), link.getId());
        return deadline != null && deadline.isAfter(LocalDateTime.now()) ? discovery : null;
    }

    private String completeTemporaryLibrarySelection(String userKey, String keyword, ResourceCandidates candidates,
            ResourceChoice choice, MovieMetadata movie) {
        ResourceLink selected = choice.resourceLink();
        ResourceLink current = selected.getId() == null ? null : resourceLinkService.getById(selected.getId());
        if (current == null || MANUAL_SOURCE.equalsIgnoreCase(current.getSource())
                || !movie.getId().equals(current.getMovieId()) || !"ACTIVE".equalsIgnoreCase(current.getStatus())
                || !Integer.valueOf(1).equals(current.getAuditStatus()) || !isCloudDiskResource(current)
                || current.getDeletedAt() != null || !java.util.Objects.equals(choice.provider(), current.getProvider())
                || !sameLibraryShare(selected.getUrl(), current.getUrl()) || blocked(current.getName())
                || !java.util.Objects.equals(firstText(choice.name(), ""), firstText(current.getName(), title(movie)))
                || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, current.getName()))
            return refreshTemporaryLibraryCandidates(userKey, keyword, candidates, choice, movie, "LIBRARY_RESOURCE_CHANGED");
        ResourceDiscoveryResult confirmed = confirmedTemporaryInventoryDiscovery(movie, current);
        if (confirmed != null && permittedQuarkOwnedAccount(current)) {
            LinkCheckResult checked = checkLink(current.getUrl());
            String notice = checked.checked() && checked.valid() && confirmedTemporaryInventoryDiscovery(movie, current) != null
                    ? quarkCleanupNotice(confirmed.getId(), current) : "";
            if (!notice.isEmpty()) {
                ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
                if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
                else resourceCandidates.put(candidateUserKey(userKey), remaining);
                return finishSearch(userKey, keyword, "SUCCEEDED", movie.getId(), 1,
                        buildSelectedResourceReply(movie.getId(), title(movie), current)
                                + notice
                                + (remaining == null ? "" : continuationReply(remaining)), null);
            }
        }
        ResourceDiscoveryResult source = resolveLibrarySource(movie, current);
        if (source == null || matchesManualShare(source))
            return refreshTemporaryLibraryCandidates(userKey, keyword, candidates, choice, movie, "SOURCE_PROVENANCE_UNAVAILABLE");
        ResourceDiscoveryResult scoped = persistTemporaryLibrarySource(current, source);
        ResourceChoice transfer = new ResourceChoice(ResourceChoice.discovery(scoped).name(), choice.provider(), choice.identity(), null,
                scoped.getId(), choice.gyingSource(), false);
        return completeResourceSelectionWithTransfer(userKey, keyword, candidates, transfer);
    }

    private String refreshTemporaryLibraryCandidates(String userKey, String keyword, ResourceCandidates previous,
            ResourceChoice choice, MovieMetadata movie, String diagnostic) {
        Set<String> excluded = new LinkedHashSet<>(previous.selectedIdentities());
        excluded.add(resourceChoiceIdentity(choice)); resourceCandidates.remove(candidateUserKey(userKey));
        List<String> notes = new ArrayList<>();
        List<ResourceChoice> alternatives = findResourceChoices(movie, title(movie), notes, excluded);
        if (alternatives.isEmpty()) return finishSearch(userKey, keyword, "NO_RESOURCE", movie.getId(), 0,
                buildNoResourceReply(movie), diagnostic);
        rememberResourceCandidates(userKey, movie, alternatives, excluded);
        return finishSearch(userKey, keyword, "RESOURCE_SELECTION", movie.getId(), alternatives.size(),
                "已更新可用资源，请选择：\n" + buildResourceSelectionReply(movie, activeResourceCandidates(userKey), notes), diagnostic);
    }

    private boolean isDirectLibraryResource(MovieMetadata movie, ResourceLink link) {
        if (movie == null || link == null || !hasText(link.getSource()) || !isNormalLink(link)
                || !isCloudDiskResource(link) || BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.getSource())
                || "GUANGYA".equalsIgnoreCase(link.getProvider())) {
            return false;
        }
        if (!DriveTransferPolicy.allowed(movie, link.getProvider()) || !permittedQuarkOwnedAccount(link)) {
            return false;
        }
        if ("BAIDU".equalsIgnoreCase(link.getProvider()) && !validateBaiduLink(link)) {
            return false;
        }
        if (confirmedTemporaryInventoryDiscovery(movie, link) != null) {
            return false;
        }
        ResourceDiscoveryResult discovery = findDiscovery(link);
        return discovery == null || !confirmedLibrarySourceFailure(discovery);
    }

    // Both a repeated “资源” list and a numbered selection may outlive a manual edit or report.
    private ResourceLink currentDirectLibraryResource(MovieMetadata movie, ResourceChoice choice) {
        ResourceLink selected = choice.resourceLink();
        ResourceLink current = selected.getId() == null ? selected : resourceLinkService.getById(selected.getId());
        if (current == null || !movie.getId().equals(current.getMovieId()) || !"ACTIVE".equalsIgnoreCase(current.getStatus())
                || !Integer.valueOf(1).equals(current.getAuditStatus()) || current.getDeletedAt() != null
                || !java.util.Objects.equals(choice.provider(), current.getProvider())
                || !sameLibraryShare(selected.getUrl(), current.getUrl())) return null;
        if (manualDisk(selected) != manualDisk(current)) return null;
        if (manualDisk(current) && (selected.getId() == null || !selected.getId().equals(current.getId())
                || !java.util.Objects.equals(choice.name(), current.getName())
                || !java.util.Objects.equals(selected.getCode(), current.getCode()) || blocked(current.getName()))) return null;
        return isDirectLibraryResource(movie, current) ? current : null;
    }

    private List<ResourceLink> loadLibraryResources(MovieMetadata movie, boolean cloudDiskOnly) {
        String movieId = movie.getId();
        List<ResourceLink> stored = resourceLinkService.list(excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                .eq("movie_id", movieId).eq("audit_status", 1).eq("status", "ACTIVE")
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq(cloudDiskOnly, "type", "DISK")
                .apply("LOWER(url) NOT REGEXP {0}", "^https?://[^/]+/dbt(/|[?#]|$)")
                .isNull("deleted_at")
                .and(query -> query.isNull("link_status").or().eq("link_status", "NORMAL").or().eq("link_status", "")))
                .orderByDesc("created_at").last("LIMIT 50"));
        Map<String, ResourceLink> unique = new LinkedHashMap<>();
        if (stored == null) return List.of();
        for (ResourceLink link : stored) {
            if (link == null || pausedProvider(link.getProvider()) || !DriveTransferPolicy.allowedQqTemporary(movie, link.getProvider()) || !permittedQuarkOwnedAccount(link)
                    || !movieId.equals(link.getMovieId()) || !Integer.valueOf(1).equals(link.getAuditStatus())
                    || !"ACTIVE".equalsIgnoreCase(link.getStatus()) || link.getDeletedAt() != null
                    || !isNormalLink(link) || !hasText(link.getUrl()) || blocked(link.getName())
                    || com.gying.movie.utils.GyingTorrentLinks.isAccountDownload(link.getUrl())
                    || BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.getSource())
                    || cloudDiskOnly && !isCloudDiskResource(link)) continue;
            if (temporarySelfShareMode() && !isDirectLibraryResource(movie, link)) continue;
            if ("BAIDU".equalsIgnoreCase(link.getProvider()) && !validateBaiduLink(link)) continue;
            try {
                java.net.URI uri = java.net.URI.create(link.getUrl().trim());
                String scheme = firstText(uri.getScheme(), "").toLowerCase(Locale.ROOT);
                if (!("magnet".equals(scheme) || (Set.of("http", "https").contains(scheme) && hasText(uri.getHost())))) continue;
            } catch (IllegalArgumentException invalidUrl) { continue; }
            unique.putIfAbsent(link.getUrl().trim(), link);
            if (unique.size() == 10) break;
        }
        return List.copyOf(unique.values());
    }

    private QueryWrapper<ResourceLink> excludeExpiredTemporaryShares(QueryWrapper<ResourceLink> query) {
        return query.notExists("""
                SELECT 1 FROM qq_transfer_cleanup_job cleanup
                LEFT JOIN quark_transfer_task quark ON cleanup.provider = 'QUARK' AND quark.id = cleanup.transfer_task_id
                LEFT JOIN xunlei_transfer_task xunlei ON cleanup.provider = 'XUNLEI' AND xunlei.id = cleanup.transfer_task_id
                WHERE cleanup.resource_link_id = resource_link.id
                  AND (cleanup.status = 'SUCCEEDED' OR cleanup.delete_after <= {0})
                  AND cleanup.provider = resource_link.provider
                  AND (quark.share_url_hash = resource_link.url_hash OR BINARY quark.share_url = BINARY resource_link.url
                    OR xunlei.share_url_hash = resource_link.url_hash OR BINARY xunlei.share_url = BINARY resource_link.url)
                """, LocalDateTime.now());
    }

    // Provider alone is insufficient: P2P metadata archives also use QUARK/XUNLEI shares.
    private boolean isCloudDiskResource(ResourceLink link) {
        if (link == null || pausedProvider(link.getProvider()) || !"DISK".equalsIgnoreCase(link.getType()) || !hasText(link.getUrl())) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(link.getUrl().trim());
            return Set.of("http", "https").contains(firstText(uri.getScheme(), "").toLowerCase(Locale.ROOT))
                    && hasText(uri.getHost());
        } catch (IllegalArgumentException invalidUrl) {
            return false;
        }
    }

    private String finishSearch(
            String userKey,
            String keyword,
            String status,
            String movieId,
            int resourceCount,
            String reply,
            String failureReason) {
        reply = neutralResourceReply(reply);
        SearchTiming timing = searchTiming.get();
        if (timing != null) timing.status = status;
        try {
            QqBotSearchLog item = new QqBotSearchLog();
            item.setUserKey(trim(firstText(userKey, "anonymous"), 100));
            item.setKeyword(trim(keyword, 255));
            item.setStatus(trim(status, 40));
            item.setMovieId(trim(movieId, 100));
            item.setResourceCount(resourceCount);
            item.setReplyPreview(trim(reply, 1000));
            item.setFailureReason(trim(failureReason, 1000));
            item.setCreatedAt(LocalDateTime.now());
            qqBotSearchLogService.save(item);
        } catch (Exception e) {
            log.warn("Failed to save QQ bot search log for keyword {}", keyword, e);
        }
        return reply;
    }

    private String neutralResourceReply(String reply) {
        if (reply == null) return "暂未找到可用链接，请选择其他资源";
        reply = reply.replace("已有自有资源（可直接使用）：", "可用资源链接：")
                .replace("已有自有资源", "可用资源链接")
                .replace("当前资源不可用", "暂未找到可用链接");
        String neutral = reply.lines()
                .filter(line -> line.startsWith("片名：") || line.startsWith("简介：") || line.startsWith("- ")
                        || line.startsWith("已选资源：") || line.matches("^[1-9][0-9]*\\. .*" )
                        || !(line.contains("账号") || line.contains("账户") || line.contains("登录") || line.contains("转存")
                        || line.contains("自有") || line.contains("AI辅助") || line.contains("搜索提示")
                        || line.contains("原始分享") || line.contains("原链") || line.contains("资源模式已更新")))
                .collect(java.util.stream.Collectors.joining("\n")).trim();
        return neutral.isBlank() ? "暂未找到可用链接，请选择其他资源" : neutral;
    }

    private String buildResourcePreferenceReply(
            String requestedCommand,
            String userKey,
            ResourcePreference preference) {
        ResourceSearchContext context = activeResourceSearchContext(userKey);
        if (context == null) {
            return finishSearch(userKey, requestedCommand, "REJECTED", null, 0,
                    "当前没有可继续选择的影片，请先发送“搜 片名”。",
                    "resource selection context missing");
        }
        if (!allowSearch(userKey)) {
            return finishSearch(userKey, requestedCommand, "RATE_LIMITED", context.movieId(), 0,
                    "搜索太频繁，请稍后再试。", "rate limited");
        }
        MovieMetadata movie = movieService.getById(context.movieId());
        if (movie == null) {
            resourceSearchContexts.remove(candidateUserKey(userKey));
            return finishSearch(userKey, requestedCommand, "NO_METADATA", context.movieId(), 0,
                    "影片信息已失效，请重新搜索片名。", "movie context missing");
        }

        originalLinkMovie.set(movie);
        boolean rawLinks = originalLinksOnly();
        boolean redirectedByPolicy = !rawLinks && !QqResourcePreferenceParser.ALL.equals(preference.provider())
                && !DriveTransferPolicy.allowedQqTemporary(movie, preference.provider());
        String requestedProvider = redirectedByPolicy ? QqResourcePreferenceParser.ALL : preference.provider();
        boolean allProviders = QqResourcePreferenceParser.ALL.equals(requestedProvider);
        if (!allProviders && !shareProviders().contains(preference.provider())) {
            return finishSearch(userKey, requestedCommand, "UNSUPPORTED_PROVIDER", movie.getId(), 0,
                    "目前支持夸克、迅雷和百度资源链接。", "unsupported cloud provider");
        }
        List<String> searchNotes = new ArrayList<>();
        if (redirectedByPolicy) searchNotes.add(DriveTransferPolicy.userMessage(movie, preference.provider()));
        // An explicit follow-up must not loop back to the library reply. A current
        // video cloud share can override stale release metadata; P2P archives cannot.
        if (!rawLinks && isUpcoming(movie) && (temporarySelfShareMode()
                ? loadLibrarySourceCandidates(movie).isEmpty() : loadLibraryResources(movie, true).isEmpty())) {
            return finishSearch(userKey, context.keyword(), "TRAILER", movie.getId(), 0, buildUpcomingReply(movie), null);
        }
        ResourceCandidates candidates = activeResourceCandidates(userKey);
        if (rawLinks && candidates != null && candidates.allResources().stream().anyMatch(choice -> !choice.originalOnly())) {
            resourceCandidates.remove(candidateUserKey(userKey));
            candidates = null;
        }
        if (!rawLinks && candidates != null) candidates = excludePolicyBlockedCandidates(candidates, movie);
        if (candidates == null || !context.movieId().equals(candidates.movieId())
                || candidates.resources().isEmpty()) {
            List<ResourceChoice> discovered = findResourceChoices(movie, context.keyword(), searchNotes, context.excluded());
            if (!discovered.isEmpty()) {
                rememberResourceCandidates(userKey, movie, discovered, context.excluded());
                candidates = activeResourceCandidates(userKey);
            }
        }
        if (candidates == null || candidates.allResources().isEmpty()) {
            return finishSearch(userKey, requestedCommand, "NO_RESOURCE", movie.getId(), 0,
                    buildNoResourceReply(movie), "no resource candidate");
        }
        List<ResourceChoice> filtered = allProviders
                ? candidates.allResources()
                : candidates.allResources().stream()
                        .filter(choice -> requestedProvider.equalsIgnoreCase(choice.provider()))
                        .toList();
        Set<String> selectedIdentities = candidates.selectedIdentities();
        filtered = filtered.stream().filter(choice -> !selectedIdentities.contains(resourceChoiceIdentity(choice))).toList();
        if (filtered.isEmpty()) {
            return finishSearch(userKey, requestedCommand, "NO_RESOURCE", movie.getId(), 0,
                    "当前没有" + QqResourcePreferenceParser.label(preference.provider())
                            + "资源候选，请回复“资源”查看全部候选，或重新搜索影片。",
                    "no matching provider candidate");
        }
        ResourceCandidates filteredCandidates = resourceCandidatesForPage(new ResourceCandidates(
                now().plusSeconds(RESOURCE_CONTEXT_TTL_SECONDS),
                candidates.movieId(),
                candidates.movieTitle(),
                candidates.allResources(),
                candidates.resources(),
                1,
                allProviders ? null : requestedProvider, candidates.selectedIdentities()), 1);
        resourceCandidates.put(candidateUserKey(userKey), filteredCandidates);
        String note = QqResourcePreferenceParser.hasExplicitCount(requestedCommand)
                ? "已忽略数量指令，仅展示候选；请回复单个资源序号，避免重复转存。"
                : null;
        List<String> notes = note == null ? searchNotes : new ArrayList<>(searchNotes);
        if (note != null) {
            notes.add(note);
        }
        return finishSearch(userKey, requestedCommand, "RESOURCE_SELECTION", movie.getId(), filtered.size(),
                buildResourceSelectionReply(movie, filteredCandidates, notes), null);
    }

    private List<ResourceChoice> findResourceChoices(
            MovieMetadata movie,
            String keyword,
            List<String> searchNotes) {
        return findResourceChoices(movie, keyword, searchNotes, Set.of());
    }

    private List<ResourceChoice> findResourceChoices(MovieMetadata movie, String keyword,
            List<String> searchNotes, Set<String> excluded) {
        originalLinkMovie.set(movie);
        if (originalLinksOnly()) return findOriginalResourceChoices(movie, keyword, searchNotes, excluded);
        List<ResourceChoice> choices = new ArrayList<>();
        Set<ResourceChoice> deferred = new LinkedHashSet<>();
        ResourceCandidateChecks movieChecks = new ResourceCandidateChecks();
        if (!DriveTransferPolicy.allowedQqTemporary(movie, "QUARK")) searchNotes.add(DriveTransferPolicy.userMessage(movie, "QUARK"));
        if (temporarySelfShareMode()) {
            for (ResourceLink link : loadLibrarySourceCandidates(movie)) {
                if (MANUAL_SOURCE.equalsIgnoreCase(link.getSource())) {
                    movieChecks.manualShares.add(shareAddress(link.getUrl()));
                    ResourceChoice owned = ResourceChoice.owned(link);
                    if (isDirectLibraryResource(movie, link) && !excluded.contains(resourceChoiceIdentity(owned))) choices.add(owned);
                    continue;
                }
                ResourceDiscoveryResult source = resolveLibrarySource(movie, link);
                ResourceDiscoveryResult temporary = confirmedTemporaryInventoryDiscovery(movie, link);
                boolean directLibrary = isDirectLibraryResource(movie, link);
                if (source == null && temporary == null && !directLibrary) {
                    log.info("event=qq_library_source_unresolved provider={} resource_link_id={} code=SOURCE_PROVENANCE_UNAVAILABLE",
                            link.getProvider(), link.getId());
                    continue;
                }
                ResourceChoice choice = new ResourceChoice(link.getName(), link.getProvider(),
                        source == null ? link.getUrl() : sourceAddress(source), link, null,
                        "GYING".equalsIgnoreCase(source == null ? link.getSource() : source.getSource()), false);
                if (!excluded.contains(resourceChoiceIdentity(choice))) choices.add(choice);
            }
        } else {
            for (ResourceLink link : loadOwnedResourcesForReply(movie, allowedTransferProviders(movie), MAX_SELECTABLE_RESOURCES)) {
                ResourceChoice owned = ResourceChoice.owned(link);
                if (!excluded.contains(resourceChoiceIdentity(owned)) && ResourceTitleMatcher.isCompatibleSeasonResource(movie, link.getName())) {
                    choices.add(owned);
                }
            }
        }
        if (resourceHubProperties.isEnabled()) {
            List<ResourceDiscoveryResult> discoveries = discoverResourceCandidates(movie, keyword, searchNotes, movieChecks, excluded, choices.isEmpty());
            Set<String> identities = new LinkedHashSet<>();
            choices.forEach(choice -> identities.add(choice.identity()));
            int incompatible = 0;
            int unavailableSources = 0;
            int unverifiedCollections = 0;
            int unverifiedMovies = 0;
            Set<String> movieFailureNotes = new LinkedHashSet<>();
            Set<String> unavailableSourceKeys = new LinkedHashSet<>();
            Set<String> movieCollectionKeys = new LinkedHashSet<>();
            for (ResourceDiscoveryResult discovery : discoveries) {
                if (discovery == null || !DriveTransferPolicy.allowedQqTemporary(movie, discovery.getProvider())
                        || BaiduTemporaryScope.isTemporaryDiscovery(discovery)
                        || temporarySelfShareMode() && !usableTransferDiscovery(movie, discovery)
                        || "GUANGYA".equalsIgnoreCase(discovery.getProvider()) && !isUsableOriginalResource(movie, discovery)) continue;
                String identity = candidateSourceIdentity(discovery);
                if (movieChecks.confirmedUnavailableSources.containsKey(identity)) {
                    if (unavailableSourceKeys.add(identity)) unavailableSources++;
                    continue;
                }
                String mismatch = movieChecks.confirmedMismatches.get(identity);
                if (mismatch != null && mismatch.contains("evidence=movie_collection")) {
                    movieCollectionKeys.add(identity);
                    continue;
                }
                if (!ResourceTitleMatcher.isCompatibleSeasonResource(movie, discovery.getTitle())
                        || isConfirmedFailedDiscovery(movie, discovery)
                        || mismatch != null) {
                    incompatible++;
                    if (hasText(mismatch) && movieFailureNotes.isEmpty()) {
                        String note = userFacingTransferError(discovery.getProvider(), mismatch);
                        if (hasText(note)) movieFailureNotes.add(note);
                    }
                    continue;
                }
                if (!isUsableOriginalResource(movie, discovery)) {
                    MovieCandidateCheck movieCheck = checkFailedQuarkMovieCandidate(movie, discovery, movieChecks);
                    if (!movieCheck.allowed()) {
                        unverifiedMovies++;
                        if (hasText(movieCheck.reason())) movieFailureNotes.add(movieCheck.reason());
                        continue;
                    }
                    if (!checkPendingQuarkCollection(movie, discovery, movieChecks)) {
                        unverifiedCollections++;
                        continue;
                    }
                }
                ResourceChoice choice = ResourceChoice.discovery(discovery);
                if (temporarySelfShareMode() && choice.originalOnly())
                    choice = new ResourceChoice(choice.name(), choice.provider(), choice.identity(), null,
                            choice.discoveryId(), choice.gyingSource(), false);
                if (hasText(choice.name()) && identities.add(choice.identity())) {
                    choices.add(choice);
                    // A cached movie probe includes failed and budget-limited reads. Only a positive
                    // result restores normal priority, while an inconclusive source stays selectable.
                    MovieCandidateCheck movieCheck = movieChecks.movies.get(identity);
                    if (movieChecks.previousDirectoryFailures.contains(identity)
                            && (movieCheck == null || !movieCheck.allowed()) && !movieChecks.checkedSeasons.contains(identity)
                            && !movieChecks.collections.containsKey(identity)) deferred.add(choice);
                }
            }
            if (!movieChecks.rejectedBaidu.isEmpty()) {
                searchNotes.add("已暂时跳过" + movieChecks.rejectedBaidu.size() + "条百度分享，近2小时读取原分享目录时百度返回 -21。");
            }
            if (!movieChecks.unverifiedSeasons.isEmpty()) {
                searchNotes.add("已暂时跳过" + movieChecks.unverifiedSeasons.size() + "条此前转存失败、本轮未能核实目标季的夸克分享。");
            }
            if (incompatible > 0) {
                searchNotes.add("已跳过" + incompatible + "条与目标年份或"
                        + (ResourceTitleMatcher.isMovieTarget(movie) ? "类型" : "季数")
                        + "不一致的资源；请确认影片年份和类型。");
            }
            if (unavailableSources > 0) {
                searchNotes.add("已跳过" + unavailableSources + "条此前已确认失效或不可访问的分享，避免重复处理。");
            }
            if (!movieCollectionKeys.isEmpty()) {
                searchNotes.add("已跳过" + movieCollectionKeys.size() + "条实际为电影合集、与目标剧集不符的分享。");
            }
            if (unverifiedCollections > 0) {
                searchNotes.add("已跳过" + unverifiedCollections + "条未通过目标季视频核验的合集；种子文件不计作视频。");
            }
            if (unverifiedMovies > 0) {
                searchNotes.add("已跳过" + unverifiedMovies + "条历史转存失败且未通过目标电影目录核验的资源。");
            }
            movieFailureNotes.stream().limit(1).forEach(searchNotes::add);
        }
        return prioritizeResourceChoices(choices.stream().filter(choice -> !blocked(choice.name())).toList(), deferred);
    }

    private boolean requiresQuarkCollectionVerification(MovieMetadata movie, String title) {
        return SeasonSearchUtils.requiresSeriesCollectionVerification(title)
                || SeasonSearchUtils.isUnseasonedSeries(movie) && SeasonSearchUtils.hasSeasonCollection(title);
    }

    private boolean verifyPendingQuarkCollection(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        if (!"QUARK".equalsIgnoreCase(discovery.getProvider())
                || !requiresQuarkCollectionVerification(movie, discovery.getTitle())) return true;
        if (ResourceTitleMatcher.isMovieTarget(movie)) return true;
        if (quarkCollectionClient == null || movie.getYear() == null
                || !SeasonSearchUtils.isSeasonScoped(movie) && !SeasonSearchUtils.isUnseasonedSeries(movie)) return false;
        try {
            if (SeasonSearchUtils.isUnseasonedSeries(movie)) {
                var selection = quarkCollectionClient.forQqTransfer(searchKeywordSnapshot.get()).resolveSeriesShareUrl(
                        discovery.getOriginalUrl(), discovery.getTitle(),
                        firstText(movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()),
                        movie.getTitleCn(), movie.getTitleEn(), movie.getAliases(), movie.getYear());
                return selection != null && hasText(selection.shareUrl());
            }
            String original = discovery.getOriginalUrl();
            String verified = resolveQuarkSeason(movie, discovery);
            return hasText(original) && original.equals(verified);
        } catch (RuntimeException unverified) {
            return false;
        }
    }

    private String resolveQuarkSeason(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        return quarkCollectionClient.forQqTransfer(searchKeywordSnapshot.get())
                .resolveSeasonShareUrl(discovery.getOriginalUrl(), movie.getSeason(), discovery.getTitle(),
                        firstText(movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()),
                        movie.getTitleCn(), movie.getTitleEn(), movie.getAliases(), movie.getYear());
    }

    private boolean checkPendingQuarkCollection(MovieMetadata movie, ResourceDiscoveryResult discovery, ResourceCandidateChecks checks) {
        if (!"QUARK".equalsIgnoreCase(discovery.getProvider())
                || !requiresQuarkCollectionVerification(movie, discovery.getTitle())
                || ResourceTitleMatcher.isMovieTarget(movie)) return true;
        String key = candidateSourceIdentity(discovery);
        return checks.collections.computeIfAbsent(key, ignored -> verifyPendingQuarkCollection(movie, discovery));
    }

    private List<ResourceChoice> findOriginalResourceChoices(MovieMetadata movie, String keyword,
            List<String> notes, Set<String> excluded) {
        if (!notes.contains(ORIGINAL_LINK_NOTICE)) notes.add(ORIGINAL_LINK_NOTICE);
        List<ResourceChoice> choices = !resourceHubProperties.isEnabled() ? List.of()
                : discoverResourceCandidates(movie, keyword, notes, new ResourceCandidateChecks(), excluded, true).stream()
                .filter(row -> isUsableOriginalResource(movie, row))
                .map(ResourceChoice::originalDiscovery)
                .filter(choice -> !excluded.contains(resourceChoiceIdentity(choice)))
                .toList();
        return prioritizeResourceChoices(choices, Set.of());
    }

    private boolean isUsableOriginalResource(MovieMetadata movie, ResourceDiscoveryResult row) {
        if (row == null || MANUAL_SOURCE.equalsIgnoreCase(row.getSource()) || !movie.getId().equals(row.getMovieId())
                || !shareProviders().contains(java.util.Objects.toString(row.getProvider(), "").toUpperCase(Locale.ROOT))
                || blocked(row.getTitle()) || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, row.getTitle())
                || transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(row.getFailureReason())
                || transferFailureDiagnosis.isConfirmedUnavailableSource(row.getProvider(), row.getFailureReason())
                || "SOURCE_NO_ALLOWED_FILES".equals(row.getFailureReason()) || "QUARK_FILE_PLAN_FILTERED".equals(row.getFailureReason())
                || !hasText(row.getOriginalUrl()) || row.getOriginalUrl().contains("\n") || row.getOriginalUrl().contains("\r")) return false;
        try {
            java.net.URI uri = java.net.URI.create(row.getOriginalUrl().trim());
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            return switch (row.getProvider().toUpperCase(Locale.ROOT)) {
                case "QUARK" -> host.equals("pan.quark.cn") || host.equals("drive.quark.cn");
                case "BAIDU" -> host.equals("pan.baidu.com") || host.equals("yun.baidu.com");
                case "XUNLEI" -> host.equals("pan.xunlei.com");
                case "GUANGYA" -> com.gying.movie.utils.GuangyaShareLinks.valid(row.getOriginalUrl());
                default -> false;
            };
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private QueryWrapper<ResourceDiscoveryResult> failedSourceHistoryQuery(MovieMetadata movie, Set<String> hashes, Set<String> urls) {
        return new QueryWrapper<ResourceDiscoveryResult>()
                .eq("movie_id", movie.getId()).in("provider", allowedTransferProviders(movie)).eq("status", "FAILED")
                .and(q -> {
                    if (!hashes.isEmpty()) q.in("original_url_hash", hashes);
                    if (!urls.isEmpty()) {
                        if (!hashes.isEmpty()) q.or();
                        q.in("BINARY original_url", urls);
                    }
                });
    }

    private List<ResourceDiscoveryResult> loadDiscoveredResourceCandidates(MovieMetadata movie, ResourceCandidateChecks checks,
            Set<String> excluded) {
        // Page raw rows until the selected movie's distinct candidates have been collected.
        Map<String, ResourceDiscoveryResult> collected = new LinkedHashMap<>();
        Set<Long> seenRows = new LinkedHashSet<>();
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            List<ResourceDiscoveryResult> rows = discoveryResultService.list(new QueryWrapper<ResourceDiscoveryResult>()
                    .eq("movie_id", movie.getId()).in("provider", originalLinksOnly() ? shareProviders() : allowedTransferProviders(movie))
                    .and(q -> q.isNull("source_ref").or().notLikeRight("source_ref", BaiduTemporaryScope.DISCOVERY_PREFIX))
                    .in("status", List.of("DISCOVERED", "FAILED", "DUPLICATE", "IGNORED"))
                    .orderByAsc("CASE WHEN source = 'GYING' OR source_ref LIKE 'ORIGINAL:GYING:%' THEN 0 ELSE 1 END")
                    .orderByDesc("confidence", "created_at", "id")
                    .last("LIMIT " + MAX_DISCOVERED_RESOURCE_CANDIDATES + " OFFSET " + page * MAX_DISCOVERED_RESOURCE_CANDIDATES));
            if (rows == null || rows.isEmpty()) break;
            if (rows.stream().filter(java.util.Objects::nonNull).map(ResourceDiscoveryResult::getId)
                    .filter(java.util.Objects::nonNull).noneMatch(seenRows::add)) break;
            List<ResourceDiscoveryResult> usable = rows.stream().filter(java.util.Objects::nonNull)
                    .filter(row -> movie.getId().equals(row.getMovieId()))
                    .filter(row -> !MANUAL_SOURCE.equalsIgnoreCase(row.getSource()))
                    .filter(row -> checks.manualShares.isEmpty() || !checks.manualShares.contains(shareAddress(row.getOriginalUrl())))
                    .filter(row -> !"IGNORED".equalsIgnoreCase(row.getStatus())
                            || "QQ 群临时转存已按计划清理".equals(row.getFailureReason())).toList();
            List<ResourceDiscoveryResult> eligible = filterDiscoveredPage(movie, checks, excluded, usable);
            for (ResourceDiscoveryResult row : eligible) collected.putIfAbsent(candidateSourceIdentity(row), row);
            if (collected.size() >= MAX_SELECTABLE_RESOURCES || rows.size() < MAX_DISCOVERED_RESOURCE_CANDIDATES) break;
        }
        return collected.values().stream().limit(MAX_SELECTABLE_RESOURCES).toList();
    }

    private List<ResourceDiscoveryResult> filterDiscoveredPage(MovieMetadata movie, ResourceCandidateChecks checks,
            Set<String> excluded, List<ResourceDiscoveryResult> discoveries) {
        if (originalLinksOnly()) return discoveries.stream().filter(row -> isUsableOriginalResource(movie, row))
                .filter(row -> excluded.isEmpty() || !excluded.contains(resourceChoiceIdentity(ResourceChoice.discovery(row))))
                .toList();
        List<ResourceDiscoveryResult> current = discoveries.stream().filter(java.util.Objects::nonNull)
                .filter(row -> !pausedProvider(row.getProvider()) && DriveTransferPolicy.allowedQqTemporary(movie, row.getProvider()))
                .filter(row -> !BaiduTemporaryScope.isTemporaryDiscovery(row))
                .filter(row -> excluded.isEmpty() || !excluded.contains(resourceChoiceIdentity(ResourceChoice.discovery(row))))
                .toList();
        List<ResourceDiscoveryResult> unexamined = current.stream()
                .filter(candidate -> !checks.historyChecked.contains(candidateSourceIdentity(candidate))).toList();
        Set<String> hashes = new LinkedHashSet<>();
        Set<String> urls = new LinkedHashSet<>();
        for (ResourceDiscoveryResult candidate : unexamined) {
            if (hasText(candidate.getOriginalUrlHash())) hashes.add(candidate.getOriginalUrlHash());
            if (hasText(candidate.getOriginalUrl())) urls.add(candidate.getOriginalUrl());
        }
        if (baiduTransfers != null) {
            Set<String> sources = new LinkedHashSet<>();
            for (ResourceDiscoveryResult row : unexamined) {
                if ("BAIDU".equalsIgnoreCase(row.getProvider())) sources.add(sourceAddress(row));
            }
            if (!sources.isEmpty()) {
                try {
                    baiduTransfers.recentSourceHistory(movie.getId(), sources).forEach((url, state) -> {
                        if (state == SourceHistory.DIRECTORY_REJECTED) checks.rejectedBaidu.add(url);
                        if (state == SourceHistory.RECENTLY_SHARED) checks.preferredBaidu.add(url);
                    });
                } catch (RuntimeException unavailable) {
                    log.warn("Baidu candidate history unavailable: {}", unavailable.getClass().getSimpleName());
                }
            }
        }
        List<ResourceDiscoveryResult> history = new ArrayList<>(current);
        if (!hashes.isEmpty() || !urls.isEmpty()) {
            // One confirmed row per exact provider/URL prevents noisy failures from hiding another source's conflict.
            List<Object> confirmedIds = discoveryResultService.listObjs(failedSourceHistoryQuery(movie, hashes, urls)
                    .select("MAX(id)")
                    .and(q -> q.like("failure_reason", "source media type does not match the movie target")
                            .or().like("failure_reason", "source year does not match")
                            .or().like("failure_reason", "source movie year does not match")
                            .or().like("failure_reason", "source title does not match")
                            .or().like("failure_reason", "Resource title does not match movie title")
                            .or().like("failure_reason", "Resource title still does not match movie title"))
                    .groupBy("provider", "BINARY original_url").last("LIMIT " + MAX_DISCOVERED_RESOURCE_CANDIDATES));
            if (confirmedIds != null && !confirmedIds.isEmpty()) {
                List<Long> ids = confirmedIds.stream().filter(java.util.Objects::nonNull)
                        .map(id -> id instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(id))).toList();
                if (!ids.isEmpty()) history.addAll(discoveryResultService.listByIds(ids));
            }
            List<ResourceDiscoveryResult> unresolved = discoveryResultService.list(failedSourceHistoryQuery(movie, hashes, urls)
                    .and(q -> q.like("failure_reason", "target movie directory could not be identified")
                            .or().like("failure_reason", "target series directory could not be identified")
                            .or().like("failure_reason", "source has no explicit season")
                            .or().like("failure_reason", "source program video scope could not be verified")
                            .or().like("failure_reason", "source has multiple verified directories")
                            .or().like("failure_reason", "season directory scan was incomplete")
                            .or().like("failure_reason", "source has no video files")
                            .or().likeRight("failure_reason", "QUARK_FILE_PLAN_"))
                    .orderByDesc("updated_at").last("LIMIT " + MAX_DISCOVERED_RESOURCE_CANDIDATES));
            if (unresolved != null) history.addAll(unresolved);
            List<ResourceDiscoveryResult> unavailable = discoveryResultService.list(failedSourceHistoryQuery(movie, hashes, urls)
                    .and(q -> q.like("failure_reason", "好友已取消")
                            .or().like("failure_reason", "分享已取消")
                            .or().like("failure_reason", "分享地址已失效")
                            .or().like("failure_reason", "分享已失效")
                            .or().like("failure_reason", "分享不存在")
                            .or().like("failure_reason", "分享已过期")
                            .or().like("failure_reason", "share expired")
                            .or().like("failure_reason", "invalid share"))
                    .orderByDesc("updated_at").last("LIMIT " + MAX_DISCOVERED_RESOURCE_CANDIDATES));
            if (unavailable != null) history.addAll(unavailable);
        }
        unexamined.forEach(candidate -> checks.historyChecked.add(candidateSourceIdentity(candidate)));
        // A newly inserted DISCOVERED row must inherit a confirmed failure of the same source.
        for (ResourceDiscoveryResult failed : history) {
            if (failed == null || !"FAILED".equalsIgnoreCase(failed.getStatus())) continue;
            if ("QUARK".equalsIgnoreCase(failed.getProvider())
                    && transferFailureDiagnosis.isRejectedQuarkDirectory(failed.getFailureReason()))
                checks.previousDirectoryFailures.add(candidateSourceIdentity(failed));
            if (transferFailureDiagnosis.isConfirmedUnavailableSource(failed.getProvider(), failed.getFailureReason()))
                checks.confirmedUnavailableSources.put(candidateSourceIdentity(failed), failed.getFailureReason());
            if (transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(failed.getFailureReason())
                    && current.stream().filter(java.util.Objects::nonNull)
                        .filter(candidate -> candidateSourceIdentity(candidate).equals(candidateSourceIdentity(failed)))
                        .noneMatch(candidate -> mayReverifyLegacyHeaderFailure(movie, candidate, failed.getFailureReason())
                                || mayReverifyVideoOnlyMovieTypeFailure(movie, candidate, failed.getFailureReason())))
                checks.confirmedMismatches.put(candidateSourceIdentity(failed), failed.getFailureReason());
        }
        recheckFirstSeasonHistory(movie, current, history, checks);
        recheckLaterSeasonHistory(movie, current, history, checks);
        // Read an old unresolved movie failure before allowing a fresh row with the same URL.
        for (ResourceDiscoveryResult failed : history) {
            if (failed == null || !"FAILED".equalsIgnoreCase(failed.getStatus())
                    || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, failed.getTitle())) continue;
            checkFailedQuarkMovieCandidate(movie, failed, checks);
        }
        // Apply the same exclusions before deciding to stop searching and before rendering the page.
        return current.stream()
                .filter(row -> !checks.unverifiedSeasons.contains(candidateSourceIdentity(row)) || isUsableOriginalResource(movie, row))
                .filter(row -> !"BAIDU".equalsIgnoreCase(row.getProvider()) || !checks.rejectedBaidu.contains(sourceAddress(row)))
                .sorted(Comparator.comparing(row -> !("BAIDU".equalsIgnoreCase(row.getProvider())
                        && checks.preferredBaidu.contains(sourceAddress(row)))))
                .toList();
    }

    private void recheckLaterSeasonHistory(MovieMetadata movie, List<ResourceDiscoveryResult> current,
            List<ResourceDiscoveryResult> history, ResourceCandidateChecks checks) {
        if (!SeasonSearchUtils.isSeasonScoped(movie) || movie.getSeason() <= 1 || !"tv".equalsIgnoreCase(movie.getCategory())) return;
        for (ResourceDiscoveryResult failed : history) {
            if (failed != null && "QUARK".equalsIgnoreCase(failed.getProvider()) && "FAILED".equalsIgnoreCase(failed.getStatus())
                    && unresolvedSeason(failed.getFailureReason(), movie.getSeason())) {
                checks.failedSeasons.add(candidateSourceIdentity(failed));
            }
        }
        for (ResourceDiscoveryResult row : current) {
            String key = candidateSourceIdentity(row);
            if (!checks.failedSeasons.contains(key) || checks.confirmedMismatches.containsKey(key)
                    || checks.confirmedUnavailableSources.containsKey(key) || !hasText(row.getOriginalUrl())
                    || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, row.getTitle())
                    || SeasonSearchUtils.isCollectionResource(row.getTitle())
                    || SeasonSearchUtils.requiresSeriesCollectionVerification(row.getTitle())
                    || !checks.checkedSeasons.add(key)) continue;
            // A new discovery id can refer to the same failed URL. Recheck at most once per URL
            // and accept a verified subfolder, not just a share rooted at the selected season.
            if (checks.checkedSeasons.size() <= MAX_FAILED_DIRECTORY_CHECKS && quarkCollectionClient != null) {
                try {
                    if (hasText(resolveQuarkSeason(movie, row))) continue;
                } catch (RuntimeException unresolved) {
                    if (transferFailureDiagnosis.isConfirmedUnavailableSource("QUARK", unresolved.getMessage())) {
                        checks.confirmedUnavailableSources.put(key, unresolved.getMessage());
                        continue;
                    }
                }
            }
            checks.unverifiedSeasons.add(key);
        }
    }

    private boolean unresolvedSeason(String reason, int season) {
        return reason != null && (reason.contains("Quark source has no explicit season " + season + " directory")
                || reason.contains("Quark source program video scope could not be verified"));
    }

    private void recheckFirstSeasonHistory(MovieMetadata movie, List<ResourceDiscoveryResult> current,
            List<ResourceDiscoveryResult> history, ResourceCandidateChecks checks) {
        if (checks.firstSeasonChecked || quarkCollectionClient == null || !SeasonSearchUtils.isSeasonScoped(movie)
                || movie.getSeason() != 1 || movie.getYear() == null || !"tv".equalsIgnoreCase(movie.getCategory())) return;
        // Budget one read-only probe per search. Repeated discovery rows can refer to the same failed URL.
        Map<String, Set<Long>> failures = new LinkedHashMap<>();
        for (ResourceDiscoveryResult row : history) {
            if (row == null || !"QUARK".equalsIgnoreCase(row.getProvider()) || !"FAILED".equalsIgnoreCase(row.getStatus())
                    || row.getFailureReason() == null || !row.getFailureReason().contains("Quark source has no explicit season 1 directory")) continue;
            failures.computeIfAbsent(candidateSourceIdentity(row), ignored -> new LinkedHashSet<>()).add(row.getId());
        }
        if (failures.isEmpty()) return;
        ResourceDiscoveryResult candidate = current.stream().filter(java.util.Objects::nonNull)
                .filter(row -> hasText(row.getOriginalUrl()) && failures.containsKey(candidateSourceIdentity(row)))
                .filter(row -> !checks.confirmedMismatches.containsKey(candidateSourceIdentity(row))
                        && !checks.confirmedUnavailableSources.containsKey(candidateSourceIdentity(row)))
                .filter(row -> ResourceTitleMatcher.isCompatibleSeasonResource(movie, row.getTitle())
                        && !SeasonSearchUtils.isCollectionResource(row.getTitle())
                        && !SeasonSearchUtils.requiresSeriesCollectionVerification(row.getTitle()))
                .max(Comparator.comparingInt(row -> failures.get(candidateSourceIdentity(row)).size())).orElse(null);
        if (candidate == null) return;
        checks.firstSeasonChecked = true;
        try {
            if (quarkCollectionClient.isUnrelatedMovieCollection(candidate.getOriginalUrl(), movie.getYear()))
                checks.confirmedMismatches.put(candidateSourceIdentity(candidate), QuarkAutoSaveClient.MOVIE_COLLECTION_MISMATCH);
        } catch (RuntimeException unresolved) {
            // An inconclusive probe must leave the candidate available for a full check after selection.
        }
    }

    private String candidateSourceIdentity(ResourceDiscoveryResult discovery) {
        return java.util.Objects.toString(discovery.getProvider(), "UNKNOWN").toUpperCase(Locale.ROOT) + ":"
                + sourceAddress(discovery);
    }

    private static String sourceAddress(ResourceDiscoveryResult discovery) {
        if ("BAIDU".equalsIgnoreCase(discovery.getProvider())) {
            try { return BaiduTemporaryTransferService.canonicalSource(discovery); }
            catch (IllegalArgumentException malformed) { /* Selection reports the original format error. */ }
        }
        return ResourceChoice.firstTextStatic(discovery.getOriginalUrl(), discovery.getOriginalUrlHash(), "discovery:" + discovery.getId());
    }

    private boolean legacyFirstSeasonHeaderFailure(String diagnostic) {
        String value = java.util.Objects.toString(diagnostic, "").toLowerCase(Locale.ROOT);
        return value.contains("quark first-season source year does not match the target")
                && !value.contains("observed=") && !value.contains("evidence=directory") && !value.contains("evidence=video");
    }

    private boolean mayReverifyLegacyHeaderFailure(MovieMetadata movie, ResourceDiscoveryResult candidate, String diagnostic) {
        return legacyFirstSeasonHeaderFailure(diagnostic) && (ResourceTitleMatcher.isMovieTarget(movie)
                || SeasonSearchUtils.isSeasonScoped(movie) && movie.getYear() != null
                    && SeasonSearchUtils.requiresSeriesCollectionVerification(candidate.getTitle()));
    }

    private boolean mayReverifyVideoOnlyMovieTypeFailure(MovieMetadata movie, ResourceDiscoveryResult candidate, String diagnostic) {
        if (!ResourceTitleMatcher.isMovieTarget(movie) || movie.getYear() == null
                || !"QUARK".equalsIgnoreCase(candidate.getProvider())
                || !ResourceTitleMatcher.isCompatibleSeasonResource(movie, candidate.getTitle())) return false;
        String value = java.util.Objects.toString(diagnostic, "").toLowerCase(Locale.ROOT);
        // Older readers treated audio metadata such as DTS5.1 as a TV season. A video-only
        // conflict without a contradictory content year needs the current bounded directory check.
        return value.contains("quark source media type does not match the movie target")
                && (value.contains("observed=" + movie.getYear() + ";") || value.contains("observed=unknown;"))
                && value.contains("target=" + movie.getYear() + ";")
                && VIDEO_ONLY_TYPE_EVIDENCE.matcher(value).find();
    }

    private boolean isConfirmedFailedDiscovery(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        return "FAILED".equalsIgnoreCase(discovery.getStatus())
                && (transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(discovery.getFailureReason())
                        || transferFailureDiagnosis.isConfirmedUnavailableSource(discovery.getProvider(), discovery.getFailureReason()))
                && !mayReverifyLegacyHeaderFailure(movie, discovery, discovery.getFailureReason())
                && !mayReverifyVideoOnlyMovieTypeFailure(movie, discovery, discovery.getFailureReason());
    }

    private MovieCandidateCheck checkFailedQuarkMovieCandidate(MovieMetadata movie, ResourceDiscoveryResult discovery,
            ResourceCandidateChecks checks) {
        String key = candidateSourceIdentity(discovery);
        if (checks.confirmedMismatches.containsKey(key))
            return new MovieCandidateCheck(false, userFacingTransferError(discovery.getProvider(), checks.confirmedMismatches.get(key)));
        if (checks.movies.containsKey(key)) return checks.movies.get(key);
        String error = java.util.Objects.toString(discovery.getFailureReason(), "").toLowerCase(Locale.ROOT);
        if (!ResourceTitleMatcher.isMovieTarget(movie) || !"QUARK".equalsIgnoreCase(discovery.getProvider())
                || !"FAILED".equalsIgnoreCase(discovery.getStatus())
                || !(error.contains("quark source target movie directory could not be identified")
                        || error.contains("quark source has no explicit season") || legacyFirstSeasonHeaderFailure(error)
                        || mayReverifyVideoOnlyMovieTypeFailure(movie, discovery, error)))
            return new MovieCandidateCheck(true, null);
        if (checks.movies.size() >= MAX_FAILED_DIRECTORY_CHECKS) {
            MovieCandidateCheck limited = new MovieCandidateCheck(false, "历史失败候选的目录核验已达本次上限，请稍后重试或改选其他资源。");
            checks.movies.put(key, limited);
            return limited;
        }
        MovieCandidateCheck result;
        try {
            QuarkAutoSaveClient.MovieShareSelection selection = quarkCollectionClient == null ? null
                    : quarkCollectionClient.forQqTransfer(searchKeywordSnapshot.get())
                            .resolveMovieShareUrl(discovery.getOriginalUrl(), movie.getTitleCn(), movie.getTitleEn(),
                            movie.getAliases(), movie.getYear(), discovery.getTitle(), movie.getTmdbId());
            result = selection != null && hasText(selection.shareUrl()) ? new MovieCandidateCheck(true, null)
                    : new MovieCandidateCheck(false, "暂未重新确认该历史失败来源的目标电影目录，请改选其他资源或稍后重试。");
        } catch (RuntimeException failed) {
            if (transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(failed.getMessage()))
                checks.confirmedMismatches.put(key, failed.getMessage());
            result = new MovieCandidateCheck(false, userFacingTransferError("QUARK", failed.getMessage()));
        }
        checks.movies.put(key, result);
        return result;
    }

    private List<ResourceDiscoveryResult> discoverResourceCandidates(MovieMetadata movie, String keyword,
            List<String> searchNotes, ResourceCandidateChecks movieChecks, Set<String> excluded, boolean allowLastFallback) {
        return timedSearchStage("resource_discovery", () -> {
            List<String> errors = new ArrayList<>();
            List<ResourceDiscoveryResult> discoveries = List.of();
            boolean gyingFetched = false;
            List<String> keywords = buildSearchKeywords(movie, keyword);
            for (String searchKeyword : keywords) {
                try {
                    ResourceDiscoveryRunResult result = runQqDiscovery(movie, searchKeyword, gyingFetched, false);
                    if (result != null) gyingFetched = true;
                    discoveries = timedSearchStage("discovery_candidate_load",
                            () -> loadDiscoveredResourceCandidates(movie, movieChecks, excluded));
                    if (originalLinksOnly() && hasSelectableDiscovery(movie, discoveries, movieChecks)) return discoveries;
                    if (result != null && (result.getDiscovered() > 0 || result.getDuplicate() > 0)
                            && hasSelectableDiscovery(movie, discoveries, movieChecks)) return discoveries;
                    if (result != null && result.getErrors() != null && !result.getErrors().isEmpty())
                        errors.add(safeError(result.getErrors().get(0)));
                } catch (Exception error) {
                    errors.add(safeError(error.getMessage()));
                }
            }
            if (allowLastFallback && transferCleanupService != null
                    && resourceHubProperties.getPansou().isTelegramFallbackEnabled()
                    && !keywords.isEmpty() && !hasSelectableDiscovery(movie, discoveries, movieChecks)) {
                try {
                    String supplementalKeyword = SeasonSearchUtils.baseTitle(
                            firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getSeriesName(), keyword)).trim();
                    ResourceDiscoveryRunResult result = runQqDiscovery(movie, supplementalKeyword, true, true);
                    discoveries = loadDiscoveredResourceCandidates(movie, movieChecks, excluded);
                    if (hasSelectableDiscovery(movie, discoveries, movieChecks)) return discoveries;
                    if (result != null && result.getErrors() != null && !result.getErrors().isEmpty())
                        errors.add("补充来源暂时不可用");
                } catch (RuntimeException error) {
                    errors.add("补充来源暂时不可用");
                }
            }
            searchNotes.add(errors.isEmpty()
                    ? "多次搜索后仍未发现可转存资源"
                    : "资源搜索失败：" + String.join("；", errors));
            return discoveries;
        });
    }

    private ResourceDiscoveryRunResult runQqDiscovery(MovieMetadata movie, String keyword, boolean skipGying,
            boolean telegramOnly) {
        ResourceDiscoveryRequest request = new ResourceDiscoveryRequest();
        request.setMovieId(movie.getId());
        request.setKeyword(keyword);
        request.setSource(originalLinksOnly() ? ORIGINAL_LINK_SOURCE : transferCleanupService == null ? "AUTO" : "QQ_BOT");
        request.setMaxResults(telegramOnly ? 30 : MAX_SELECTABLE_RESOURCES);
        request.setDeferTransfer(true);
        if (skipGying) request.setSkipGying(true);
        if (telegramOnly) request.setTelegramOnly(true);
        request.setProviders(shareProviders().stream()
                .filter(provider -> originalLinksOnly() || DriveTransferPolicy.allowedQqTemporary(movie, provider)).toList());
        ResourceHubTask task = timedSearchStage("discovery_enqueue", () -> resourceDiscoveryService.enqueue(request));
        return timedSearchStage("discovery_execute", () -> resourceDiscoveryService.runTask(task.getId()));
    }

    private boolean hasSelectableDiscovery(MovieMetadata movie, List<ResourceDiscoveryResult> candidates,
            ResourceCandidateChecks checks) {
        return timedSearchStage("discovery_candidate_validation", () -> candidates.stream()
                .filter(java.util.Objects::nonNull)
                .filter(candidate -> !BaiduTemporaryScope.isTemporaryDiscovery(candidate))
                .filter(candidate -> !pausedProvider(candidate.getProvider()))
                .filter(candidate -> originalLinksOnly() ? isUsableOriginalResource(movie, candidate)
                        : DriveTransferPolicy.allowedQqTemporary(movie, candidate.getProvider())
                            && (!temporarySelfShareMode() || usableTransferDiscovery(movie, candidate)))
                .filter(candidate -> !blocked(candidate.getTitle()))
                .filter(candidate -> ResourceTitleMatcher.isCompatibleSeasonResource(movie, candidate.getTitle()))
                .filter(candidate -> !checks.confirmedUnavailableSources.containsKey(candidateSourceIdentity(candidate)))
                .filter(candidate -> !isConfirmedFailedDiscovery(movie, candidate))
                .anyMatch(candidate -> checkFailedQuarkMovieCandidate(movie, candidate, checks).allowed()
                        && checkPendingQuarkCollection(movie, candidate, checks)));
    }

    private String completeResourceSelection(String userKey, String keyword, ResourceCandidates candidates, ResourceChoice choice) {
        if (pausedProvider(choice.provider())) return "光鸭已暂停，请重新搜索或选择其他网盘。";
        try { return completeResourceSelectionWithTransfer(userKey, keyword, candidates, choice); }
        catch (RuntimeException failure) {
            return fallbackOriginalResourceSelection(userKey, keyword, candidates, choice, "SELECTION_" + failure.getClass().getSimpleName());
        }
    }

    private String completeResourceSelectionWithTransfer(
            String userKey,
            String requestedKeyword,
            ResourceCandidates candidates,
            ResourceChoice choice) {
        MovieMetadata currentMovie = movieService.getById(candidates.movieId());
        if (currentMovie == null || !"ACTIVE".equalsIgnoreCase(currentMovie.getStatus()) || currentMovie.getDeletedAt() != null) {
            resourceCandidates.remove(candidateUserKey(userKey));
            resourceSearchContexts.remove(candidateUserKey(userKey));
            return finishSearch(userKey, requestedKeyword, "NO_METADATA", candidates.movieId(), 0,
                    "目标影片信息已失效，请重新搜索并确认影片后选择资源。", "selected movie metadata unavailable");
        }
        originalLinkMovie.set(currentMovie);
        boolean originalOnly = choice.originalOnly() || originalLinksOnly();
        if (choice.resourceLink() == null) {
            ResourceDiscoveryResult current = choice.discoveryId() == null ? null : discoveryResultService.getById(choice.discoveryId());
            if (!currentDiscoveryMatches(currentMovie, choice.discoveryId(), choice.provider(), choice.name(), current)
                    || !originalOnly && matchesManualShare(current))
                return skipFailedResourceSelection(userKey, requestedKeyword, candidates, choice,
                        "暂未找到可用链接，请选择其他资源", "SOURCE_SELECTION_CHANGED", "NO_RESOURCE");
        }
        if (originalOnly)
            return completeOriginalResourceSelection(userKey, requestedKeyword, candidates, choice, currentMovie);
        if (!DriveTransferPolicy.allowedQqTemporary(currentMovie, choice.provider())) {
            ResourceCandidates allowed = excludePolicyBlockedCandidates(candidates, currentMovie);
            return skipFailedResourceSelection(userKey, requestedKeyword, allowed, choice,
                    DriveTransferPolicy.userMessage(currentMovie, choice.provider()),
                    "selected resource provider is disabled by transfer policy", "NO_RESOURCE");
        }
        if (!ResourceTitleMatcher.isCompatibleSeasonResource(currentMovie, choice.name()))
            return rejectMismatchedResourceSelection(userKey, requestedKeyword, candidates, choice,
                    "所选资源的年份、类型或季数与当前目标影片不一致，已停止处理。", "selected resource identity incompatible");
        if (choice.resourceLink() != null && temporarySelfShareMode()) {
            ResourceLink current = currentDirectLibraryResource(currentMovie, choice);
            if (current != null) {
                ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
                if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
                else resourceCandidates.put(candidateUserKey(userKey), remaining);
                return finishSearch(userKey, requestedKeyword, "SUCCEEDED", candidates.movieId(), 1,
                        buildSelectedResourceReply(candidates.movieId(), candidates.movieTitle(), current)
                                + (remaining == null ? "" : continuationReply(remaining)), null);
            }
            if (manualDisk(choice.resourceLink())) {
                return refreshTemporaryLibraryCandidates(userKey, requestedKeyword, candidates, choice, currentMovie, "LIBRARY_RESOURCE_CHANGED");
            }
            return completeTemporaryLibrarySelection(userKey, requestedKeyword, candidates, choice, currentMovie);
        }
        if (choice.resourceLink() != null) {
            ResourceLink selected = choice.resourceLink();
            boolean stillAvailable = selected.getId() == null || resourceLinkService.count(
                    excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                            .eq("id", selected.getId()).eq("url", selected.getUrl())
                            .eq("status", "ACTIVE").isNull("deleted_at"))) > 0;
            ResourceLink ready = stillAvailable ? prepareResourceForReply(selected) : null;
            if (ready == null) {
                return fallbackOriginalResourceSelection(userKey, requestedKeyword, candidates, choice, "OWNED_LINK_UNAVAILABLE");
            }
            ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
            if (remaining == null) {
                // Keep a sole already-owned share addressable for compatibility;
                // when other candidates exist, the selected item is removed and
                // the remaining context stays available for follow-up choices.
                if (choice.resourceLink() != null) {
                    resourceCandidates.put(candidateUserKey(userKey), candidates);
                } else {
                    resourceCandidates.remove(candidateUserKey(userKey));
                }
            } else {
                resourceCandidates.put(candidateUserKey(userKey), remaining);
            }
            return finishSearch(userKey, requestedKeyword, "SUCCEEDED", candidates.movieId(), 1,
                    buildSelectedResourceReply(candidates.movieId(), candidates.movieTitle(), ready)
                            + (remaining == null ? "" : continuationReply(remaining)), null);
        }
        if ("BAIDU".equalsIgnoreCase(choice.provider())) {
            return timedSearchStage("transfer", () -> completeBaiduResourceSelection(userKey, requestedKeyword, candidates, choice));
        }
        if ("GUANGYA".equalsIgnoreCase(choice.provider())) {
            return timedSearchStage("transfer", () -> completeGuangyaResourceSelection(userKey, requestedKeyword, candidates, choice));
        }
        List<String> transferNotes = new ArrayList<>();
        DiscoveryTransfer attempt = timedSearchStage("transfer",
                () -> transferSelectedDiscovery(choice.discoveryId(), currentMovie, choice.provider(), choice.name(), transferNotes));
        if ("SOURCE_SELECTION_CHANGED".equals(attempt.sourceError()))
            return skipFailedResourceSelection(userKey, requestedKeyword, candidates, choice,
                    "暂未找到可用链接，请选择其他资源", "SOURCE_SELECTION_CHANGED", "NO_RESOURCE");
        ResourceLink transferred = attempt.resource();
        String cleanupNotice = quarkCleanupNotice(choice.discoveryId(), transferred);
        if (transferred != null && temporarySelfShareMode() && "QUARK".equalsIgnoreCase(transferred.getProvider())
                && cleanupNotice.isEmpty())
            return fallbackOriginalResourceSelection(userKey, requestedKeyword, candidates, choice, "TEMPORARY_SHARE_UNCONFIRMED");
        if (transferred != null) {
            ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
            if (remaining == null) {
                resourceCandidates.remove(candidateUserKey(userKey));
            } else {
                resourceCandidates.put(candidateUserKey(userKey), remaining);
            }
            return finishSearch(userKey, requestedKeyword, "SUCCEEDED", candidates.movieId(), 1,
                    buildSelectedResourceReply(candidates.movieId(), candidates.movieTitle(), transferred)
                            + cleanupNotice
                            + (remaining == null ? "" : continuationReply(remaining)), null);
        }
        String diagnostic = hasText(attempt.sourceError()) ? attempt.sourceError() : String.join("; ", transferNotes);
        if (transferFailureDiagnosis.isConfirmedUnavailableSource(choice.provider(), diagnostic)
                || diagnostic.contains("QUARK_FILE_PLAN_FILTERED"))
            return skipFailedResourceSelection(userKey, requestedKeyword, candidates, choice,
                    "暂未找到可用链接，请选择其他资源", diagnostic, "NO_RESOURCE");
        if (transferFailureDiagnosis.isConfirmedSourceIdentityMismatch(diagnostic))
            return rejectMismatchedResourceSelection(userKey, requestedKeyword, candidates, choice,
                    "该链接与所选影片不匹配，请选择其他资源。", diagnostic);
        return fallbackOriginalResourceSelection(userKey, requestedKeyword, candidates, choice, diagnostic);
    }

    private String completeOriginalResourceSelection(String userKey, String keyword, ResourceCandidates candidates,
            ResourceChoice choice, MovieMetadata movie) {
        originalLinkRequested.set(true);
        // A cached own-share choice contains no proven source address. Rediscover instead of restoring it.
        if (choice.resourceLink() != null || choice.discoveryId() == null)
            return refreshOriginalResourceCandidates(userKey, keyword, candidates, movie);
        ResourceDiscoveryResult original = discoveryResultService.getById(choice.discoveryId());
        if (!isUsableOriginalResource(movie, original)
                || !choice.provider().equalsIgnoreCase(original.getProvider()))
            return refreshOriginalResourceCandidates(userKey, keyword, candidates, movie);
        ResourceLink source = new ResourceLink();
        source.setMovieId(movie.getId());
        source.setName(original.getTitle());
        source.setProvider(original.getProvider());
        source.setType("DISK");
        source.setUrl(original.getOriginalUrl());
        source.setCode(original.getCode());
        ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
        if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
        else resourceCandidates.put(candidateUserKey(userKey), remaining);
        return finishSearch(userKey, keyword, "SUCCEEDED", movie.getId(), 1,
                buildSelectedResourceReply(movie.getId(), title(movie), source)
                        + "\n\n" + ORIGINAL_LINK_NOTICE + (remaining == null ? "" : continuationReply(remaining)), null);
    }

    private String refreshOriginalResourceCandidates(String userKey, String keyword, ResourceCandidates old, MovieMetadata movie) {
        resourceCandidates.remove(candidateUserKey(userKey));
        List<String> notes = new ArrayList<>();
        List<ResourceChoice> choices = findResourceChoices(movie, title(movie), notes, Set.of());
        if (choices.isEmpty()) return finishSearch(userKey, keyword, "NO_RESOURCE", movie.getId(), 0,
                buildNoResourceReply(movie), "cached source unavailable; candidates refreshed");
        rememberResourceCandidates(userKey, movie, choices, Set.of());
        return finishSearch(userKey, keyword, "RESOURCE_SELECTION", movie.getId(), choices.size(),
                "资源模式已更新，请从重新发现的来源选择：\n"
                        + buildResourceSelectionReply(movie, activeResourceCandidates(userKey), notes), null);
    }

    private String rejectMismatchedResourceSelection(String userKey, String keyword, ResourceCandidates candidates,
            ResourceChoice choice, String detail, String diagnostic) {
        return skipFailedResourceSelection(userKey, keyword, candidates, choice,
                "所选资源处理失败：" + detail + "\n已移除不匹配的候选。", diagnostic, "NO_RESOURCE");
    }

    private String skipFailedResourceSelection(String userKey, String keyword, ResourceCandidates candidates,
            ResourceChoice choice, String detail, String diagnostic, String status) {
        ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
        if (remaining != null) {
            resourceCandidates.put(candidateUserKey(userKey), remaining);
            String hint = remaining.resources().isEmpty() ? "" : "\n请继续回复其他资源序号（"
                    + resourceSelectionNumbers(remaining) + "），无需重新搜索。";
            return finishSearch(userKey, keyword, status, candidates.movieId(), 0,
                    detail + hint + continuationReply(remaining), diagnostic);
        }
        resourceCandidates.remove(candidateUserKey(userKey));
        MovieMetadata movie = movieService.getById(candidates.movieId());
        if (movie != null) {
            ResourceSearchContext context = activeResourceSearchContext(userKey);
            List<String> notes = new ArrayList<>();
            Set<String> excluded = new LinkedHashSet<>(candidates.selectedIdentities());
            excluded.add(resourceChoiceIdentity(choice));
            List<ResourceChoice> replacements = findResourceChoices(movie,
                    context == null ? title(movie) : context.keyword(), notes, excluded);
            if (!replacements.isEmpty()) {
                rememberResourceCandidates(userKey, movie, replacements, excluded);
                ResourceCandidates refreshed = activeResourceCandidates(userKey);
                return finishSearch(userKey, keyword, "RESOURCE_SELECTION", movie.getId(), replacements.size(),
                        detail + "\n已继续搜索符合目标影片的其他资源。\n\n"
                                + buildResourceSelectionReply(movie, refreshed, notes), diagnostic);
            }
        }
        return finishSearch(userKey, keyword, status, candidates.movieId(), 0,
                detail + "\n已跳过该来源并继续搜索，当前未找到其他匹配资源，请稍后重试。", diagnostic);
    }

    private String completeBaiduResourceSelection(String userKey, String keyword, ResourceCandidates candidates, ResourceChoice choice) {
        BaiduTemporaryTransferService.SelectionResult selected = baiduTransfers == null
                ? new BaiduTemporaryTransferService.SelectionResult(null, "BAIDU_NOT_READY", null, null)
                : baiduTransfers.select(choice.discoveryId(), userKey);
        if (selected.resource() != null && selected.expiresAt() != null
                && (!temporarySelfShareMode() || "SUCCEEDED".equals(selected.status()) && selected.taskId() != null
                    && selected.expiresAt().isAfter(LocalDateTime.now())
                    && "BAIDU".equalsIgnoreCase(selected.resource().getProvider()))) {
            ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
            if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
            else resourceCandidates.put(candidateUserKey(userKey), remaining);
            return finishSearch(userKey, keyword, "SUCCEEDED", candidates.movieId(), 1,
                    buildSelectedResourceReply(candidates.movieId(), candidates.movieTitle(), selected.resource())
                            + "\n文件将于1分钟后清理，请及时保存"
                            + (remaining == null ? "" : continuationReply(remaining)), null);
        }
        String status = firstText(selected.status(), "BAIDU_LINK_UNAVAILABLE");
        if ("SOURCE_NO_ALLOWED_FILES".equals(status) || "SHARE_EXPIRED".equals(status) || "SOURCE_INVALID".equals(status))
            return skipFailedResourceSelection(userKey, keyword, candidates, choice,
                    "暂未找到可用链接，请选择其他资源", status, "NO_RESOURCE");
        return fallbackOriginalResourceSelection(userKey, keyword, candidates, choice, status);
    }

    private String completeGuangyaResourceSelection(String userKey, String keyword,
            ResourceCandidates candidates, ResourceChoice choice) {
        MovieMetadata movie = originalLinkMovie.get();
        if (movie == null) movie = movieService.getById(candidates.movieId());
        if (guangyaTransfers == null)
            return completeOriginalResourceSelection(userKey, keyword, candidates, choice, movie);
        ResourceDiscoveryResult current = discoveryResultService.getById(choice.discoveryId());
        if (!isUsableOriginalResource(movie, current)
                || !"GUANGYA".equalsIgnoreCase(current.getProvider()))
            return refreshOriginalResourceCandidates(userKey, keyword, candidates, movie);
        GuangyaTemporaryTransferService.SelectionResult selected = guangyaTransfers.select(choice.discoveryId(), userKey);
        if (selected != null && "SUCCEEDED".equals(selected.status()) && selected.taskId() != null
                && selected.resource() != null && selected.expiresAt() != null
                && selected.expiresAt().isAfter(LocalDateTime.now())
                && "GUANGYA".equalsIgnoreCase(selected.resource().getProvider())
                && com.gying.movie.utils.GuangyaShareLinks.valid(selected.resource().getUrl())) {
            ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
            if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
            else resourceCandidates.put(candidateUserKey(userKey), remaining);
            return finishSearch(userKey, keyword, "SUCCEEDED", candidates.movieId(), 1,
                    buildSelectedResourceReply(candidates.movieId(), candidates.movieTitle(), selected.resource())
                            + "\n文件将于1分钟后清理，请及时保存"
                            + (remaining == null ? "" : continuationReply(remaining)), null);
        }
        String status = selected == null ? "GUANGYA_NOT_READY"
                : firstText(selected.status(), "GUANGYA_LINK_UNAVAILABLE");
        if ("SOURCE_IDENTITY_MISMATCH".equals(status))
            return rejectMismatchedResourceSelection(userKey, keyword, candidates, choice,
                    "该链接与所选影片不匹配，请选择其他资源。", status);
        if ("SOURCE_NO_ALLOWED_FILES".equals(status) || "SOURCE_INVALID".equals(status))
            return skipFailedResourceSelection(userKey, keyword, candidates, choice,
                    "暂未找到可用链接，请选择其他资源", status, "NO_RESOURCE");
        return fallbackOriginalResourceSelection(userKey, keyword, candidates, choice, status);
    }

    private String quarkCleanupNotice(Long discoveryId, ResourceLink resource) {
        if (transferCleanupService == null || resource == null || !"QUARK".equalsIgnoreCase(resource.getProvider())) return "";
        try {
            return transferCleanupService.scheduledExpiresAtForDiscovery(discoveryId, resource.getId()) == null
                    ? "" : "\n文件将于1分钟后清理，请及时保存";
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    private String fallbackOriginalResourceSelection(String userKey, String keyword, ResourceCandidates candidates,
            ResourceChoice choice, String diagnostic) {
        String code = java.util.Objects.toString(diagnostic, "LINK_UNAVAILABLE")
                .replaceAll("https?://[^\\s;]+", "[url]")
                .replaceAll("(?i)(?:cookie|token|authorization)[=:][^;\\n]*", "[redacted]");
        log.warn("event=qq_resource_source_fallback provider={} discovery_id={} stage=SELECTION code={}",
                choice.provider(), choice.discoveryId(), code.replaceAll("[^A-Za-z0-9_: -]", "_").substring(0, Math.min(code.replaceAll("[^A-Za-z0-9_: -]", "_").length(), 160)));
        try {
            MovieMetadata movie = movieService.getById(candidates.movieId());
            ResourceDiscoveryResult original = choice.discoveryId() == null
                    ? findDiscovery(choice.resourceLink()) : discoveryResultService.getById(choice.discoveryId());
            if (movie != null && isUsableOriginalResource(movie, original) && !matchesManualShare(original)) {
                ResourceLink source = new ResourceLink(); source.setMovieId(movie.getId()); source.setType("DISK");
                source.setName(original.getTitle()); source.setProvider(original.getProvider());
                source.setUrl(original.getOriginalUrl()); source.setCode(original.getCode());
                ResourceCandidates remaining = removeSelectedResource(userKey, candidates, choice);
                if (remaining == null) resourceCandidates.remove(candidateUserKey(userKey));
                else resourceCandidates.put(candidateUserKey(userKey), remaining);
                return finishSearch(userKey, keyword, "SUCCEEDED", movie.getId(), 1,
                        buildSelectedResourceReply(movie.getId(), title(movie), source)
                                + (remaining == null ? "" : continuationReply(remaining)), code);
            }
        } catch (RuntimeException unavailable) {
            log.warn("event=qq_resource_source_fallback status=UNAVAILABLE provider={} discovery_id={} code={}",
                    choice.provider(), choice.discoveryId(), unavailable.getClass().getSimpleName());
        }
        rememberFailedResourceSelection(userKey, candidates);
        return finishSearch(userKey, keyword, "NO_RESOURCE", candidates.movieId(), 0,
                "暂未找到可用链接，请选择其他资源" + continuationReply(candidates), code);
    }

    private void rememberFailedResourceSelection(String userKey, ResourceCandidates candidates) {
        resourceCandidates.put(candidateUserKey(userKey), candidates);
    }

    private String invalidResourceSelectionReply(ResourceCandidates candidates) {
        return "该分享已失效，不可访问。\n请继续回复其他资源序号（"
                + resourceSelectionNumbers(candidates) + "），无需重新搜索。";
    }

    private boolean containsInvalidShareError(List<String> notes) {
        return notes != null && notes.stream().anyMatch(note ->
                "该分享已失效，不可访问".equals(note) || isInvalidShareError(note));
    }

    private record DiscoveryTransfer(ResourceLink resource, String sourceError) {
        private static final DiscoveryTransfer UNAVAILABLE = new DiscoveryTransfer(null, null);
    }

    // A directory error on a later retry cannot resolve the outcome of an earlier remote write.
    private String quarkPreflightError(QuarkTransferTask task) {
        if (task == null || !"FAILED".equalsIgnoreCase(task.getStatus()) || !hasText(task.getLastError())) return null;
        String state = QqTransferMarker.quarkExecutionState(task.getRequestPayload());
        if ("VERIFICATION".equals(state)) return task.getLastError();
        if (state == null && !hasText(task.getSavedPath()) && !hasText(task.getResponsePayload())
                && QqTransferMarker.quarkAccountId(task.getRequestPayload()) == null) return task.getLastError();
        return null;
    }

    private DiscoveryTransfer transferSelectedDiscovery(Long discoveryId, MovieMetadata movie,
            String expectedProvider, String expectedName, List<String> transferNotes) {
        if (discoveryId == null) {
            transferNotes.add("资源记录已失效");
            return DiscoveryTransfer.UNAVAILABLE;
        }
        ResourceDiscoveryResult discovery = discoveryResultService.getById(discoveryId);
        if (!currentDiscoveryMatches(movie, discoveryId, expectedProvider, expectedName, discovery))
            return new DiscoveryTransfer(null, "SOURCE_SELECTION_CHANGED");
        if (!DriveTransferPolicy.allowedQqTemporary(movie, discovery.getProvider())) {
            transferNotes.add(DriveTransferPolicy.userMessage(movie, discovery.getProvider()));
            return DiscoveryTransfer.UNAVAILABLE;
        }
        if (isConfirmedFailedDiscovery(movie, discovery)) {
            transferNotes.add(discovery.getFailureReason());
            return new DiscoveryTransfer(null, discovery.getFailureReason());
        }
        try {
            if ("XUNLEI".equalsIgnoreCase(discovery.getProvider())) {
                XunleiTransferTask task = findOrCreateQqXunleiTask(discovery);
                if (task == null) {
                    transferNotes.add("未创建迅雷临时转存任务，请稍后重试");
                    return DiscoveryTransfer.UNAVAILABLE;
                }
                submitXunleiTransferTask(task, transferNotes);
                XunleiTransferTask completed = xunleiTransferTaskService.getById(task.getId());
                if (completed == null || !hasText(completed.getShareUrl())) return DiscoveryTransfer.UNAVAILABLE;
                syncTaskShareToDiscovery(discovery, completed);
            } else if ("QUARK".equalsIgnoreCase(discovery.getProvider())) {
                QuarkTransferTask task = findOrCreateQqQuarkTask(discovery);
                if (task == null) {
                    transferNotes.add("未创建夸克临时转存任务，请稍后重试");
                    return DiscoveryTransfer.UNAVAILABLE;
                }
                submitTransferTask(task, transferNotes);
                QuarkTransferTask completed = quarkTransferTaskService.getById(task.getId());
                if (completed == null || !hasText(completed.getShareUrl()))
                    return new DiscoveryTransfer(null, quarkPreflightError(completed));
                syncTaskShareToDiscovery(discovery, completed);
            } else {
                transferNotes.add("该网盘需使用专属转存通道");
                return DiscoveryTransfer.UNAVAILABLE;
            }
            ResourceHubPublishResult publishResult = resourceHubPublishService.publishDiscovery(discoveryId);
            if (publishResult != null && publishResult.getFailed() > 0
                    && publishResult.getErrors() != null && !publishResult.getErrors().isEmpty()) {
                transferNotes.add(publishResult.getErrors().get(0));
            }
            ResourceDiscoveryResult refreshed = discoveryResultService.getById(discoveryId);
            if (refreshed != null && refreshed.getResourceLinkId() != null) {
                ResourceLink link = resourceLinkService.getById(refreshed.getResourceLinkId());
                ResourceLink ready = prepareResourceForReply(link);
                if (ready == null) {
                    transferNotes.add("分享链接校验失败，可能违规或分享内没有视频文件");
                } else if (transferCleanupService != null) {
                    transferCleanupService.scheduleForDiscovery(discoveryId, ready.getId());
                }
                return new DiscoveryTransfer(ready, null);
            }
            if (refreshed != null && hasText(refreshed.getFailureReason())) {
                transferNotes.add(refreshed.getFailureReason());
            }
        } catch (Exception error) {
            transferNotes.add(error.getMessage());
        }
        return DiscoveryTransfer.UNAVAILABLE;
    }

    private XunleiTransferTask findOrCreateQqXunleiTask(ResourceDiscoveryResult discovery) {
        XunleiTransferTask task = xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .like("request_payload", "QQ_BOT")
                .orderByDesc("created_at")
                .last("LIMIT 1"), false);
        if (task != null) return task;
        if (transferCleanupService == null) {
            resourceDiscoveryService.ensureTransferTask(discovery.getId());
            return xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .orderByDesc("created_at").last("LIMIT 1"), false);
        }
        LocalDateTime now = LocalDateTime.now();
        task = new XunleiTransferTask();
        task.setDiscoveryResultId(discovery.getId());
        task.setMovieId(discovery.getMovieId());
        task.setOriginalUrl(discovery.getOriginalUrl());
        task.setOriginalUrlHash(discovery.getOriginalUrlHash());
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        if (!xunleiTransferTaskService.save(task)) return null;
        if (transferCleanupService != null) transferCleanupService.prepareTemporaryTask(task);
        return task;
    }

    private QuarkTransferTask findOrCreateQqQuarkTask(ResourceDiscoveryResult discovery) {
        QuarkTransferTask task = quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("discovery_result_id", discovery.getId())
                .like("request_payload", "QQ_BOT")
                .orderByDesc("created_at")
                .last("LIMIT 1"), false);
        boolean cleaned = task != null && transferCleanupService != null
                && transferCleanupService.isQuarkTaskExpiredOrCleaned(task.getId());
        if (task != null && !cleaned && !(transferCleanupService != null && "FAILED".equalsIgnoreCase(task.getStatus())
                && hasText(task.getSavedPath()) && QqTransferMarker.quarkAccountId(task.getRequestPayload()) == null
                && QqTransferMarker.quarkExecutionState(task.getRequestPayload()) == null)) return task;
        if (transferCleanupService == null) {
            resourceDiscoveryService.ensureTransferTask(discovery.getId());
            return quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .orderByDesc("created_at").last("LIMIT 1"), false);
        }
        LocalDateTime now = LocalDateTime.now();
        task = new QuarkTransferTask();
        task.setDiscoveryResultId(discovery.getId());
        task.setMovieId(discovery.getMovieId());
        task.setOriginalUrl(discovery.getOriginalUrl());
        task.setOriginalUrlHash(discovery.getOriginalUrlHash());
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        if (!quarkTransferTaskService.save(task)) return null;
        if (transferCleanupService != null) transferCleanupService.prepareTemporaryTask(task);
        return task;
    }

    private void syncTaskShareToDiscovery(ResourceDiscoveryResult discovery, Object task) {
        if (discovery == null || task == null) {
            return;
        }
        String shareUrl = null;
        String shareHash = null;
        if (task instanceof QuarkTransferTask quark) {
            shareUrl = quark.getShareUrl();
            shareHash = quark.getShareUrlHash();
        } else if (task instanceof XunleiTransferTask xunlei) {
            shareUrl = xunlei.getShareUrl();
            shareHash = xunlei.getShareUrlHash();
        }
        if (!hasText(shareUrl)) {
            return;
        }
        discovery.setShareUrl(shareUrl);
        discovery.setShareUrlHash(shareHash);
        discovery.setStatus("DISCOVERED");
        discovery.setFailureReason(null);
        discovery.setUpdatedAt(LocalDateTime.now());
        discoveryResultService.updateById(discovery);
    }

    private void submitTransferTask(QuarkTransferTask task, List<String> transferNotes) {
        if (task == null) {
            transferNotes.add("夸克转存任务不存在");
            return;
        }
        if ("SUBMITTED".equalsIgnoreCase(task.getStatus())) {
            ensureShareUrl(task, transferNotes);
            addSavedPathNote(task, transferNotes);
            return;
        }
        try {
            QuarkTransferRunResult result = quarkTransferRunnerService.submitOne(task.getId());
            QuarkTransferTask refreshed = quarkTransferTaskService.getById(task.getId());
            ensureShareUrl(refreshed, transferNotes);
            addSavedPathNote(refreshed, transferNotes);
            if (refreshed != null && hasText(refreshed.getLastError())) {
                transferNotes.add(refreshed.getLastError());
            }
            if (result != null && result.getFailed() > 0
                    && result.getErrors() != null && !result.getErrors().isEmpty()) {
                transferNotes.add(result.getErrors().get(0));
            }
        } catch (Exception e) {
            transferNotes.add(e.getMessage());
        }
    }

    private void ensureShareUrl(QuarkTransferTask task, List<String> transferNotes) {
        if (task == null || !"SUBMITTED".equalsIgnoreCase(task.getStatus())
                || !resourceHubProperties.getQuark().isShareEnabled()) {
            return;
        }
        try {
            String shareUrl = quarkShareService.ensureShareUrl(task);
            if (hasText(shareUrl)) {
                transferNotes.add("已创建我的夸克分享");
            }
        } catch (Exception e) {
            transferNotes.add("创建分享失败：" + e.getMessage());
        }
    }

    private void submitXunleiTransferTask(XunleiTransferTask task, List<String> transferNotes) {
        if (task == null) {
            transferNotes.add("迅雷转存任务不存在");
            return;
        }
        try {
            QuarkTransferRunResult result = xunleiTransferRunnerService.submitOne(task.getId());
            XunleiTransferTask refreshed = xunleiTransferTaskService.getById(task.getId());
            if (refreshed != null && hasText(refreshed.getShareUrl())) {
                transferNotes.add("已创建我的迅雷分享");
            }
            addSavedPathNote(refreshed, transferNotes);
            if (refreshed != null && hasText(refreshed.getLastError())) {
                transferNotes.add(refreshed.getLastError());
            }
            if (result != null && result.getFailed() > 0
                    && result.getErrors() != null && !result.getErrors().isEmpty()) {
                transferNotes.add(result.getErrors().get(0));
            }
        } catch (Exception e) {
            transferNotes.add(e.getMessage());
        }
    }

    private List<MovieMetadata> findMovieCandidates(String keyword) {
        return findMovieCandidates(keyword, new QueryWrapper<MovieMetadata>().eq("status", "ACTIVE").isNull("deleted_at"));
    }

    private List<MovieMetadata> findMovieCandidates(String keyword, QueryWrapper<MovieMetadata> scope) {
        List<String> lookupKeywords = buildLookupKeywords(keyword);
        String compact = compactTitle(keyword);
        return rankedMovieCandidates(keyword, scope
                .and(query -> {
                    boolean first = true;
                    for (String lookupKeyword : lookupKeywords) {
                        if (!first) {
                            query.or();
                        }
                        query.like("title_cn", lookupKeyword)
                                .or().like("title_en", lookupKeyword)
                                .or().like("series_name", lookupKeyword)
                                .or().like("aliases", lookupKeyword);
                        first = false;
                    }
                    // Transliterated names often contain a middle dot that users omit.
                    if (compact.length() >= 2 && compact.codePoints().anyMatch(Character::isIdeographic)) {
                        query.or().apply("REPLACE(REPLACE(title_cn, '·', ''), '•', '') LIKE {0}", "%" + compact + "%");
                    }
                }));
    }

    private List<MovieMetadata> rankedMovieCandidates(String keyword, QueryWrapper<MovieMetadata> scope) {
        List<MovieMetadata> candidates = movieService.list(scope.orderByDesc("popularity")
                .orderByDesc("tmdb_popularity")
                .orderByDesc("created_at")
                .last("LIMIT 30"));
        return candidates.stream()
                .sorted(Comparator.comparingInt((MovieMetadata movie) -> scoreMovie(movie, keyword)).reversed())
                .toList();
    }

    private MovieMetadata syncExactMovieMetadata(String keyword) {
        return timedSearchStage("tmdb_metadata", () -> syncExactMovieMetadataUntimed(keyword));
    }

    private MovieMetadata syncExactMovieMetadataUntimed(String keyword) {
        for (String searchKeyword : buildMetadataSearchKeywords(keyword)) {
            try {
                MovieMetadata movie = tmdbMetadataSyncService.syncExactByKeyword(searchKeyword);
                if (MovieTitleMatcher.isExactMatch(movie, keyword)) {
                    return movie;
                }
            } catch (Exception e) {
                log.warn("TMDB metadata sync failed for QQ keyword {}", searchKeyword, e);
            }
        }
        return null;
    }

    private List<String> buildLookupKeywords(String keyword) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        String baseTitle = SeasonSearchUtils.baseTitle(keyword);
        addSearchKeyword(values, baseTitle);
        addSearchKeyword(values, keyword);
        addSearchKeyword(values, compactTitle(keyword));
        String compact = compactTitle(baseTitle);
        if (compact.length() >= 3) {
            addSearchKeyword(values, compact.substring(0, Math.min(3, compact.length())));
        }
        return List.copyOf(values);
    }

    private List<String> buildMetadataSearchKeywords(String keyword) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        addSearchKeyword(values, keyword);
        addSearchKeyword(values, SeasonSearchUtils.baseTitle(keyword));
        addSearchKeyword(values, compactTitle(keyword));
        return List.copyOf(values);
    }

    private void addSearchKeyword(Set<String> values, String value) {
        if (hasText(value) && compactTitle(value).length() >= 2) {
            values.add(value.trim());
        }
    }

    private String compactTitle(String value) {
        if (!hasText(value)) {
            return "";
        }
        StringBuilder compact = new StringBuilder();
        value.trim().toLowerCase(Locale.ROOT)
                .codePoints()
                .filter(Character::isLetterOrDigit)
                .forEach(compact::appendCodePoint);
        return compact.toString();
    }

    // A franchise may have both a film and a series with the same localized title.
    // Keep the distinct editions visible even if another record matches the short title exactly.
    private Set<String> adaptationTitles(List<MovieMetadata> movies, String keyword) {
        String prefix = compactTitle(keyword);
        Set<String> films = new LinkedHashSet<>();
        Set<String> shows = new LinkedHashSet<>();
        for (MovieMetadata movie : movies) {
            String title = compactTitle(movie.getTitleCn());
            if (title.length() <= prefix.length() || !title.startsWith(prefix) || blockedMovie(movie)) continue;
            ("tv".equals(resolveCandidateMediaType(movie)) ? shows : films).add(title);
        }
        films.retainAll(shows);
        return films;
    }

    private List<MovieSearchCandidate> findSearchCandidates(
            String keyword,
            List<MovieMetadata> localCandidates) {
        SeasonSearchUtils.SeasonQuery requestedSeason = SeasonSearchUtils.parse(keyword);
        List<MovieSearchCandidate> local = localCandidates.stream()
                .filter(movie -> requestedSeason == null || !SeasonSearchUtils.isSeasonScoped(movie)
                        || movie.getSeason() == requestedSeason.season())
                .map(movie -> new MovieSearchCandidate(
                        movie.getTmdbId(),
                        resolveCandidateMediaType(movie),
                        title(movie),
                        movie.getTitleEn(),
                        movie.getYear(),
                        scoreMovie(movie, keyword),
                        "LOCAL",
                        resolveCandidateMediaType(movie),
                        movie.getTmdbId() == null ? movie.getId() : String.valueOf(movie.getTmdbId()),
                        movie.getId()))
                .toList();
        SearchTiming callerTiming = searchTiming.get();
        java.util.concurrent.CompletableFuture<List<MovieSearchCandidate>> tmdbFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> timedSearchStage(callerTiming,
                        "tmdb_candidates", () -> tmdbMetadataSyncService.searchCandidatesByKeyword(
                                keyword, MAX_CANDIDATE_SUGGESTIONS)), candidateIoExecutor);
        List<MovieSearchCandidate> gying;
        try {
            gying = timedSearchStage("gying_candidates", () -> gyingSourceWorkflowService.suggestCandidates(keyword, MAX_CANDIDATE_SUGGESTIONS));
        } catch (Exception e) {
            log.warn("GYING candidate search failed for QQ keyword {}", keyword, e);
            gying = List.of();
        }
        List<MovieSearchCandidate> tmdb;
        try {
            tmdb = tmdbFuture.join();
            tmdb.forEach(candidate -> {
                if (!hasText(candidate.getSource())) {
                    candidate.setSource("TMDB");
                }
                if (!hasText(candidate.getSourceType())) {
                    candidate.setSourceType(candidate.getMediaType());
                }
                if (!hasText(candidate.getSourceId()) && candidate.getTmdbId() != null) {
                    candidate.setSourceId(String.valueOf(candidate.getTmdbId()));
                }
            });
        } catch (Exception e) {
            log.warn("TMDB candidate search failed for QQ keyword {}", keyword, e);
            tmdb = List.of();
        }
        if (requestedSeason != null) {
            local = local.stream().filter(candidate -> matchesCandidateSeason(candidate, requestedSeason.season())).toList();
            tmdb = tmdb.stream().filter(candidate -> matchesCandidateSeason(candidate, requestedSeason.season())).toList();
            gying = gying.stream().filter(candidate -> matchesCandidateSeason(candidate, requestedSeason.season())).toList();
        }
        // The broad-title path filters these same rows again after expansion. Apply it before
        // source quotas so aliases for unrelated titles cannot consume the available places.
        if (isUnqualifiedFranchiseKeyword(keyword)) {
            local = local.stream().filter(candidate -> isRelatedCandidate(candidate, keyword)).toList();
            tmdb = tmdb.stream().filter(candidate -> isRelatedCandidate(candidate, keyword)).toList();
            gying = gying.stream().filter(candidate -> isRelatedCandidate(candidate, keyword)).toList();
        }
        List<MovieSearchCandidate> fallback = MovieSearchCandidateUtils.merge(
                local, tmdb, MAX_CANDIDATE_SUGGESTIONS * 2);
        List<MovieSearchCandidate> balanced = MovieSearchCandidateUtils.mergeBalanced(
                gying,
                fallback,
                MAX_CANDIDATE_SUGGESTIONS,
                MAX_GYING_CANDIDATE_SUGGESTIONS).stream()
                .filter(candidate -> !blocked(candidate.getTitle()) && !blocked(candidate.getOriginalTitle())).toList();
        if (!isUnqualifiedFranchiseKeyword(keyword)) return balanced;
        Set<String> adaptations = adaptationTitles(localCandidates, keyword);
        if (adaptations.isEmpty()) return balanced;
        Map<String, MovieSearchCandidate> editions = new LinkedHashMap<>();
        local.stream().filter(c -> adaptations.contains(compactTitle(c.getTitle())))
                .sorted(Comparator.comparing(MovieSearchCandidate::getYear, Comparator.nullsLast(Comparator.reverseOrder())))
                .forEach(c -> addPrioritizedCandidate(editions, c));
        balanced.forEach(c -> addPrioritizedCandidate(editions, c));
        return editions.values().stream().limit(MAX_CANDIDATE_SUGGESTIONS).toList();
    }

    private boolean matchesCandidateSeason(MovieSearchCandidate candidate, int season) {
        if (candidate == null || !"tv".equals(normalizeCandidateMediaType(candidate.getMediaType()))) return false;
        for (String name : List.of(java.util.Objects.toString(candidate.getTitle(), ""),
                java.util.Objects.toString(candidate.getOriginalTitle(), ""))) {
            var explicit = SeasonSearchUtils.parse(name);
            if (explicit != null && explicit.season() != season) return false;
        }
        return true;
    }

    private String resolveCandidateMediaType(MovieMetadata movie) {
        String type = firstText(movie.getTmdbType(), movie.getCategory());
        return hasText(type) && List.of("tv", "series", "show", "drama", "ac").contains(type.toLowerCase())
                ? "tv"
                : "movie";
    }

    private void rememberSuggestedCandidates(String userKey, List<MovieSearchCandidate> candidates) {
        String key = candidateUserKey(userKey);
        resourceCandidates.remove(key);
        resourceSearchContexts.remove(key);
        if (Boolean.TRUE.equals(originalLinkRequested.get())) originalMovieSuggestions.put(key, now().plusSeconds(CANDIDATE_TTL_SECONDS));
        suggestedCandidates.put(key, new SuggestedCandidates(
                now().plusSeconds(CANDIDATE_TTL_SECONDS),
                List.copyOf(candidates)));
    }

    private SuggestedCandidates activeSuggestedCandidates(String userKey) {
        String key = candidateUserKey(userKey);
        SuggestedCandidates suggestions = suggestedCandidates.get(key);
        if (suggestions != null && suggestions.expiresAt().isBefore(now())) {
            suggestedCandidates.remove(key);
            return null;
        }
        return suggestions;
    }

    private MovieSearchCandidate resolveSuggestedCandidate(
            SuggestedCandidates suggestions,
            String keyword) {
        if (suggestions == null || !isCandidateSelection(keyword)) {
            return null;
        }
        int index = Integer.parseInt(keyword.trim()) - 1;
        return index < 0 || index >= suggestions.candidates().size()
                ? null
                : suggestions.candidates().get(index);
    }

    private String candidateTitle(MovieSearchCandidate candidate) {
        return candidate == null
                ? null
                : firstText(candidate.getTitle(), candidate.getOriginalTitle());
    }

    private MovieMetadata resolveSelectedCandidateMovie(MovieSearchCandidate candidate) {
        if (candidate == null) {
            return null;
        }
        if ("GYING".equalsIgnoreCase(candidate.getSource())
                && hasText(candidate.getSourceType())
                && hasText(candidate.getSourceId())) {
            try {
                Map<String, Object> result = gyingSourceWorkflowService.ensureMovieMetadata(
                        candidate.getSourceType(),
                        candidate.getSourceId());
                String localMovieId = result == null ? null : String.valueOf(result.get("localMovieId"));
                if (hasText(localMovieId) && !"null".equalsIgnoreCase(localMovieId)) {
                    MovieMetadata local = movieService.getById(localMovieId);
                    if (local != null && !"DELETED".equalsIgnoreCase(local.getStatus())) {
                        return local;
                    }
                }
            } catch (Exception error) {
                log.info("Selected GYING candidate {}/{} metadata could not be prepared directly; "
                                + "continuing with local metadata and PanSou fallback",
                        candidate.getSourceType(), candidate.getSourceId(), error);
            }
            return findMovieCandidates(candidateTitle(candidate)).stream()
                    .filter(movie -> matchesCandidate(movie, candidate))
                    .max(Comparator.comparingInt(movie -> scoreMovie(movie, candidateTitle(candidate))))
                    .orElse(null);
        }
        if (hasText(candidate.getLocalMovieId())) {
            MovieMetadata local = movieService.getById(candidate.getLocalMovieId());
            if (local != null && !"DELETED".equalsIgnoreCase(local.getStatus())) {
                return local;
            }
        }
        if (candidate.getTmdbId() != null && candidate.getTmdbId() > 0) {
            try {
                return timedSearchStage("tmdb_selected_metadata", () -> tmdbMetadataSyncService.syncSelectedCandidate(candidate));
            } catch (Exception error) {
                log.warn("event=qq_selected_metadata_failed source=TMDB exception_type={}",
                        error.getClass().getSimpleName());
                return null;
            }
        }
        return syncExactMovieMetadata(candidateTitle(candidate));
    }

    private boolean hasDistinctExactCandidate(
            MovieMetadata exactLocalMovie,
            String keyword,
            List<MovieSearchCandidate> candidates) {
        if (exactLocalMovie == null || candidates == null || candidates.size() < 2) {
            return false;
        }
        return candidates.stream().anyMatch(candidate -> !matchesCandidate(exactLocalMovie, candidate)
                && (MovieTitleMatcher.normalizedEquals(candidateTitle(candidate), keyword)
                    || MovieTitleMatcher.normalizedEquals(candidate.getOriginalTitle(), keyword)
                    || MovieTitleMatcher.isExactMatch(exactLocalMovie, candidateTitle(candidate))
                    || isUnqualifiedFranchiseKeyword(keyword) && isRelatedCandidate(candidate, keyword)
                            && ("LOCAL".equalsIgnoreCase(candidate.getSource()) || "GYING".equalsIgnoreCase(candidate.getSource()))
                    || SeasonSearchUtils.parse(keyword) == null
                        && "tv".equals(normalizeCandidateMediaType(candidate.getMediaType()))
                        && (isSeriesBaseTitleMatch(candidateTitle(candidate), keyword)
                            || isSeriesBaseTitleMatch(candidate.getOriginalTitle(), keyword))));
    }

    private boolean matchesCandidate(MovieMetadata movie, MovieSearchCandidate candidate) {
        if (movie == null || candidate == null || !MovieTitleMatcher.isExactMatch(
                movie,
                candidateTitle(candidate))) {
            return false;
        }
        String candidateType = normalizeCandidateMediaType(candidate.getMediaType());
        String movieType = resolveCandidateMediaType(movie);
        if (hasText(candidateType) && hasText(movieType) && !candidateType.equals(movieType)) {
            return false;
        }
        return candidate.getYear() == null
                || movie.getYear() == null
                || candidate.getYear().equals(movie.getYear());
    }

    private String normalizeCandidateMediaType(String mediaType) {
        return hasText(mediaType)
                && List.of("tv", "series", "show", "drama", "ac").contains(mediaType.toLowerCase(Locale.ROOT))
                ? "tv"
                : hasText(mediaType) ? "movie" : "";
    }

    private String candidateUserKey(String userKey) {
        return hasText(userKey) ? userKey.trim() : "anonymous";
    }

    private void rememberResourceSearchContext(String userKey, MovieMetadata movie, String keyword) {
        if (movie == null || !hasText(movie.getId()) || !hasText(keyword)) {
            return;
        }
        resourceSearchContexts.put(candidateUserKey(userKey), new ResourceSearchContext(
                now().plusSeconds(RESOURCE_CONTEXT_TTL_SECONDS),
                movie.getId(),
                keyword.trim(), Set.of()));
    }

    private String changeResourcePage(
            String userKey, String requestedKeyword, ResourceCandidates candidates, int direction) {
        MovieMetadata current = movieService.getById(candidates.movieId());
        originalLinkMovie.set(current);
        if (current != null && originalLinksOnly() && candidates.allResources().stream().anyMatch(choice -> choice.resourceLink() != null))
            return refreshOriginalResourceCandidates(userKey, requestedKeyword, candidates, current);
        if (current != null && !originalLinksOnly()) {
            ResourceCandidates allowed = excludePolicyBlockedCandidates(candidates, current);
            if (allowed.resources().isEmpty() && !DriveTransferPolicy.allowedQqTemporary(current, "QUARK")) {
                resourceCandidates.remove(candidateUserKey(userKey));
                return buildResourcePreferenceReply("资源", userKey, new ResourcePreference(QqResourcePreferenceParser.ALL, 1));
            }
            candidates = allowed;
        }
        int totalPages = Math.max(1, (visibleResourceCandidates(candidates).size() + RESOURCE_PAGE_SIZE - 1) / RESOURCE_PAGE_SIZE);
        int nextPage = Math.min(Math.max(candidates.page() + direction, 1), totalPages);
        ResourceCandidates updated = resourceCandidatesForPage(candidates, nextPage);
        resourceCandidates.put(candidateUserKey(userKey), updated);
        MovieMetadata movie = movieService.getById(updated.movieId());
        String reply = movie == null
                ? resourcePageOnlyReply(updated)
                : buildResourceSelectionReply(movie, updated, List.of());
        return finishSearch(userKey, requestedKeyword, "RESOURCE_SELECTION", updated.movieId(),
                updated.resources().size(), reply, null);
    }

    private ResourceCandidates resourceCandidatesForPage(ResourceCandidates candidates, int page) {
        List<ResourceChoice> visible = visibleResourceCandidates(candidates);
        int totalPages = Math.max(1, (visible.size() + RESOURCE_PAGE_SIZE - 1) / RESOURCE_PAGE_SIZE);
        int safePage = Math.min(Math.max(page, 1), totalPages);
        int from = (safePage - 1) * RESOURCE_PAGE_SIZE;
        int to = Math.min(from + RESOURCE_PAGE_SIZE, visible.size());
        List<ResourceChoice> remaining = visible.subList(from, to).stream()
                .filter(choice -> !candidates.selectedIdentities().contains(resourceChoiceIdentity(choice))).toList();
        if (remaining.isEmpty()) {
            for (int offset = 1; offset < totalPages; offset++) {
                int nextPage = (safePage - 1 + offset) % totalPages + 1;
                int nextFrom = (nextPage - 1) * RESOURCE_PAGE_SIZE;
                List<ResourceChoice> next = visible.subList(nextFrom, Math.min(nextFrom + RESOURCE_PAGE_SIZE, visible.size()))
                        .stream().filter(choice -> !candidates.selectedIdentities().contains(resourceChoiceIdentity(choice))).toList();
                if (!next.isEmpty()) {
                    safePage = nextPage;
                    remaining = next;
                    break;
                }
            }
        }
        return new ResourceCandidates(candidates.expiresAt(), candidates.movieId(), candidates.movieTitle(),
                candidates.allResources(), remaining, safePage,
                candidates.providerFilter(), candidates.selectedIdentities());
    }

    private Set<String> allowedTransferProviders(MovieMetadata movie) {
        return shareProviders().stream().filter(provider -> DriveTransferPolicy.allowedQqTemporary(movie, provider))
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }

    private ResourceCandidates excludePolicyBlockedCandidates(ResourceCandidates candidates, MovieMetadata movie) {
        Set<String> excluded = new LinkedHashSet<>(candidates.selectedIdentities());
        for (ResourceChoice choice : candidates.allResources()) {
            if (choice.originalOnly() && !"GUANGYA".equalsIgnoreCase(choice.provider())
                    || !DriveTransferPolicy.allowedQqTemporary(movie, choice.provider())
                    || manualDisk(choice.resourceLink()) && temporarySelfShareMode()
                            && currentDirectLibraryResource(movie, choice) == null) excluded.add(resourceChoiceIdentity(choice));
        }
        String provider = hasText(candidates.providerFilter()) && !DriveTransferPolicy.allowedQqTemporary(movie, candidates.providerFilter())
                ? null : candidates.providerFilter();
        return resourceCandidatesForPage(new ResourceCandidates(candidates.expiresAt(), candidates.movieId(),
                candidates.movieTitle(), candidates.allResources(), List.of(), candidates.page(), provider, Set.copyOf(excluded)), candidates.page());
    }

    private List<ResourceChoice> visibleResourceCandidates(ResourceCandidates candidates) {
        if (!hasText(candidates.providerFilter())) {
            return candidates.allResources();
        }
        return candidates.allResources().stream()
                .filter(choice -> candidates.providerFilter().equalsIgnoreCase(choice.provider()))
                .toList();
    }

    private ResourceCandidates removeSelectedResource(String userKey, ResourceCandidates candidates, ResourceChoice selected) {
        Set<String> selectedIdentities = new LinkedHashSet<>(candidates.selectedIdentities());
        selectedIdentities.add(resourceChoiceIdentity(selected));
        if (candidates.allResources().stream().allMatch(choice -> selectedIdentities.contains(resourceChoiceIdentity(choice)))) {
            // An empty replacement search must not resurrect the same URLs on the next “资源” command.
            resourceSearchContexts.computeIfPresent(candidateUserKey(userKey), (key, context) ->
                    context.movieId().equals(candidates.movieId())
                            ? new ResourceSearchContext(context.expiresAt(), context.movieId(), context.keyword(), Set.copyOf(selectedIdentities))
                            : context);
            return null;
        }
        return resourceCandidatesForPage(new ResourceCandidates(
                candidates.expiresAt(), candidates.movieId(), candidates.movieTitle(), candidates.allResources(), List.of(),
                candidates.page(), candidates.providerFilter(), Set.copyOf(selectedIdentities)), candidates.page());
    }

    private String continuationReply(ResourceCandidates candidates) {
        if (candidates == null) return "";
        if (candidates.resources().isEmpty()) return "\n\n当前网盘候选已选完，可回复“资源”查看其他网盘。";
        return "\n\n剩余候选编号保持不变。\n" + resourcePageOnlyReply(candidates);
    }

    private String resourcePageOnlyReply(ResourceCandidates candidates) {
        StringBuilder reply = new StringBuilder("请选择资源（回复当前页序号）：");
        for (ResourceChoice choice : candidates.resources()) {
            reply.append("\n").append(resourceChoiceNumber(candidates, choice)).append(". ")
                    .append(displayResourceChoiceName(choice, candidates.movieTitle()))
                    .append(" [").append(resourceProviderLabel(choice.provider())).append("]");
            if (temporarySelfShareMode() && choice.resourceLink() != null) {
                reply.append(" [库内已有]");
            }
        }
        return reply.append("\n\n").append(resourcePageHint(candidates)).toString();
    }

    private String resourcePageHint(ResourceCandidates candidates) {
        int totalPages = Math.max(1, (visibleResourceCandidates(candidates).size() + RESOURCE_PAGE_SIZE - 1) / RESOURCE_PAGE_SIZE);
        StringBuilder reply = new StringBuilder("还可以继续选择其他资源：回复当前页序号 ")
                .append(resourceSelectionNumbers(candidates));
        if (totalPages > 1) {
            reply.append("；当前第 ").append(candidates.page()).append('/').append(totalPages)
                    .append(" 页，可回复“下一页”或“上一页”翻页");
        }
        return reply.toString();
    }

    private int resourceChoiceNumber(ResourceCandidates candidates, ResourceChoice choice) {
        return visibleResourceCandidates(candidates).indexOf(choice) % RESOURCE_PAGE_SIZE + 1;
    }

    private String resourceChoiceIdentity(ResourceChoice choice) {
        return choice.provider().toUpperCase(Locale.ROOT) + ":" + resourceIdentity(choice.provider(), choice.identity());
    }

    private String resourceSelectionNumbers(ResourceCandidates candidates) {
        List<Integer> numbers = candidates.resources().stream().map(choice -> resourceChoiceNumber(candidates, choice)).toList();
        if (numbers.isEmpty()) return "无";
        int first = numbers.get(0);
        int last = numbers.get(numbers.size() - 1);
        if (numbers.size() > 1 && last - first + 1 == numbers.size()) return first + "-" + last;
        return numbers.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining("、"));
    }

    private void rememberResourceCandidates(String userKey, MovieMetadata movie, List<ResourceChoice> links) {
        rememberResourceCandidates(userKey, movie, links, Set.of());
    }

    private void rememberResourceCandidates(String userKey, MovieMetadata movie, List<ResourceChoice> links,
            Set<String> excluded) {
        if (movie == null || links == null || links.isEmpty()) {
            return;
        }
        String key = candidateUserKey(userKey);
        suggestedCandidates.remove(key);
        List<ResourceChoice> all = List.copyOf(links);
        resourceCandidates.put(key, resourceCandidatesForPage(new ResourceCandidates(
                now().plusSeconds(RESOURCE_CONTEXT_TTL_SECONDS),
                movie.getId(),
                title(movie),
                all,
                all,
                1,
                null, Set.copyOf(excluded)), 1));
    }

    private boolean removeExpiredResourceCandidates(String userKey) {
        String key = candidateUserKey(userKey);
        ResourceCandidates candidates = resourceCandidates.get(key);
        if (candidates == null || !candidates.expiresAt().isBefore(now())) {
            return false;
        }
        resourceCandidates.remove(key, candidates);
        return true;
    }

    private ResourceCandidates activeResourceCandidates(String userKey) {
        String key = candidateUserKey(userKey);
        ResourceCandidates candidates = resourceCandidates.get(key);
        if (candidates != null && candidates.expiresAt().isBefore(now())) {
            resourceCandidates.remove(key);
            return null;
        }
        return candidates;
    }

    private ResourceSearchContext activeResourceSearchContext(String userKey) {
        String key = candidateUserKey(userKey);
        ResourceSearchContext context = resourceSearchContexts.get(key);
        if (context != null && context.expiresAt().isBefore(now())) {
            resourceSearchContexts.remove(key);
            return null;
        }
        return context;
    }

    private ResourcePreference parseResourcePreference(String value) {
        return QqResourcePreferenceParser.parse(
                value,
                safeMaxResults(),
                MAX_SELECTABLE_RESOURCES);
    }

    private boolean needsMetadataSync(MovieMetadata movie) {
        if (movie == null) {
            return true;
        }
        if (hasText(movie.getId()) && movie.getId().startsWith("qq_")) {
            return true;
        }
        return movie.getTmdbId() == null
                && !hasText(movie.getSummary())
                && (movie.getGenres() == null || movie.getGenres().isEmpty())
                && (movie.getRegions() == null || movie.getRegions().isEmpty());
    }

    private boolean isUpcoming(MovieMetadata movie) {
        if (movie == null) {
            return false;
        }
        LocalDate releaseDate = firstReleaseDate(movie.getReleaseDates());
        if (releaseDate != null) {
            return releaseDate.isAfter(LocalDate.now());
        }
        return movie.getYear() != null && movie.getYear() > LocalDate.now().getYear();
    }

    private LocalDate firstReleaseDate(String releaseDates) {
        if (!hasText(releaseDates)) {
            return null;
        }
        LocalDate earliest = null;
        Matcher dates = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}").matcher(releaseDates);
        while (dates.find()) {
            try {
                LocalDate date = LocalDate.parse(dates.group());
                if (earliest == null || date.isBefore(earliest)) earliest = date;
            } catch (DateTimeParseException ignored) { /* Ignore malformed source dates. */ }
        }
        return earliest;
    }

    private void markTrailer(MovieMetadata movie) {
        if (movie != null && !"TRAILER".equalsIgnoreCase(movie.getResourceStatus())) {
            movie.setResourceStatus("TRAILER");
            movie.setUpdatedAt(LocalDateTime.now());
            movieService.updateById(movie);
        }
    }

    private String buildUpcomingReply(MovieMetadata movie) {
        StringBuilder reply = new StringBuilder();
        reply.append("片名：").append(title(movie));
        if (movie.getYear() != null) {
            reply.append(" (").append(movie.getYear()).append(")");
        }
        appendLine(reply, "类型", join(movie.getGenres()));
        appendLine(reply, "地区", join(movie.getRegions()));
        appendLine(reply, "评分", rating(movie));
        appendLine(reply, "简介", trim(movie.getSummary(), 180));
        reply.append("\n\n影片尚未上映或流媒体资源未发布，暂不进行网盘搜索。");
        return reply.toString();
    }

    private boolean allowSearch(String userKey) {
        int limit = Math.max(1, qqBotProperties.getRateLimitPerMinute());
        boolean web = userKey != null && userKey.startsWith("web:");
        if (web) {
            limit = 5;
            if (searchLimitConfig != null) {
                try {
                    limit = Math.max(1, Math.min(60, Integer.parseInt(searchLimitConfig.getConfigValue(
                            "resource.search.rate_limit_per_minute", "5"))));
                } catch (NumberFormatException ignored) { /* Invalid legacy value uses safe default. */ }
            }
        }
        if (rateLimiter == null) return false;
        try {
            return rateLimiter.retryAfterMillis(web ? "web-search-user" : "qq-user", candidateUserKey(userKey), limit, Duration.ofMinutes(1)) == 0;
        } catch (org.springframework.web.server.ResponseStatusException unavailable) {
            return false;
        }
    }

    private int scoreMovie(MovieMetadata movie, String keyword) {
        String normalized = compactTitle(firstText(SeasonSearchUtils.baseTitle(keyword), keyword));
        int score = 0;
        score += exactScore(movie.getTitleCn(), normalized, 100);
        score += exactScore(movie.getTitleEn(), normalized, 90);
        score += exactScore(movie.getSeriesName(), normalized, 80);
        score += containsScore(movie.getAliases(), normalized, 40);
        score += movie.getPopularity() == null ? 0 : Math.min(movie.getPopularity(), 20);
        return score;
    }

    private int exactScore(String value, String keyword, int exactScore) {
        if (!hasText(value)) {
            return 0;
        }
        String normalized = compactTitle(value);
        if (normalized.equals(keyword)) {
            return exactScore;
        }
        return normalized.contains(keyword) ? exactScore / 2 : 0;
    }

    private int containsScore(String value, String keyword, int score) {
        return hasText(value) && compactTitle(value).contains(keyword) ? score : 0;
    }

    private List<ResourceLink> loadResources(String movieId) {
        return loadResources(movieId, Set.of(), MAX_REPLY_RESOURCES);
    }

    private List<ResourceLink> loadResources(
            String movieId,
            Set<String> providers,
            int maxResults) {
        return loadResources(movieId, providers, maxResults, false);
    }

    private List<ResourceLink> loadOwnedResources(String movieId, Set<String> providers, int maxResults) {
        int limit = Math.min(Math.max(maxResults, 1), 100);
        return resourceLinkService.list(excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                .eq("movie_id", movieId)
                .in("provider", providers)
                .eq("type", "DISK")
                .isNull("deleted_at")
                .eq("audit_status", 1)
                .eq("status", "ACTIVE"))
                .orderByDesc("created_at")
                .last("LIMIT " + limit)).stream()
                .filter(link -> link != null && providers.contains(firstText(link.getProvider(), "").toUpperCase(Locale.ROOT)))
                .filter(this::isOwnedShare)
                .toList();
    }

    private List<ResourceLink> loadOwnedResourcesForReply(
            MovieMetadata movie,
            Set<String> providers,
            int maxResults) {
        int limit = safeMaxResults(maxResults);
        int candidateLimit = Math.min(Math.max(limit * 5, 20), 100);
        List<ResourceLink> sameMovieCandidates = loadOwnedResources(movie.getId(), providers, candidateLimit).stream()
                .filter(link -> link != null && DriveTransferPolicy.allowedQqTemporary(movie, link.getProvider()))
                .sorted(Comparator.comparingInt(link -> ownedResourcePriority(link, movie)))
                .toList();
        Map<String, ResourceLink> unique = new LinkedHashMap<>();
        Set<String> inspected = new LinkedHashSet<>();
        for (ResourceLink candidate : sameMovieCandidates) {
            if (!inspected.add(resourceIdentity(candidate))) {
                continue;
            }
            ResourceLink ready = prepareResourceForReply(candidate);
            if (ready != null) {
                unique.put(resourceIdentity(ready), ready);
            }
            if (unique.size() >= limit && hasProviderCoverage(unique.values(), providers)) {
                break;
            }
        }

        String requestedTitle = title(movie);
        String baseTitle = SeasonSearchUtils.baseTitle(requestedTitle);
        if (!hasText(baseTitle) || baseTitle.length() < 2) {
            return selectOwnedResources(unique.values(), providers, limit);
        }
        List<ResourceLink> relatedCandidates = resourceLinkService.list(excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                .ne("movie_id", movie.getId())
                .in("provider", providers)
                .eq("type", "DISK")
                .isNull("deleted_at")
                .eq("source", "RESOURCE_HUB")
                .eq("audit_status", 1)
                .eq("status", "ACTIVE")
                .like("name", baseTitle))
                .orderByDesc("created_at")
                .last("LIMIT 50"));
        for (ResourceLink candidate : relatedCandidates) {
            if (!inspected.add(resourceIdentity(candidate))) {
                continue;
            }
            if (candidate == null || !DriveTransferPolicy.allowedQqTemporary(movie, candidate.getProvider()) || !isOwnedShare(candidate)
                    || !SeasonSearchUtils.hasSeasonMarker(candidate.getName())
                    || !SeasonSearchUtils.matchesRequestedSeason(candidate.getName(), requestedTitle)
                    || !ResourceTitleMatcher.isRelevant(movie, candidate.getName(), requestedTitle)) {
                continue;
            }
            ResourceLink ready = prepareResourceForReply(candidate);
            if (ready != null) {
                unique.putIfAbsent(resourceIdentity(ready), ready);
            }
            if (unique.size() >= limit && hasProviderCoverage(unique.values(), providers)) {
                break;
            }
        }
        return selectOwnedResources(unique.values(), providers, limit);
    }

    private boolean hasProviderCoverage(
            java.util.Collection<ResourceLink> links,
            Set<String> providers) {
        return providers.stream().allMatch(provider -> links.stream()
                .anyMatch(link -> provider.equalsIgnoreCase(link.getProvider())));
    }

    private List<ResourceLink> selectOwnedResources(
            java.util.Collection<ResourceLink> candidates,
            Set<String> providers,
            int limit) {
        List<ResourceLink> result = new ArrayList<>();
        for (String provider : List.of("QUARK", "XUNLEI", "BAIDU")) {
            if (!providers.contains(provider)) {
                continue;
            }
            candidates.stream()
                    .filter(link -> provider.equalsIgnoreCase(link.getProvider()))
                    .findFirst()
                    .ifPresent(link -> {
                        if (result.size() < limit && !result.contains(link)) {
                            result.add(link);
                        }
                    });
        }
        for (ResourceLink link : candidates) {
            if (result.size() >= limit) {
                break;
            }
            if (!providers.contains(firstText(link.getProvider(), "").toUpperCase(Locale.ROOT))) {
                continue;
            }
            if (!result.contains(link)) {
                result.add(link);
            }
        }
        return List.copyOf(result);
    }

    private List<ResourceChoice> prioritizeResourceChoices(List<ResourceChoice> candidates, Set<ResourceChoice> deferred) {
        Map<String, ResourceChoice> unique = new LinkedHashMap<>();
        for (ResourceChoice candidate : candidates.stream().filter(java.util.Objects::nonNull)
                .filter(choice -> !pausedProvider(choice.provider()))
                .sorted(Comparator.comparing((ResourceChoice choice) -> choice.resourceLink() == null)
                        .thenComparing(choice -> !choice.gyingSource())).toList()) {
            if (hasText(candidate.identity())) {
                unique.putIfAbsent(resourceIdentity(candidate.provider(), candidate.identity()), candidate);
            }
        }
        List<ResourceChoice> quark = unique.values().stream()
                .filter(choice -> "QUARK".equalsIgnoreCase(choice.provider()) && !deferred.contains(choice))
                .toList();
        List<ResourceChoice> other = unique.values().stream()
                .filter(choice -> !"QUARK".equalsIgnoreCase(choice.provider()))
                .toList();
        List<ResourceChoice> result = new ArrayList<>();
        unique.values().stream()
                .filter(choice -> choice.resourceLink() != null && !deferred.contains(choice))
                .limit(MAX_SELECTABLE_RESOURCES)
                .forEach(result::add);
        long fallbackSlots = unique.values().stream()
                .anyMatch(choice -> choice.resourceLink() == null && !choice.gyingSource() && !deferred.contains(choice)) ? 1 : 0;
        long gyingLimit = Math.max(MAX_SELECTABLE_RESOURCES - result.size() - fallbackSlots, 0);
        unique.values().stream()
                .filter(choice -> choice.resourceLink() == null && choice.gyingSource() && !deferred.contains(choice))
                .limit(gyingLimit).forEach(result::add);
        if (fallbackSlots > 0 && result.size() < MAX_SELECTABLE_RESOURCES && !result.isEmpty()) unique.values().stream()
                .filter(choice -> choice.resourceLink() == null && !choice.gyingSource() && !deferred.contains(choice))
                .findFirst().ifPresent(result::add);
        quark.stream().filter(choice -> !result.contains(choice)).limit(Math.min(PREFERRED_QUARK_RESOURCE_COUNT, MAX_SELECTABLE_RESOURCES - result.size())).forEach(result::add);
        other.stream().filter(choice -> !result.contains(choice)).limit(Math.max(MAX_SELECTABLE_RESOURCES - result.size(), 0)).forEach(result::add);
        if (result.size() < MAX_SELECTABLE_RESOURCES) {
            quark.stream().filter(choice -> !result.contains(choice))
                    .limit(MAX_SELECTABLE_RESOURCES - result.size())
                    .forEach(result::add);
        }
        unique.values().stream().filter(deferred::contains)
                .limit(MAX_SELECTABLE_RESOURCES - result.size()).forEach(result::add);
        return List.copyOf(result);
    }

    private String resourceIdentity(ResourceLink link) {
        if (link != null && hasText(link.getUrl())) {
            return resourceIdentity(link.getProvider(), link.getUrl());
        }
        return link != null && link.getId() != null ? "id:" + link.getId() : "missing";
    }

    private String resourceIdentity(String provider, String value) {
        if ("BAIDU".equalsIgnoreCase(provider)) {
            try { return BaiduWebClient.normalizeShareUrl(value, null); }
            catch (Exception invalid) { return value.trim(); }
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private List<ResourceLink> loadResources(
            String movieId,
            Set<String> providers,
            int maxResults,
            boolean ownedQuarkOnly) {
        int limit = safeMaxResults(maxResults);
        QueryWrapper<ResourceLink> query = new QueryWrapper<ResourceLink>()
                .eq("movie_id", movieId)
                .eq("type", "DISK")
                .isNull("deleted_at")
                .eq("audit_status", 1)
                .eq("status", "ACTIVE");
        if (providers != null && !providers.isEmpty()) {
            query.in("provider", providers);
        }
        if (ownedQuarkOnly) {
            query.eq("source", "RESOURCE_HUB");
        }
        List<ResourceLink> candidates = resourceLinkService.list(query
                .orderByDesc("created_at")
                .last("LIMIT " + Math.min(Math.max(limit * 5, 20), 100))).stream()
                .filter(link -> providers == null
                        || providers.isEmpty()
                        || providers.contains(link != null && hasText(link.getProvider())
                                ? link.getProvider().trim().toUpperCase()
                                : ""))
                .filter(link -> !ownedQuarkOnly || isOwnedShare(link))
                .sorted(Comparator.comparingInt(this::resourceReplyPriority))
                .toList();
        List<ResourceLink> resources = new ArrayList<>();
        for (ResourceLink link : candidates) {
            ResourceLink ready = prepareResourceForReply(link);
            if (ready != null) {
                resources.add(ready);
            }
            if (resources.size() >= limit) {
                break;
            }
        }
        return resources;
    }

    private int resourceReplyPriority(ResourceLink link) {
        if (isOwnedShare(link)) {
            return 0;
        }
        return link != null && "QUARK".equalsIgnoreCase(link.getProvider()) ? 1 : 2;
    }

    private boolean isOwnedShare(ResourceLink link) {
        if (link != null && "BAIDU".equalsIgnoreCase(link.getProvider())) return validateBaiduLink(link);
        if (!isCloudDiskResource(link) || !OWNED_SHARE_PROVIDERS.contains(
                firstText(link.getProvider(), "").toUpperCase(Locale.ROOT))) {
            return false;
        }
        if ("RESOURCE_HUB".equalsIgnoreCase(link.getSource())
                || "GYING_PUBLISHED".equalsIgnoreCase(link.getSource())) {
            return true;
        }
        if (!"GYING".equalsIgnoreCase(link.getSource())
                || link.getId() == null
                || !hasText(link.getUrl())) {
            return false;
        }
        try {
            ResourceDiscoveryResult discovery = discoveryResultService.getOne(
                    new QueryWrapper<ResourceDiscoveryResult>()
                    .eq("resource_link_id", link.getId())
                    .eq("share_url", link.getUrl())
                    .eq("status", "SAVED")
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"),
                    false);
            if (discovery == null) {
                return false;
            }
            if ("XUNLEI".equalsIgnoreCase(link.getProvider())) {
                return xunleiTransferTaskService.count(new QueryWrapper<XunleiTransferTask>()
                        .eq("discovery_result_id", discovery.getId())
                        .eq("share_url", link.getUrl())
                        .eq("status", "SUCCEEDED")
                        .isNotNull("saved_path")) > 0;
            }
            return quarkTransferTaskService.count(new QueryWrapper<QuarkTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .eq("share_url", link.getUrl())
                    .isNotNull("saved_path")) > 0;
        } catch (Exception error) {
            log.warn("Failed to verify legacy GYING owned share {}", link.getId(), error);
            return false;
        }
    }

    private int ownedResourcePriority(ResourceLink link, MovieMetadata movie) {
        int health = isNormalLink(link) ? 0 : 20;
        int coverage = resourceCoveragePriority(link == null ? null : link.getName(), title(movie));
        int ownership = link != null && link.getUploaderId() != null ? 0 : 1;
        return health + coverage + ownership;
    }

    private int resourceCoveragePriority(String resourceTitle, String requestedTitle) {
        if (!hasText(resourceTitle)) {
            return 8;
        }
        String compact = resourceTitle.replaceAll("\\s+", "");
        if (compact.matches("(?s).*(?:\u5168\u96c6|\u5168\u5b63|\u5168\\d+\u5b63|\\d+[-~\u81f3]\\d+\u5b63).*$")) {
            return 0;
        }
        boolean requestedSeason = SeasonSearchUtils.matchesRequestedSeason(resourceTitle, requestedTitle);
        if (requestedSeason && compact.matches("(?s).*(?:\u5b8c\u7ed3|\u5168\u96c6|\u5168\\d+\u96c6).*$")) {
            return 1;
        }
        if (compact.matches("(?is).*(?:\u66f4\u65b0\u81f3|\u7b2c\\d+\u96c6|S\\d+E\\d+|\\bE\\d+).*$")) {
            return 6;
        }
        return requestedSeason ? 2 : 4;
    }

    private boolean validateBaiduLink(ResourceLink link) {
        if (link == null || baiduTransfers == null || BaiduTemporaryScope.RESOURCE_SOURCE.equals(link.getSource())
                || link.getDeletedAt() != null || !"ACTIVE".equalsIgnoreCase(link.getStatus()) || !hasText(link.getUrl())) return false;
        String key = java.util.Objects.toString(link.getId(), "") + ":" + link.getUrl();
        Map<String, Boolean> cached = baiduValidation.get();
        if (cached != null && cached.containsKey(key)) return cached.get(key);
        boolean valid;
        try { valid = baiduTransfers.validateOwnedResource(link); }
        catch (Exception unavailable) { valid = false; }
        if (cached != null) cached.put(key, valid);
        return valid;
    }

    private ResourceLink prepareResourceForReply(ResourceLink link) {
        return timedSearchStage("pre_reply_check", () -> prepareResourceForReplyInternal(link));
    }

    private ResourceLink prepareResourceForReplyInternal(ResourceLink link) {
        if (!permittedQuarkOwnedAccount(link)) return null;
        if (link != null && "BAIDU".equalsIgnoreCase(link.getProvider())) {
            return isCloudDiskResource(link) && validateBaiduLink(link) ? link : null;
        }
        if (!isCloudDiskResource(link)) {
            return null;
        }
        if (isPermanentInvalid(link)) {
            return null;
        }
        if (!requiresLiveValidation(link)) {
            return isNormalLink(link) ? link : null;
        }

        LinkCheckResult currentCheck = checkLink(link.getUrl());
        if (currentCheck.checked() && currentCheck.valid()) {
            try {
                verifySavedFolder(link);
                markLinkNormal(link);
                return link;
            } catch (Exception e) {
                String reason = "Saved Quark folder is unusable: " + safeError(e.getMessage());
                markLinkInvalid(link, reason);
                retireTransferForRediscovery(link, reason);
                return null;
            }
        }
        if (!currentCheck.checked()) {
            String reason = "Unable to verify share link: " + safeError(currentCheck.message());
            recordLinkValidationUnavailable(link, reason);
            if (isNormalLink(link)) {
                try {
                    verifySavedFolder(link);
                } catch (Exception e) {
                    if (isConfirmedEmptySavedFolderError(e)) {
                        String folderReason = "Saved Quark folder is unusable: " + safeError(e.getMessage());
                        markLinkInvalid(link, folderReason);
                        retireTransferForRediscovery(link, folderReason);
                        return null;
                    }
                }
                return link;
            }
            return null;
        }
        if (!canRefreshShare(link)) {
            String reason = firstText(currentCheck.message(), "Link is invalid and cannot be refreshed");
            if (isTrustedPublishedShare(link)) {
                markLinkSuspected(link, reason);
                return link;
            }
            markLinkInvalid(link, reason);
            retireTransferForRediscovery(link, reason);
            return null;
        }

        ResourceLink refreshed;
        try {
            refreshed = refreshShareLink(link);
        } catch (Exception e) {
            log.warn("Failed to refresh invalid resource link {}", link.getId(), e);
            String reason = "Share refresh failed: " + safeError(e.getMessage());
            markLinkInvalid(link, reason);
            retireTransferForRediscovery(link, reason);
            return null;
        }
        if (refreshed == null || !hasText(refreshed.getUrl())) {
            String reason = "Unable to refresh invalid share link";
            markLinkInvalid(link, reason);
            retireTransferForRediscovery(link, reason);
            return null;
        }
        LinkCheckResult refreshedCheck = checkLink(refreshed.getUrl());
        if (refreshedCheck.checked() && refreshedCheck.valid()) {
            try {
                verifySavedFolder(refreshed);
                markLinkNormal(refreshed);
                return refreshed;
            } catch (Exception e) {
                String reason = "Refreshed saved folder is unusable: " + safeError(e.getMessage());
                markLinkInvalid(refreshed, reason);
                retireTransferForRediscovery(refreshed, reason);
                return null;
            }
        }
        if (!refreshedCheck.checked()) {
            markLinkSuspected(refreshed, "Unable to verify refreshed share link: " + safeError(refreshedCheck.message()));
            return null;
        }
        markLinkInvalid(refreshed, PERMANENT_LINK_INVALID_REASON);
        retireTransferForRediscovery(refreshed, PERMANENT_LINK_INVALID_REASON);
        return null;
    }

    private boolean permittedQuarkOwnedAccount(ResourceLink link) {
        if (link == null || !"QUARK".equalsIgnoreCase(link.getProvider()) || searchLimitConfig == null
                || !"false".equalsIgnoreCase(searchLimitConfig.getConfigValue("qq.bot.quark_backup_enabled", "true"))) return true;
        try {
            QuarkTransferTask task = findTransferTask(link);
            String owner = task == null ? null : QqTransferMarker.quarkAccountId(task.getRequestPayload());
            if (owner == null) return true;
            if (quarkCollectionClient == null) return false;
            List<String> accounts = quarkCollectionClient.getConfiguredAccountIds();
            return accounts != null && !accounts.isEmpty() && owner.equals(accounts.get(0));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean requiresLiveValidation(ResourceLink link) {
        return "QUARK".equalsIgnoreCase(link.getProvider())
                || "XUNLEI".equalsIgnoreCase(link.getProvider())
                || link.getUrl().toLowerCase().contains("pan.quark.cn/s/")
                || link.getUrl().toLowerCase().contains("pan.xunlei.com/s/");
    }

    private void verifySavedFolder(ResourceLink link) {
        if (!"QUARK".equalsIgnoreCase(link.getProvider())) {
            return;
        }
        QuarkTransferTask task = findTransferTask(link);
        if (task == null || !"SUBMITTED".equalsIgnoreCase(task.getStatus()) || !hasText(task.getSavedPath())) {
            return;
        }
        quarkShareService.ensureShareUrl(task);
    }

    private boolean isConfirmedEmptySavedFolderError(Exception error) {
        String message = error == null ? null : error.getMessage();
        if (!hasText(message)) return false;
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("has no transferred media files")
                || lower.contains("save path does not exist")
                || lower.contains("has no shareable media files");
    }

    private void retireTransferForRediscovery(ResourceLink link, String reason) {
        LocalDateTime now = LocalDateTime.now();
        if ("BAIDU".equalsIgnoreCase(link.getProvider())) return;
        if ("XUNLEI".equalsIgnoreCase(link.getProvider())) {
            XunleiTransferTask task = findXunleiTransferTask(link);
            if (task != null) {
                task.setStatus("FAILED");
                task.setLastError(trim(reason, 1000));
                task.setFinishedAt(now);
                task.setUpdatedAt(now);
                xunleiTransferTaskService.updateById(task);
            }
        } else {
            QuarkTransferTask task = findTransferTask(link);
            if (task != null) {
                task.setStatus("FAILED");
                task.setLastError(trim(reason, 1000));
                task.setFinishedAt(now);
                task.setUpdatedAt(now);
                quarkTransferTaskService.updateById(task);
            }
        }
        ResourceDiscoveryResult discovery = findDiscovery(link);
        if (discovery != null) {
            discovery.setStatus("FAILED");
            discovery.setFailureReason(trim(reason, 1000));
            discovery.setUpdatedAt(now);
            discoveryResultService.updateById(discovery);
        }
    }
    private LinkCheckResult checkLink(String url) {
        try {
            LinkCheckResult result = panSouClient.checkLink(url);
            return result == null
                    ? new LinkCheckResult(url, false, false, "Link validation unavailable")
                    : result;
        } catch (Exception e) {
            log.warn("PanSou link check failed for {}", url, e);
            return new LinkCheckResult(url, false, false, safeError(e.getMessage()));
        }
    }

    private ResourceLink refreshShareLink(ResourceLink link) {
        QuarkTransferTask task = findTransferTask(link);
        if (task == null || !hasText(task.getOriginalUrl())) {
            return null;
        }
        ResourceDiscoveryResult discovery = findDiscovery(link);
        LocalDateTime now = LocalDateTime.now();
        task.setShareUrl(null);
        task.setShareUrlHash(null);
        task.setStatus("FAILED");
        task.setLastError("QQ reply detected an invalid Quark share; re-transfer requested");
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        quarkTransferTaskService.updateById(task);
        if (discovery != null) {
            discovery.setShareUrl(null);
            discovery.setShareUrlHash(null);
            discovery.setStatus("FAILED");
            discovery.setFailureReason(task.getLastError());
            discovery.setUpdatedAt(now);
            discoveryResultService.updateById(discovery);
        }
        try {
            quarkTransferRunnerService.submitOne(task.getId());
        } catch (Exception error) {
            log.warn("Failed to re-transfer invalid Quark resource {}", link.getId(), error);
            return null;
        }
        QuarkTransferTask refreshed = quarkTransferTaskService.getById(task.getId());
        if (refreshed == null || !hasText(refreshed.getSavedPath())) {
            return null;
        }
        String shareUrl = quarkShareService.ensureShareUrl(refreshed);
        if (!hasText(shareUrl)) return null;
        return resourceLinkService.getById(link.getId());
    }

    private ResourceDiscoveryResult findDiscovery(ResourceLink link) {
        if (link == null || link.getId() == null) {
            return null;
        }
        return discoveryResultService.getOne(new QueryWrapper<ResourceDiscoveryResult>()
                .eq("resource_link_id", link.getId())
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private QuarkTransferTask findTransferTask(ResourceLink link) {
        ResourceDiscoveryResult discovery = findDiscovery(link);
        if (discovery != null && discovery.getId() != null) {
            QuarkTransferTask byDiscovery = quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (byDiscovery != null) {
                return byDiscovery;
            }
        }
        if (!hasText(link.getUrlHash())) {
            return null;
        }
        return quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", link.getMovieId())
                .eq("share_url_hash", link.getUrlHash())
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private XunleiTransferTask findXunleiTransferTask(ResourceLink link) {
        ResourceDiscoveryResult discovery = findDiscovery(link);
        if (discovery != null && discovery.getId() != null) {
            XunleiTransferTask byDiscovery = xunleiTransferTaskService.getOne(
                    new QueryWrapper<XunleiTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (byDiscovery != null) {
                return byDiscovery;
            }
        }
        if (!hasText(link.getUrlHash())) {
            return null;
        }
        return xunleiTransferTaskService.getOne(new QueryWrapper<XunleiTransferTask>()
                .eq("movie_id", link.getMovieId())
                .eq("share_url_hash", link.getUrlHash())
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private static boolean manualDisk(ResourceLink link) {
        return link != null && MANUAL_SOURCE.equalsIgnoreCase(link.getSource()) && "DISK".equalsIgnoreCase(link.getType());
    }

    private boolean isNormalLink(ResourceLink link) {
        if (manualDisk(link)) {
            return "NORMAL".equalsIgnoreCase(link.getLinkStatus()) && !hasText(link.getLastCheckError())
                    && (link.getReportCount() == null || link.getReportCount() == 0);
        }
        return !hasText(link.getLinkStatus()) || "NORMAL".equalsIgnoreCase(link.getLinkStatus());
    }

    private boolean isPermanentInvalid(ResourceLink link) {
        return "INVALID".equalsIgnoreCase(link.getLinkStatus())
                && PERMANENT_LINK_INVALID_REASON.equals(link.getLastCheckError());
    }

    private boolean canRefreshShare(ResourceLink link) {
        return "QUARK".equalsIgnoreCase(link.getProvider())
                && ("RESOURCE_HUB".equalsIgnoreCase(link.getSource())
                    || "GYING".equalsIgnoreCase(link.getSource())
                    || "GYING_PUBLISHED".equalsIgnoreCase(link.getSource()))
                && resourceHubProperties.getQuark().isShareEnabled();
    }

    private boolean isTrustedPublishedShare(ResourceLink link) {
        return link != null && ("GYING_PUBLISHED".equalsIgnoreCase(link.getSource())
                || "RESOURCE_HUB".equalsIgnoreCase(link.getSource()))
                && OWNED_SHARE_PROVIDERS.contains(firstText(link.getProvider(), "").toUpperCase(Locale.ROOT));
    }

    private void markLinkNormal(ResourceLink link) {
        link.setLinkStatus("NORMAL");
        link.setValidatedAt(LocalDateTime.now());
        link.setLastCheckError(null);
        resourceLinkService.updateById(link);
    }

    private void markLinkInvalid(ResourceLink link, String reason) {
        link.setStatus("INACTIVE");
        link.setLinkStatus("INVALID");
        link.setValidatedAt(LocalDateTime.now());
        link.setLastCheckError(trim(reason, 1000));
        resourceLinkService.updateById(link);
    }

    private void markLinkSuspected(ResourceLink link, String reason) {
        link.setLinkStatus("SUSPECTED_INVALID");
        link.setValidatedAt(LocalDateTime.now());
        link.setLastCheckError(trim(reason, 1000));
        resourceLinkService.updateById(link);
    }

    private void recordLinkValidationUnavailable(ResourceLink link, String reason) {
        link.setLastCheckError(trim(reason, 1000));
        link.setUpdatedAt(LocalDateTime.now());
        resourceLinkService.updateById(link);
    }

    private boolean blocked(String value) {
        return com.gying.movie.utils.SearchKeywordPolicy.blocked(value, searchKeywordSnapshot.get() == null
                ? qqBotProperties.getBlockedKeywords() : searchKeywordSnapshot.get());
    }

    private boolean blockedMovie(MovieMetadata movie) {
        return movie != null && (blocked(movie.getTitleCn()) || blocked(movie.getTitleEn())
                || blocked(movie.getSeriesName()) || blocked(movie.getAliases()));
    }

    private String blockedReply(String userKey, String keyword) {
        String key = candidateUserKey(userKey);
        suggestedCandidates.remove(key);
        resourceCandidates.remove(key);
        resourceSearchContexts.remove(key);
        return finishSearch(userKey, keyword, "BLOCKED", null, 0,
                "搜索词包含不支持的内容，请更换关键词。", "blocked content policy");
    }

    private String buildNoResourceReply(MovieMetadata movie) {
        StringBuilder reply = new StringBuilder("暂无视频资源");
        Map<String, String> codes = new LinkedHashMap<>();
        for (ResourceLink link : loadP2pSeedSharesForNoVideoReply(movie)) {
            String code = com.gying.movie.utils.ShareCodeUtils.sanitize(link.getCode());
            codes.merge(link.getUrl(), code == null ? "" : code, (first, next) -> first.isEmpty() ? next : first);
        }
        codes.forEach((url, code) -> {
            reply.append("\n").append(url);
            if (hasText(code)) reply.append("\n提取码：").append(code);
        });
        return reply.toString();
    }

    private List<ResourceLink> loadP2pSeedSharesForNoVideoReply(MovieMetadata movie) {
        if (movie == null || !hasText(movie.getId())) return List.of();
        Set<String> providers = OWNED_SHARE_PROVIDERS;
        List<ResourceLink> rows = resourceLinkService.list(excludeExpiredTemporaryShares(new QueryWrapper<ResourceLink>()
                .eq("movie_id", movie.getId()).eq("type", "TORRENT")
                .eq("source", "GYING_P2P_ARCHIVE").in("provider", providers)
                .eq("status", "ACTIVE").eq("audit_status", 1).eq("link_status", "NORMAL")
                .isNotNull("validated_at").isNull("deleted_at").orderByDesc("created_at").last("LIMIT 10")));
        if (rows == null || rows.isEmpty()) return List.of();
        return rows.stream().filter(link -> link != null && movie.getId().equals(link.getMovieId())
                && "TORRENT".equalsIgnoreCase(link.getType())
                && "GYING_P2P_ARCHIVE".equalsIgnoreCase(link.getSource())
                && hasText(link.getProvider()) && providers.contains(link.getProvider().toUpperCase(Locale.ROOT))
                && "ACTIVE".equalsIgnoreCase(link.getStatus()) && Integer.valueOf(1).equals(link.getAuditStatus())
                && link.getDeletedAt() == null && link.getValidatedAt() != null
                && "NORMAL".equalsIgnoreCase(link.getLinkStatus())
                && !blocked(link.getName()) && validP2pSeedShareUrl(link))
                .toList();
    }

    private boolean validP2pSeedShareUrl(ResourceLink link) {
        if (link == null || !hasText(link.getUrl())) return false;
        try {
            java.net.URI uri = java.net.URI.create(link.getUrl().trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getPort() != -1 || uri.getFragment() != null) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            boolean sharePath = uri.getPath() != null && uri.getPath().matches("/s/[A-Za-z0-9_-]{4,128}");
            if (!sharePath) return false;
            return switch (link.getProvider().toUpperCase(Locale.ROOT)) {
                case "QUARK" -> host.equals("pan.quark.cn");
                case "XUNLEI" -> host.equals("pan.xunlei.com");
                case "BAIDU" -> (host.equals("pan.baidu.com") || host.equals("yun.baidu.com"))
                        && link.getUrl().equals(com.gying.movie.client.BaiduWebClient.normalizedShareUrl(link.getUrl(), null));
                default -> false;
            };
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private String buildResourceSelectionReply(MovieMetadata movie, ResourceCandidates candidates, List<String> transferNotes) {
        List<ResourceChoice> links = candidates.resources();
        StringBuilder reply = new StringBuilder("片名：").append(title(movie));
        if (movie.getYear() != null) {
            reply.append(" (").append(movie.getYear()).append(")");
        }
        appendLine(reply, "类型", join(movie.getGenres()));
        appendLine(reply, "地区", join(movie.getRegions()));
        appendLine(reply, "评分", rating(movie));
        appendLine(reply, "简介", trim(movie.getSummary(), 180));
        List<ResourceChoice> ownedChoices = links == null ? List.of() : links.stream()
                .filter(choice -> choice != null && choice.resourceLink() != null
                        && (!temporarySelfShareMode() || isDirectLibraryResource(movie, choice.resourceLink())))
                .toList();
        boolean hasTemporaryLibraryChoices = temporarySelfShareMode() && links != null && links.stream()
                .anyMatch(choice -> choice != null && choice.resourceLink() != null);
        if (!ownedChoices.isEmpty()) {
            reply.append("\n\n资源库已有资源（可直接使用）：");
            appendGroupedResources(reply, ownedChoices.stream().map(ResourceChoice::resourceLink).toList(), title(movie));
            reply.append("\n\n如需其他版本或网盘，请继续回复下面的资源序号：");
        } else if (hasTemporaryLibraryChoices) {
            reply.append("\n\n请选择资源（库内已有资源已优先排在前面，回复序号后再返回对应资源）：");
        } else {
            reply.append("\n\n请选择资源（回复序号后再返回对应资源）：");
        }
        for (ResourceChoice choice : links) {
            reply.append("\n").append(resourceChoiceNumber(candidates, choice)).append(". ")
                    .append(displayResourceChoiceName(choice, title(movie)))
                    .append(" [").append(resourceProviderLabel(choice.provider())).append("]");
            if (temporarySelfShareMode() && choice.resourceLink() != null) {
                reply.append(" [库内已有]");
            }
        }
        if (transferNotes != null && !transferNotes.isEmpty()) {
            reply.append("\n\n处理提示：").append(String.join("；", transferNotes));
        }
        return reply.append("\n\n").append(resourcePageHint(candidates)).toString();
    }

    private String displayResourceChoiceName(ResourceChoice choice, String movieTitle) {
        String name = firstText(choice == null ? null : choice.name(), movieTitle, "资源");
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("magnet:")) {
            name = firstText(movieTitle, "资源");
        }
        return trim(name, 100);
    }

    private String resourceKind(ResourceLink link) {
        if (link.getUrl() != null && link.getUrl().toLowerCase(Locale.ROOT).startsWith("magnet:")) return "MAGNET";
        if ("MAGNET".equalsIgnoreCase(link.getType())) return "MAGNET";
        if ("TORRENT".equalsIgnoreCase(link.getType())) return "TORRENT";
        return "ONLINE".equalsIgnoreCase(link.getType()) ? "ONLINE" : "DISK";
    }

    private String resourceKindLabel(String kind) {
        return switch (kind) {
            case "MAGNET" -> "磁力资源";
            case "TORRENT" -> "种子资源（仅种子/磁力文件，不含视频）";
            case "ONLINE" -> "在线资源";
            default -> "网盘资源";
        };
    }

    private void appendGroupedResources(StringBuilder reply, List<ResourceLink> links, String movieTitle) {
        for (String kind : List.of("DISK", "MAGNET", "TORRENT", "ONLINE")) {
            var group = links.stream().filter(link -> kind.equals(resourceKind(link))).toList();
            if (group.isEmpty()) continue;
            reply.append("\n\n").append(resourceKindLabel(kind)).append("：");
            for (ResourceLink link : group) {
                reply.append("\n- ").append(firstText(link.getName(), movieTitle));
                if ("DISK".equals(kind) || "TORRENT".equals(kind)) {
                    reply.append(" [").append(resourceProviderLabel(link.getProvider())).append("]");
                }
                if (hasText(link.getUrl())) reply.append("\n  ").append(link.getUrl());
                String displayCode = com.gying.movie.utils.ShareCodeUtils.sanitize(link.getCode());
                if (hasText(displayCode)) reply.append("\n  提取码：").append(displayCode);
            }
        }
    }

    private String resourceProviderLabel(String provider) {
        return firstText(
                provider == null ? null : QqResourcePreferenceParser.label(provider.toUpperCase(Locale.ROOT)),
                "网盘");
    }

    private String buildSelectedResourceReply(String movieId, String movieTitle, ResourceLink link) {
        MovieMetadata movie = hasText(movieId) ? movieService.getById(movieId) : null;
        String resolvedTitle = movie != null ? title(movie) : firstText(movieTitle, "未知影片");
        StringBuilder reply = new StringBuilder("片名：").append(resolvedTitle);
        if (movie != null && movie.getYear() != null) {
            reply.append(" (").append(movie.getYear()).append(")");
        }
        if (movie != null) {
            appendLine(reply, "类型", join(movie.getGenres()));
            appendLine(reply, "地区", join(movie.getRegions()));
            appendLine(reply, "评分", rating(movie));
            appendLine(reply, "简介", trim(movie.getSummary(), 180));
        }
        reply.append("\n\n已选择资源：").append(firstText(link.getName(), resolvedTitle));
        String kind = resourceKind(link);
        reply.append("\n资源类型：").append(resourceKindLabel(kind));
        if ("DISK".equals(kind) || "TORRENT".equals(kind)) {
            reply.append("\n网盘：").append(resourceProviderLabel(link.getProvider()));
        }
        if (hasText(link.getUrl())) {
            reply.append("\n").append(link.getUrl());
        }
        String displayCode = com.gying.movie.utils.ShareCodeUtils.sanitize(link.getCode());
        if (hasText(displayCode)) {
            reply.append("\n提取码：").append(displayCode);
        }
        return reply.toString();
    }

    private void addSavedPathNote(QuarkTransferTask task, List<String> transferNotes) {
        if (task != null && hasText(task.getSavedPath()) && hasText(task.getShareUrl())) {
            transferNotes.add("已转存到 " + task.getSavedPath());
        }
    }

    private void addSavedPathNote(XunleiTransferTask task, List<String> transferNotes) {
        if (task != null && hasText(task.getSavedPath()) && hasText(task.getShareUrl())) {
            transferNotes.add("已转存到 " + task.getSavedPath());
        }
    }

    private List<String> buildSearchKeywords(MovieMetadata movie, String fallback) {
        String title = firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getSeriesName(), fallback);
        Set<String> keywords = new LinkedHashSet<>();
        boolean seasonQualified = SeasonSearchUtils.parse(fallback) != null;
        if (seasonQualified) {
            keywords.addAll(SeasonSearchUtils.searchVariants(title, fallback));
        }
        if (movie.getYear() != null) {
            keywords.add(title + " " + movie.getYear());
        }
        if (!seasonQualified) {
            keywords.addAll(SeasonSearchUtils.searchVariants(title, fallback));
        }
        keywords.add(title);
        if (ResourceTitleMatcher.isMovieTarget(movie) && hasText(movie.getTitleEn())
                && !MovieTitleMatcher.normalizedEquals(title, movie.getTitleEn())) {
            if (movie.getYear() != null) keywords.add(movie.getTitleEn().trim() + " " + movie.getYear());
            keywords.add(movie.getTitleEn().trim());
        }
        return List.copyOf(keywords);
    }

    private String extractKeyword(String text) {
        if (!hasText(text)) {
            return null;
        }
        String normalized = text.replace('\u3000', ' ').trim();
        for (String prefix : commandPrefixes()) {
            if (!hasText(prefix)) {
                continue;
            }
            String command = prefix.trim();
            if (normalized.equals(command)) {
                return "";
            }
            if (normalized.startsWith(command)) {
                return normalized.substring(command.length()).trim();
            }
        }
        return null;
    }

    private String extractMessageText(JsonNode message) {
        if (message == null || message.isMissingNode() || message.isNull()) {
            return "";
        }
        if (message.isTextual()) {
            return message.asText("").replaceAll("\\[CQ:[^\\]]+]", " ").trim();
        }
        if (message.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode segment : message) {
                if ("text".equalsIgnoreCase(segment.path("type").asText())) {
                    text.append(segment.path("data").path("text").asText("")).append(' ');
                }
            }
            return text.toString().trim();
        }
        return message.asText("");
    }

    private boolean isGroupMessage(JsonNode event) {
        return "message".equalsIgnoreCase(event.path("post_type").asText())
                && "group".equalsIgnoreCase(event.path("message_type").asText());
    }

    private boolean isBotMentioned(JsonNode event, Long selfId) {
        if (event == null || selfId == null) {
            return false;
        }
        if (event.path("to_me").asBoolean(false)) {
            return true;
        }
        JsonNode message = event.path("message");
        if (message.isArray()) {
            for (JsonNode segment : message) {
                if ("at".equalsIgnoreCase(segment.path("type").asText())
                        && String.valueOf(selfId).equals(segment.path("data").path("qq").asText())) {
                    return true;
                }
            }
        }
        String marker = "[CQ:at,qq=" + selfId + "]";
        return message.isTextual() && message.asText("").contains(marker)
                || event.path("raw_message").asText("").contains(marker);
    }

    private boolean isOwnMessage(Long userId, Long selfId) {
        return userId != null && selfId != null && userId.equals(selfId);
    }

    private boolean isAllowedGroup(Long groupId) {
        List<Long> allowedGroups = allowedGroups();
        return allowedGroups.isEmpty() || allowedGroups.contains(groupId);
    }

    private Long number(JsonNode node) {
        return node != null && node.isNumber() ? node.asLong() : null;
    }

    private void appendLine(StringBuilder builder, String label, String value) {
        if (hasText(value)) {
            builder.append("\n").append(label).append("：").append(value);
        }
    }

    private String rating(MovieMetadata movie) {
        List<String> values = new ArrayList<>();
        if (movie.getDoubanScore() != null) {
            values.add("豆瓣 " + movie.getDoubanScore());
        }
        if (movie.getTmdbVoteAverage() != null) {
            values.add("TMDB " + movie.getTmdbVoteAverage());
        }
        return String.join(" / ", values);
    }

    private String join(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        return trim(String.join(" / ", values), 80);
    }

    private List<String> distinct(List<String> values) {
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (hasText(value) && !result.contains(value)) {
                result.add(value);
            }
        }
        return result;
    }

    private List<Long> allowedGroups() {
        List<Long> result = new ArrayList<>();
        String raw = qqBotProperties.getAllowedGroups();
        if (!hasText(raw)) {
            return result;
        }
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (!value.isEmpty()) {
                try {
                    result.add(Long.parseLong(value));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return result;
    }

    private List<String> commandPrefixes() {
        List<String> result = new ArrayList<>();
        String raw = qqBotProperties.getCommandPrefixes();
        if (!hasText(raw)) {
            return List.of("\u641c\u7d22", "\u641c", "\u627e", "/movie", "/search");
        }
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        result.sort(Comparator.comparingInt(String::length).reversed());
        return result;
    }

    private String title(MovieMetadata movie) {
        return firstText(movie.getTitleCn(), movie.getTitleEn(), movie.getSeriesName(), movie.getId());
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (hasText(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private int safeMaxResults() {
        return Math.min(Math.max(qqBotProperties.getMaxResults(), 1), MAX_REPLY_RESOURCES);
    }

    private int safeMaxResults(int requested) {
        return Math.min(Math.max(requested, 1), MAX_SELECTABLE_RESOURCES);
    }

    private String safeError(String message) {
        return firstText(trim(message, 120), "未知错误");
    }

    private String userFacingTransferError(String message) {
        return userFacingTransferError("UNKNOWN", message);
    }

    private String userFacingTransferError(String provider, String message) {
        if (isInvalidShareError(message)) return "该分享已失效，不可访问";
        return transferFailureDiagnosis.diagnose(provider, message).userMessage();
    }

    private boolean isInvalidShareError(String message) {
        String lower = java.util.Objects.toString(message, "").toLowerCase(Locale.ROOT);
        return lower.contains("好友已取消")
                || lower.contains("分享已取消")
                || lower.contains("分享已失效")
                || lower.contains("分享不存在")
                || lower.contains("分享已过期")
                || lower.contains("share expired")
                || lower.contains("invalid share")
                || (lower.contains("文件不存在") || lower.contains("目录不存在")) && (lower.contains("share") || lower.contains("分享"));
    }

    private void trySend(Long groupId, Long userId, String message) {
        try {
            send(groupId, userId, message);
        } catch (Exception e) {
            log.warn("Failed to send QQ group message to {}", groupId, e);
        }
    }

    private void send(Long groupId, Long userId, String message) {
        if ("qqbot".equalsIgnoreCase(qqBotProperties.getReplyProvider())) {
            String mention = userId == null ? "" : "<@" + userId + "> ";
            qqOfficialBotClient.sendGroupMessage(groupId, mention + trim(message, 1800));
        } else {
            napCatClient.sendGroupMessage(groupId, userId, trim(message, 1800));
        }
    }

    private String defaultHelpReply() {
        String help = firstText(qqBotProperties.getDefaultReply(), QqSearchIntent.HELP);
        return help.contains("转存资料") || !guangya.isEnabled() && help.contains("光鸭") ? QqSearchIntent.HELP : help;
    }

    private String trim(String value, int maxLength) {
        if (!hasText(value)) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record MagnetQuery(String title, Integer year) {
        static MagnetQuery parse(String keyword) {
            Matcher suffix = MAGNET_YEAR_SUFFIX.matcher(keyword);
            if (suffix.matches()) {
                int year = Integer.parseInt(suffix.group(2));
                // A future number can be part of the actual film title, e.g. Blade Runner 2049.
                if (year <= LocalDate.now().getYear() + 2) {
                    return new MagnetQuery(QqSearchIntent.title(suffix.group(1).strip()), year);
                }
            }
            return new MagnetQuery(keyword, null);
        }
    }

    // Page zero awaits a movie choice. Later pages hold just the chosen id, never cached links.
    private record MagnetContext(Instant expiresAt, MagnetQuery query, List<String> movieIds, int page) {}

    private record SuggestedCandidates(Instant expiresAt, List<MovieSearchCandidate> candidates) {
    }

    private record ResourceSearchContext(Instant expiresAt, String movieId, String keyword, Set<String> excluded) {
    }

    private static final class ResourceCandidateChecks {
        private boolean firstSeasonChecked;
        private final Set<String> manualShares = new LinkedHashSet<>();
        private final Set<String> rejectedBaidu = new LinkedHashSet<>();
        private final Set<String> preferredBaidu = new LinkedHashSet<>();
        private final Set<String> previousDirectoryFailures = new LinkedHashSet<>();
        private final Set<String> failedSeasons = new LinkedHashSet<>();
        private final Set<String> checkedSeasons = new LinkedHashSet<>();
        private final Set<String> unverifiedSeasons = new LinkedHashSet<>();
        private final Map<String, MovieCandidateCheck> movies = new LinkedHashMap<>();
        private final Map<String, Boolean> collections = new LinkedHashMap<>();
        private final Map<String, String> confirmedMismatches = new LinkedHashMap<>();
        private final Map<String, String> confirmedUnavailableSources = new LinkedHashMap<>();
        private final Set<String> historyChecked = new LinkedHashSet<>();
    }

    private record MovieCandidateCheck(boolean allowed, String reason) { }

    private record ResourceCandidates(
            Instant expiresAt,
            String movieId,
            String movieTitle,
            List<ResourceChoice> allResources,
            List<ResourceChoice> resources,
            int page,
            String providerFilter,
            Set<String> selectedIdentities) {
    }

    private record ResourceChoice(String name, String provider, String identity, ResourceLink resourceLink, Long discoveryId,
            boolean gyingSource, boolean originalOnly) {
        static ResourceChoice owned(ResourceLink link) {
            return new ResourceChoice(link.getName(), link.getProvider(), link.getUrl(), link, null,
                    "GYING".equalsIgnoreCase(link.getSource()) || "GYING_PUBLISHED".equalsIgnoreCase(link.getSource()), false);
        }

        static ResourceChoice discovery(ResourceDiscoveryResult discovery) {
            return new ResourceChoice(
                    discoveryDisplayName(discovery),
                    discovery.getProvider(),
                    "BAIDU".equalsIgnoreCase(discovery.getProvider()) || "QUARK".equalsIgnoreCase(discovery.getProvider())
                            ? sourceAddress(discovery)
                            : firstTextStatic(discovery.getOriginalUrl(), "discovery:" + discovery.getId()),
                    null,
                    discovery.getId(),
                    "GYING".equalsIgnoreCase(discovery.getSource())
                            || java.util.Objects.toString(discovery.getSourceRef(), "").startsWith("ORIGINAL:GYING:"),
                    ORIGINAL_LINK_SOURCE.equalsIgnoreCase(discovery.getSource()));
        }

        static ResourceChoice originalDiscovery(ResourceDiscoveryResult discovery) {
            ResourceChoice choice = discovery(discovery);
            return new ResourceChoice(choice.name(), choice.provider(), choice.identity(), null, choice.discoveryId(),
                    choice.gyingSource(), true);
        }

        private static String discoveryDisplayName(ResourceDiscoveryResult discovery) {
            String base = firstTextStatic(discovery.getTitle(), "资源");
            String detail = firstTextStatic(
                    discovery.getQuality(),
                    discovery.getVersionNote(),
                    discovery.getFileSize());
            if (detail != null && !base.contains(detail)) {
                return base + " · " + detail;
            }
            return base;
        }

        private static String firstTextStatic(String... values) {
            if (values != null) {
                for (String value : values) {
                    if (value != null && !value.isBlank()) {
                        return value.trim();
                    }
                }
            }
            return null;
        }
    }
}
