package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.LocalDateTime;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import java.util.*;
import com.gying.movie.utils.BoundedTtlCache;
import java.time.Duration;
import java.util.concurrent.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Offer only operations for a specific permanent share and destination. Never dispatch a queue head. */
@Service
@RequiredArgsConstructor
public class AutomationActionService {
    private final IMovieMetadataService movies;
    private final IResourceLinkService links;
    private final ISocialPublishTargetService targets;
    private final ISocialPostLogService logs;
    private final IQqChannelPostLogService channels;
    private final IMovieSourceIdentityService identities;
    private final ResourceHubProperties config;
    private final GyingSourceWorkflowService gying;
    private final SocialPublishingService publisher;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    // Never queue confirmed writes behind earlier work. Only the current process
    // can report progress, and a lost job is never resubmitted on restart.
    private final Map<String, String> syncing = new ConcurrentHashMap<>();
    private final BoundedTtlCache<String, String> syncResults = new BoundedTtlCache<>(Duration.ofMinutes(15), 256);
    private final ThreadPoolExecutor syncWorkers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                var thread = new Thread(runnable, "gying-film-sync");
                thread.setDaemon(true);
                return thread;
            });

    @jakarta.annotation.PreDestroy
    void stopSyncs() {
        syncWorkers.shutdown();
        try {
            syncWorkers.awaitTermination(20, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public String activeSync(String movieId) {
        return syncing.get(movieId);
    }

    public String syncStatus(String jobId) {
        if (syncing.containsValue(jobId)) return "SYNCING";
        return Objects.toString(syncResults.get(jobId), "UNKNOWN");
    }

    public record Choice(String platform, Long targetId, String targetName, String forum, String kind,
            Long resourceId, String provider, Long logId, String reason, String version,
            SocialPublishingService.QueueItem queue, String shareReason) {
        private Choice withQueue(SocialPublishingService.QueueItem item, String missingShare) {
            return new Choice(platform, targetId, targetName, forum, kind, resourceId, provider, logId, reason,
                    version, item, missingShare);
        }
    }
    public record Confirmation(String movieId, Choice choice, boolean confirmed, String confirmedForum,
            boolean confirmedNotPosted, boolean confirmedManualSync) {}

    private Choice choice(SocialPublishTarget target, ResourceLink link, Long logId, String kind, String reason) {
        String platform = target == null ? "GYING" : target.getPlatform();
        return new Choice(platform, target == null ? null : target.getId(), target == null ? null : target.getName(),
                "TIEBA".equals(platform) ? target.getTargetRef() : null, kind,
                link == null ? null : link.getId(), link == null ? null : link.getProvider(), logId, reason,
                link == null ? null : link.getUpdatedAt() + "/" + (target == null ? "" : target.getUpdatedAt())
                        + "/" + ResourceHubHashUtils.sha256(link.getSource() + "\n" + link.getUrl() + "\n" + link.getCode()), null, null);
    }

    private Choice blocked(SocialPublishTarget target, String reason) {
        return choice(target, null, null, "BLOCKED", reason);
    }

    private static boolean allowedShare(ResourceLink link) {
        String host = switch (Objects.toString(link.getProvider(), "")) {
            case "QUARK" -> "pan.quark.cn";
            case "BAIDU" -> "pan.baidu.com";
            case "XUNLEI" -> "pan.xunlei.com";
            default -> null;
        };
        boolean manual = "ADMIN_MANUAL".equals(link.getSource());
        String suffix = manual ? "(#[^\\s#]*)?" : "";
        if (host == null || link.getUrl() == null || !link.getUrl().matches("https://"
                + java.util.regex.Pattern.quote(host) + "/s/[a-zA-Z0-9_-]+([?][^\\s#]*)?" + suffix)) return false;
        return manual || "RESOURCE_HUB".equals(link.getSource())
                || "GYING_PUBLISHED".equals(link.getSource()) && link.getSourceRef() != null && !link.getSourceRef().isBlank();
    }

    public record TiebaFollowUp(Long logId, String movieId, String title, String status) {}

    public List<TiebaFollowUp> tiebaFollowUp() {
        return logs.list(new QueryWrapper<SocialPostLog>().select("id", "movie_id", "title", "status")
                .eq("platform", "TIEBA").in("status", "UNKNOWN", "PREPARE_FAILED", "PENDING")
                .isNotNull("movie_id").orderByDesc("updated_at", "id").last("LIMIT 5"))
                .stream().map(row -> new TiebaFollowUp(row.getId(), row.getMovieId(), row.getTitle(), row.getStatus())).toList();
    }

    public List<Choice> options(String movieId) {
        var resources = links.list(new QueryWrapper<ResourceLink>()
                .select("id", "movie_id", "name", "version_note", "provider", "source", "source_ref", "url", "code", "updated_at")
                .eq("movie_id", movieId).exists(SocialPublishingService.SELECTABLE_LINK)
                .orderByDesc("updated_at", "id").last("LIMIT 100"))
                .stream().filter(link -> movieId.equals(link.getMovieId()) && allowedShare(link)).toList();
        List<Choice> result = new ArrayList<>();
        result.add(resources.isEmpty() ? blocked(null, "NO_SHARE") : gyingChoice(movieId, resources));
        var destinations = targets.list(new QueryWrapper<SocialPublishTarget>()
                .in("platform", "WEIBO", "TIEBA", "QQ_CHANNEL").orderByAsc("id"));
        var history = logs.list(new QueryWrapper<SocialPostLog>().eq("movie_id", movieId)
                .select("id", "movie_id", "title", "target_id", "platform", "resource_link_id", "status",
                        "posted_at", "external_url", "error_message", "updated_at"));
        for (var target : destinations) {
            var attempts = history.stream().filter(row -> target.getId().equals(row.getTargetId())).toList();
            result.add(socialChoice(movieId, target, attempts, resources));
        }
        return result;
    }

    private Choice gyingChoice(String movieId, List<ResourceLink> resources) {
        var link = resources.stream().filter(r -> config.isDriveGyingPublishEnabled(r.getProvider()))
                .findFirst().orElse(resources.get(0));
        if (GyingPublicationScope.shared(links, link)) return blocked(null, "SHARED_RESOURCE");
        var mapped = identities.list(new QueryWrapper<MovieSourceIdentity>().select("source_type", "external_id")
                .eq("movie_id", movieId).eq("source", "GYING").in("match_status", "AUTO", "CONFIRMED").last("LIMIT 2"));
        if (mapped.size() != 1 || mapped.get(0).getSourceType() == null || mapped.get(0).getSourceType().isBlank()
                || mapped.get(0).getExternalId() == null || mapped.get(0).getExternalId().isBlank()) {
            return blocked(null, "CHECK_MAPPING");
        }
        String kind = config.isDriveGyingPublishEnabled(link.getProvider()) ? "SYNC" : "SYNC_ONCE";
        return new Choice("GYING", null, null, null, kind, link.getId(), link.getProvider(), null, null,
                GyingSourceWorkflowService.confirmationVersion(link, mapped.get(0)), null, null);
    }

    // A verified external write need not change the original RESOURCE_HUB link's source.
    public Map<String, Object> latestGyingReceipt(String movieId) {
        var receipts = jdbc.queryForList("""
                SELECT resource_link_id AS resourceId, provider, created_at AS verifiedAt
                FROM resource_operation_log
                WHERE movie_id = ? AND BINARY movie_id = BINARY ? AND status = 'SUCCESS'
                  AND operation_type IN ('GYING_PUBLISH', 'GYING_SYNC') AND resource_link_id IS NOT NULL
                ORDER BY created_at DESC, id DESC LIMIT 1
                """, movieId, movieId);
        return receipts.isEmpty() ? Map.of() : receipts.get(0);
    }

    private Choice socialChoice(String movieId, SocialPublishTarget target, List<SocialPostLog> attempts,
            List<ResourceLink> resources) {
        String platform = target.getPlatform();
        if (!Boolean.TRUE.equals(target.getEnabled())) return blocked(target, "TARGET_OFF");
        if (attempts.stream().anyMatch(log -> "POSTED".equals(log.getStatus()))) return blocked(target, "ALREADY_SENT");
        if (attempts.size() > 1) return blocked(target, "CHECK_HISTORY");
        if ("QQ_CHANNEL".equals(platform) && (!publisher.legacyQqPaused() ||
                channels.count(new QueryWrapper<QqChannelPostLog>().eq("movie_id", movieId)) > 0)) {
            return blocked(target, "CHECK_LEGACY");
        }
        boolean tieba = "TIEBA".equals(platform);
        boolean supportsOwned = tieba || "WEIBO".equals(platform);
        if (!attempts.isEmpty()) {
            var log = attempts.get(0);
            var queue = tieba ? SocialPublishingService.queueItem(log, target) : null;
            if (queue != null && queue.resolution() != null && movieId.equals(queue.movieId())) {
                return choice(target, null, log.getId(), "BLOCKED", queue.resolution()).withQueue(queue, null);
            }
            var selected = resources.stream().filter(r -> r.getId().equals(log.getResourceLinkId())).findFirst().orElse(null);
            // An earlier automatic job cannot authorize a newly manual share on retry.
            if (selected != null && "ADMIN_MANUAL".equals(selected.getSource())
                    && (SocialPublishingService.isDaily(log)
                        || "WEIBO".equals(platform) && !SocialPublishingService.isOwnedManual(log))) {
                return blocked(target, "CHECK_HISTORY").withQueue(queue, null);
            }
            if (tieba && "TIEBA".equals(log.getPlatform()) && log.getResourceLinkId() != null
                    && log.getPostedAt() == null && log.getExternalUrl() == null
                    && ("UNKNOWN".equals(log.getStatus()) || SocialPublishingService.isRetryable(log.getStatus()))
                    && selected == null) {
                var link = links.getById(log.getResourceLinkId());
                if (canRecheck(link, movieId)) {
                    return choice(target, link, log.getId(), "CHECK_TIEBA_LINK", null).withQueue(queue, null);
                }
            }
            if (tieba && "TIEBA".equals(log.getPlatform()) && "UNKNOWN".equals(log.getStatus())
                    && log.getExternalUrl() == null && log.getPostedAt() == null && log.getUpdatedAt() != null
                    && !Objects.toString(log.getErrorMessage(), "").toUpperCase(Locale.ROOT).contains("CLEANUP")) {
                if (selected == null) return blocked(target, "NO_SHARE").withQueue(queue, null);
                var review = choice(target, selected, log.getId(), "REVIEW_TIEBA", null);
                return new Choice(platform, review.targetId(), review.targetName(), review.forum(), review.kind(),
                        review.resourceId(), review.provider(), log.getId(), null, review.version() + "/" + log.getUpdatedAt(),
                        queue, null);
            }
            if ((queue != null && queue.needsReview()) || AutomationCenterService.uncertainAttempt(log.getErrorMessage())
                    || !platform.equals(log.getPlatform()) || !SocialPublishingService.isRetryable(log.getStatus())
                    || log.getPostedAt() != null || log.getExternalUrl() != null && !log.getExternalUrl().isBlank()) {
                return blocked(target, "CHECK_HISTORY").withQueue(queue, null);
            }
            if (selected == null || !supportsOwned && !"RESOURCE_HUB".equals(selected.getSource())) {
                return blocked(target, "NO_SHARE").withQueue(queue, null);
            }
            return choice(target, selected, log.getId(), "RETRY", null).withQueue(queue, null);
        }
        var share = resources.stream().filter(r -> "RESOURCE_HUB".equals(r.getSource())
                || supportsOwned && "ADMIN_MANUAL".equals(r.getSource())).findFirst().orElse(null);
        if (share == null && supportsOwned && !resources.isEmpty()) share = resources.get(0);
        var active = publisher.activeQueue(target);
        if (active != null) return blocked(target, "QUEUE_BUSY").withQueue(active, share == null ? "NO_SHARE" : null);
        if (share == null) return blocked(target, "NO_SHARE");
        // SEND_OWNED is the separate Weibo preview path. Tieba uses the exact selected share and forum.
        boolean ownedWeibo = "WEIBO".equals(platform) && !"RESOURCE_HUB".equals(share.getSource());
        return choice(target, share, null, ownedWeibo ? "SEND_OWNED" : "SEND", null);
    }

    private static boolean canRecheck(ResourceLink link, String movieId) {
        return link != null && movieId.equals(link.getMovieId()) && "DISK".equals(link.getType())
                && ("ADMIN_MANUAL".equals(link.getSource())
                        || Boolean.TRUE.equals(link.getAutoCollected()) && link.getValidatedAt() != null)
                && "ACTIVE".equals(link.getStatus()) && "NORMAL".equals(link.getLinkStatus())
                && Integer.valueOf(1).equals(link.getAuditStatus())
                && link.getDeletedAt() == null && link.getUpdatedAt() != null
                && (link.getReportCount() == null || link.getReportCount() == 0)
                && link.getLastCheckError() != null && !link.getLastCheckError().isBlank() && allowedShare(link);
    }

    // An old check error can coexist with NORMAL. Refresh just this provider and URL.
    // No posting, queue transition, re-sharing or synchronization is allowed here.
    private Map<String, Object> recheck(Confirmation input) {
        var link = links.getById(input.choice().resourceId());
        validate(input);
        if (!canRecheck(link, input.movieId()) || !input.choice().version().startsWith(link.getUpdatedAt() + "/")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Refresh the resource first");
        }
        String url = link.getUrl();
        var status = publisher.checkShare(link.getId(), input.movieId(), link.getProvider(), ResourceHubHashUtils.sha256(url));
        if (status != ShareStatus.AVAILABLE) {
            return Map.of("status", "CHECK_FAILED");
        }
        var now = LocalDateTime.now();
        boolean saved = links.update(new UpdateWrapper<ResourceLink>()
                .eq("id", link.getId()).eq("movie_id", input.movieId()).eq("provider", link.getProvider())
                .apply("BINARY url = BINARY {0}", url).eq("updated_at", link.getUpdatedAt())
                .eq("source", link.getSource()).eq("type", "DISK")
                .apply("BINARY code <=> BINARY {0}", link.getCode())
                .apply("BINARY last_check_error = BINARY {0}", link.getLastCheckError())
                .eq("status", "ACTIVE").eq("link_status", "NORMAL").eq("audit_status", 1)
                .eq(!"ADMIN_MANUAL".equals(link.getSource()), "auto_collected", true)
                .isNull("deleted_at").apply("COALESCE(report_count, 0) = 0")
                .set("last_check_error", null).set("validated_at", now).set("updated_at", now));
        return Map.of("status", saved ? "CHECKED" : "CHECK_FAILED");
    }

    private MovieMetadata validate(Confirmation input) {
        var movie = movies.getOne(new QueryWrapper<MovieMetadata>().select("id", "title_cn", "title_en")
                .eq("id", input.movieId()).isNull("deleted_at").eq("status", "ACTIVE"));
        if (movie == null || !movie.getId().equals(input.movieId()) || !options(movie.getId()).contains(input.choice())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Refresh the movie and confirm the current destination");
        }
        return movie;
    }

    public Map<String, Object> execute(Confirmation input) {
        if (input == null || !input.confirmed() || input.choice() == null || input.movieId() == null
                || input.movieId().isBlank() || input.choice().resourceId() == null || input.choice().reason() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A specific publication must be confirmed");
        }
        var choice = input.choice();
        boolean once = "SYNC_ONCE".equals(choice.kind()) && "GYING".equals(choice.platform());
        if (once != input.confirmedManualSync() || input.confirmedNotPosted() != "REVIEW_TIEBA".equals(choice.kind())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirm only the selected operation");
        }
        if ("CHECK_TIEBA_LINK".equals(choice.kind())) return recheck(input);
        if ("GYING".equals(choice.platform())) {
            validate(input);
            String jobId = UUID.randomUUID().toString();
            if (syncing.putIfAbsent(input.movieId(), jobId) != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Film synchronization already running");
            }
            try {
                syncWorkers.execute(() -> runSync(input, once, jobId));
            } catch (RejectedExecutionException busy) {
                syncing.remove(input.movieId(), jobId);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Synchronization workers busy");
            }
            return Map.of("status", "SYNCING", "jobId", jobId);
        }
        if (choice.targetId() == null || !Objects.equals(choice.forum(), input.confirmedForum())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirm the selected destination");
        }
        var result = publisher.publishSelected(input, () -> validate(input));
        return Map.of("status", Objects.toString(result.get("status"), "UNKNOWN"));
    }

    private void runSync(Confirmation input, boolean once, String jobId) {
        String result = "UNCONFIRMED";
        try {
            var choice = input.choice();
            var link = links.getById(choice.resourceId());
            validate(input);
            if (link != null && input.movieId().equals(link.getMovieId())
                    && Objects.equals(link.getProvider(), choice.provider()) && allowedShare(link)
                    && gying.syncSelectedResource(link, choice.version(), once)) {
                result = "SYNCED";
            }
        } catch (GyingSourceWorkflowService.SharedPublicationException shared) {
            result = "SHARED_RESOURCE";
        } catch (RuntimeException error) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("GYING sync unconfirmed for resource {} ({})",
                    input.choice().resourceId(), error.getClass().getSimpleName());
        } finally {
            syncResults.put(jobId, result);
            syncing.remove(input.movieId(), jobId);
        }
    }
}
