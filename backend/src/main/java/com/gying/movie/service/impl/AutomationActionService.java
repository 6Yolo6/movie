package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.client.PanSouClient;
import java.time.LocalDateTime;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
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
    private final PanSouClient panSou;
    private final Set<Long> syncing = ConcurrentHashMap.newKeySet();

    public record Choice(String platform, Long targetId, String targetName, String forum, String kind,
            Long resourceId, String provider, Long logId, String reason, String version) {}
    public record Confirmation(String movieId, Choice choice, boolean confirmed, String confirmedForum,
            boolean confirmedNotPosted) {}

    private Choice choice(SocialPublishTarget target, ResourceLink link, Long logId, String kind, String reason) {
        String platform = target == null ? "GYING" : target.getPlatform();
        return new Choice(platform, target == null ? null : target.getId(), target == null ? null : target.getName(),
                "TIEBA".equals(platform) ? target.getTargetRef() : null, kind,
                link == null ? null : link.getId(), link == null ? null : link.getProvider(), logId, reason,
                link == null ? null : link.getUpdatedAt() + "/" + (target == null ? "" : target.getUpdatedAt()));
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
        return host != null && link.getUrl() != null
                && link.getUrl().matches("https://" + java.util.regex.Pattern.quote(host) + "/s/[a-zA-Z0-9_-]+([?][^\\s#]*)?")
                && (!"GYING_PUBLISHED".equals(link.getSource()) || link.getSourceRef() != null && !link.getSourceRef().isBlank());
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
                .select("id", "provider", "source", "source_ref", "url", "updated_at")
                .eq("movie_id", movieId).eq("type", "DISK").eq("status", "ACTIVE").eq("link_status", "NORMAL")
                .in("source", "RESOURCE_HUB", "GYING_PUBLISHED").eq("auto_collected", true)
                .eq("audit_status", 1).isNull("deleted_at").isNotNull("validated_at")
                .apply("COALESCE(report_count, 0) = 0 AND COALESCE(last_check_error, '') = ''")
                .orderByDesc("updated_at", "id").last("LIMIT 100"))
                .stream().filter(AutomationActionService::allowedShare).toList();
        List<Choice> result = new ArrayList<>();
        result.add(gyingChoice(movieId, resources));
        var destinations = targets.list(new QueryWrapper<SocialPublishTarget>()
                .in("platform", "WEIBO", "TIEBA", "QQ_CHANNEL").orderByAsc("id"));
        var history = logs.list(new QueryWrapper<SocialPostLog>().eq("movie_id", movieId)
                .select("id", "target_id", "platform", "resource_link_id", "status", "posted_at", "external_url", "error_message", "updated_at"));
        for (var target : destinations) {
            var attempts = history.stream().filter(row -> target.getId().equals(row.getTargetId())).toList();
            result.add(socialChoice(movieId, target, attempts, resources));
        }
        return result;
    }

    private Choice gyingChoice(String movieId, List<ResourceLink> resources) {
        if (resources.isEmpty()) return blocked(null, "NO_SHARE");
        var link = resources.stream().filter(r -> config.isDriveGyingPublishEnabled(r.getProvider()))
                .findFirst().orElse(null);
        if (link == null) return blocked(null, "SYNC_DISABLED");
        if (identities.count(new QueryWrapper<MovieSourceIdentity>().eq("movie_id", movieId)
                .eq("source", "GYING").in("match_status", "AUTO", "CONFIRMED")) != 1) {
            return blocked(null, "CHECK_MAPPING");
        }
        return choice(null, link, null, "SYNC", null);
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
            if (tieba && "TIEBA".equals(log.getPlatform()) && log.getResourceLinkId() != null
                    && log.getPostedAt() == null && log.getExternalUrl() == null
                    && ("UNKNOWN".equals(log.getStatus()) || SocialPublishingService.isRetryable(log.getStatus()))
                    && resources.stream().noneMatch(r -> r.getId().equals(log.getResourceLinkId()))) {
                var link = links.getById(log.getResourceLinkId());
                if (canRecheck(link, movieId)) return choice(target, link, log.getId(), "CHECK_TIEBA_LINK", null);
            }
            if (tieba && "TIEBA".equals(log.getPlatform()) && "UNKNOWN".equals(log.getStatus())
                    && log.getExternalUrl() == null && log.getPostedAt() == null && log.getUpdatedAt() != null
                    && !Objects.toString(log.getErrorMessage(), "").toUpperCase(Locale.ROOT).contains("CLEANUP")) {
                var link = resources.stream().filter(r -> r.getId().equals(log.getResourceLinkId())).findFirst().orElse(null);
                if (link == null) return blocked(target, "NO_SHARE");
                var review = choice(target, link, log.getId(), "REVIEW_TIEBA", null);
                return new Choice(platform, review.targetId(), review.targetName(), review.forum(), review.kind(),
                        review.resourceId(), review.provider(), log.getId(), null, review.version() + "/" + log.getUpdatedAt());
            }
            if (AutomationCenterService.uncertainAttempt(log.getErrorMessage())
                    || !platform.equals(log.getPlatform()) || !SocialPublishingService.isRetryable(log.getStatus())
                    || log.getPostedAt() != null || log.getExternalUrl() != null && !log.getExternalUrl().isBlank()) {
                return blocked(target, "CHECK_HISTORY");
            }
            return resources.stream().filter(r -> r.getId().equals(log.getResourceLinkId()))
                    .filter(r -> "RESOURCE_HUB".equals(r.getSource()) || supportsOwned)
                    .map(r -> choice(target, r, log.getId(), "RETRY", null)).findFirst()
                    .orElseGet(() -> blocked(target, "NO_SHARE"));
        }
        if (publisher.hasActiveQueue(target.getId())) return blocked(target, "QUEUE_BUSY");
        var share = resources.stream().filter(r -> "RESOURCE_HUB".equals(r.getSource())).findFirst().orElse(null);
        if (share == null && supportsOwned && !resources.isEmpty()) share = resources.get(0);
        if (share == null) return blocked(target, "NO_SHARE");
        // SEND_OWNED is the separate Weibo preview path. Tieba uses the exact selected share and forum.
        return choice(target, share, null, !tieba && "GYING_PUBLISHED".equals(share.getSource()) ? "SEND_OWNED" : "SEND", null);
    }

    private static boolean canRecheck(ResourceLink link, String movieId) {
        return link != null && movieId.equals(link.getMovieId()) && "DISK".equals(link.getType())
                && ("RESOURCE_HUB".equals(link.getSource()) || "GYING_PUBLISHED".equals(link.getSource()))
                && "ACTIVE".equals(link.getStatus()) && "NORMAL".equals(link.getLinkStatus())
                && Integer.valueOf(1).equals(link.getAuditStatus()) && Boolean.TRUE.equals(link.getAutoCollected())
                && link.getDeletedAt() == null && link.getValidatedAt() != null && link.getUpdatedAt() != null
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
        var result = panSou.checkLinksByProvider(Map.of(url, link.getProvider())).get(url);
        if (result == null || !result.checked() || !result.valid() || !url.equals(result.link())) {
            return Map.of("status", "CHECK_FAILED");
        }
        var now = LocalDateTime.now();
        boolean saved = links.update(new UpdateWrapper<ResourceLink>()
                .eq("id", link.getId()).eq("movie_id", input.movieId()).eq("provider", link.getProvider())
                .apply("BINARY url = BINARY {0}", url).eq("updated_at", link.getUpdatedAt())
                .eq("last_check_error", link.getLastCheckError()).eq("status", "ACTIVE").eq("link_status", "NORMAL")
                .eq("audit_status", 1).eq("auto_collected", true).isNull("deleted_at").apply("COALESCE(report_count, 0) = 0")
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
        if ("CHECK_TIEBA_LINK".equals(choice.kind())) return recheck(input);
        if ("GYING".equals(choice.platform())) {
            if (!syncing.add(choice.resourceId())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            try {
                var link = links.getById(choice.resourceId());
                validate(input);
                if (link == null || !input.movieId().equals(link.getMovieId()) ||
                        !(link.getUpdatedAt() + "/").equals(choice.version()) || !allowedShare(link)
                        || !gying.publishResourceToGying(link)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Unable to confirm GYING synchronization");
                }
                return Map.of("status", "SYNCED");
            } finally {
                syncing.remove(choice.resourceId());
            }
        }
        if (choice.targetId() == null || !Objects.equals(choice.forum(), input.confirmedForum())
                || "REVIEW_TIEBA".equals(choice.kind()) != input.confirmedNotPosted()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirm the selected destination");
        }
        var result = publisher.publishSelected(input, () -> validate(input));
        return Map.of("status", Objects.toString(result.get("status"), "UNKNOWN"));
    }
}
