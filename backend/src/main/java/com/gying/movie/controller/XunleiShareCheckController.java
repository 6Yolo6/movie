package com.gying.movie.controller;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.dto.ApiResponse;
import com.gying.movie.dto.ShareCheck;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.SocialPublishingService;
import com.gying.movie.utils.InternalAuthHelper;
import com.gying.movie.utils.ResourceHubHashUtils;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
public class XunleiShareCheckController {
    private final InternalAuthHelper auth;
    private final IResourceLinkService links;
    private final XunleiClient client;

    // The transfer client has longer network timeouts. Do not queue checks behind stalled provider calls.
    private final ThreadPoolExecutor checks = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(task, "xunlei-share-check");
                thread.setDaemon(true);
                return thread;
            });

    @PreDestroy
    void stop() {
        checks.shutdownNow();
    }

    @PostMapping("/api/internal/resource-hub/resources/{id}/check-xunlei")
    public ApiResponse<ShareCheck> check(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @PathVariable Long id, HttpServletRequest request) {
        auth.requireSocialPublisher(token);
        if (id == null || id <= 0 || request.getQueryString() != null || request.getContentLengthLong() > 0
                || request.getHeader("Transfer-Encoding") != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only a resource ID is accepted");
        }
        ResourceLink selected = load(id);
        ShareStatus status = probe(selected);
        ResourceLink current = load(id);
        if (!selected.getMovieId().equals(current.getMovieId()) || !selected.getUrl().equals(current.getUrl())
                || !Objects.equals(selected.getCode(), current.getCode())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Share changed during check");
        }
        return ApiResponse.ok(new ShareCheck(id, selected.getMovieId(), "XUNLEI",
                ResourceHubHashUtils.sha256(selected.getUrl()), status));
    }

    private ResourceLink load(Long id) {
        var resource = links.getOne(new QueryWrapper<ResourceLink>()
                .select("id", "movie_id", "provider", "url", "code")
                .eq("id", id).eq("provider", "XUNLEI").exists(SocialPublishingService.RECHECKABLE_LINK));
        if (resource == null || !id.equals(resource.getId()) || !"XUNLEI".equals(resource.getProvider())
                || resource.getMovieId() == null || resource.getMovieId().isBlank()
                || !XunleiClient.isPublicationShareUrl(resource.getUrl())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Share unavailable");
        }
        return resource;
    }

    private ShareStatus probe(ResourceLink selected) {
        Future<ShareStatus> pending;
        try {
            pending = checks.submit(() -> client.checkPublicationShare(selected.getUrl(), selected.getCode()));
        } catch (RejectedExecutionException busy) {
            return ShareStatus.INDETERMINATE;
        }
        try {
            return pending.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unavailable) {
            // A failure to verify is not evidence that a share was removed.
        }
        pending.cancel(true);
        return ShareStatus.INDETERMINATE;
    }
}
