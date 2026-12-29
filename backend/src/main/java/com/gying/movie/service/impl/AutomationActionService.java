package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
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
    private final Set<Long> syncing = ConcurrentHashMap.newKeySet();

    public record Choice(String platform, Long targetId, String targetName, String forum, String kind,
            Long resourceId, String provider, Long logId, String reason, String version) {}
    public record Confirmation(String movieId, Choice choice, boolean confirmed, String confirmedForum) {}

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
                .select("id", "target_id", "platform", "resource_link_id", "status", "posted_at", "external_url", "error_message"));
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
        if (!attempts.isEmpty()) {
            var log = attempts.get(0);
            if (AutomationCenterService.uncertainAttempt(log.getErrorMessage())
                    || !platform.equals(log.getPlatform()) || !SocialPublishingService.isRetryable(log.getStatus())
                    || log.getPostedAt() != null || log.getExternalUrl() != null && !log.getExternalUrl().isBlank()) {
                return blocked(target, "CHECK_HISTORY");
            }
            return resources.stream().filter(r -> r.getId().equals(log.getResourceLinkId()))
                    .filter(r -> "RESOURCE_HUB".equals(r.getSource()) || "WEIBO".equals(platform))
                    .map(r -> choice(target, r, log.getId(), "RETRY", null)).findFirst()
                    .orElseGet(() -> blocked(target, "NO_SHARE"));
        }
        if (publisher.hasActiveQueue(target.getId())) return blocked(target, "QUEUE_BUSY");
        var share = resources.stream().filter(r -> "RESOURCE_HUB".equals(r.getSource())).findFirst().orElse(null);
        if (share == null && "WEIBO".equals(platform) && !resources.isEmpty()) share = resources.get(0);
        if (share == null) return blocked(target, "NO_SHARE");
        return choice(target, share, null, "GYING_PUBLISHED".equals(share.getSource()) ? "SEND_OWNED" : "SEND", null);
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
        if (choice.targetId() == null || !Objects.equals(choice.forum(), input.confirmedForum())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirm the selected destination");
        }
        var result = publisher.publishSelected(input, () -> validate(input));
        return Map.of("status", Objects.toString(result.get("status"), "UNKNOWN"));
    }
}
