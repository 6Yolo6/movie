package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.service.IBaiduTransferTaskService;
import org.springframework.beans.factory.annotation.Autowired;
import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubPublishService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.BaiduTemporaryScope;
import com.gying.movie.utils.ResourceNamingUtils;
import com.gying.movie.utils.ResourceTitleMatcher;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ResourceHubPublishServiceImpl implements IResourceHubPublishService {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final Set<String> ALLOWED_TYPES = Set.of("DISK", "MAGNET", "TORRENT", "ONLINE");

    private final ResourceHubProperties resourceHubProperties;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IResourceLinkService resourceLinkService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IQuarkShareService quarkShareService;
    private final IMovieMetadataService movieService;
    @Autowired(required = false)
    private BaiduWebClient baiduWebClient;
    @Autowired(required = false)
    private IBaiduTransferTaskService baiduTransferTaskService;

    public ResourceHubPublishServiceImpl(
            ResourceHubProperties resourceHubProperties,
            IResourceDiscoveryResultService discoveryResultService,
            IResourceLinkService resourceLinkService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IQuarkShareService quarkShareService,
            IMovieMetadataService movieService) {
        this.resourceHubProperties = resourceHubProperties;
        this.discoveryResultService = discoveryResultService;
        this.resourceLinkService = resourceLinkService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.quarkShareService = quarkShareService;
        this.movieService = movieService;
    }

    @Override
    public ResourceHubPublishResult publishDiscovery(Long discoveryResultId) {
        return publishDiscovery(discoveryResultId, null);
    }

    @Override
    public ResourceHubPublishResult publishDiscovery(Long discoveryResultId, ResourceDiscoveryResult expectedSelection) {
        ensureEnabled();
        ResourceDiscoveryResult discovery = discoveryResultService.getById(discoveryResultId);
        if (discovery == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Discovery result not found");
        }
        if (expectedSelection == null && ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(discovery.getSource())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在本片手工链接中选择并确认要转存的版本");
        }
        if (expectedSelection != null && (!expectedSelection.equals(discovery)
                || !Objects.equals(discoveryResultId, discovery.getId()) || !"DISCOVERED".equals(discovery.getStatus())
                || discovery.getResourceLinkId() != null || !hasText(discovery.getShareUrl()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "候选或自有分享已变化，请刷新后核对");
        }
        ResourceHubPublishResult result = new ResourceHubPublishResult();
        result.setDiscoveryResultId(discoveryResultId);
        publishOne(discovery, result, expectedSelection != null);
        return result;
    }

    @Override
    public ResourceHubPublishResult publishPending(int limit) {
        ensureEnabled();
        int safeLimit = Math.min(Math.max(limit <= 0 ? DEFAULT_LIMIT : limit, 1), MAX_LIMIT);
        List<ResourceDiscoveryResult> discoveries = discoveryResultService.list(
                ResourceDiscoveryServiceImpl.automaticDiscoveries()
                        .isNotNull("share_url")
                        .orderByDesc("confidence")
                        .orderByAsc("updated_at")
                        .last("LIMIT " + safeLimit));
        ResourceHubPublishResult result = new ResourceHubPublishResult();
        for (ResourceDiscoveryResult discovery : discoveries) {
            publishOne(discovery, result, false);
        }
        return result;
    }

    private void publishOne(ResourceDiscoveryResult discovery, ResourceHubPublishResult result, boolean selectedOnly) {
        if (ResourceDiscoveryServiceImpl.isOriginalLinkSource(discovery.getSource())) {
            result.setFailed(result.getFailed() + 1);
            addError(result, "discovery " + discovery.getId() + ": QQ_ORIGINAL_LINK_DISCOVERY_NOT_PUBLISHABLE");
            return;
        }
        if (BaiduTemporaryScope.isTemporaryDiscovery(discovery)) {
            result.setFailed(result.getFailed() + 1);
            addError(result, "discovery " + discovery.getId() + ": BAIDU_TEMPORARY_DISCOVERY_NOT_PUBLISHABLE");
            return;
        }
        try {
            boolean shareRecovery = "FAILED".equalsIgnoreCase(discovery.getStatus())
                    && isQuarkDiscovery(discovery);
            if (!"DISCOVERED".equalsIgnoreCase(discovery.getStatus())
                    && discovery.getResourceLinkId() == null
                    && !shareRecovery) {
                throw new IllegalStateException("Discovery result is not publishable: " + discovery.getStatus());
            }

            MovieMetadata movie = movieService.getById(discovery.getMovieId());
            if (movie == null) {
                throw new IllegalStateException("Movie not found: " + discovery.getMovieId());
            }
            if (!ResourceTitleMatcher.isRelevant(movie, discovery.getTitle(), null)) {
                discovery.setStatus("IGNORED");
                discovery.setFailureReason("Resource title does not match movie title");
                discovery.setUpdatedAt(LocalDateTime.now());
                discoveryResultService.updateById(discovery);
                result.setSkipped(result.getSkipped() + 1);
                return;
            }

            if (!ensurePublishableShare(discovery, result)) {
                return;
            }

            String url = firstText(discovery.getShareUrl(), discovery.getOriginalUrl());
            if (!hasText(url)) {
                throw new IllegalStateException("Discovery result has no publishable URL");
            }
            String urlHash = firstText(discovery.getShareUrlHash(), discovery.getOriginalUrlHash());
            if (!hasText(urlHash)) {
                urlHash = ResourceHubHashUtils.sha256(url);
            }
            String type = normalizeType(discovery.getResourceType());
            String provider = normalizeProvider(type, discovery.getProvider());
            validateUrl(type, url, provider);
            ResourceLink existing = findExistingResource(discovery.getMovieId(), url, urlHash, discovery.getOriginalUrl(), selectedOnly);
            if (selectedOnly && existing != null && (!"RESOURCE_HUB".equals(existing.getSource())
                    || !"DISK".equals(existing.getType()) || !provider.equals(existing.getProvider())
                    || existing.getDeletedAt() != null || (existing.getReportCount() != null && existing.getReportCount() > 0)
                    || !discovery.getMovieId().equals(existing.getMovieId())
                    || !discovery.getOriginalUrl().equals(existing.getSourceUrl()))) {
                throw new IllegalStateException("自有分享已关联其他来源，请在资源列表核对");
            }
            LocalDateTime now = LocalDateTime.now();
            if (discovery.getResourceLinkId() != null) {
                ResourceLink linked = resourceLinkService.getById(discovery.getResourceLinkId());
                if (isTemporaryResource(linked)) {
                    throw new IllegalStateException("BAIDU_TEMPORARY_RESOURCE_NOT_PUBLISHABLE");
                }
                if (linked != null) {
                    updateResourceLink(linked, discovery, movie, type, provider, url, urlHash, now);
                    discovery.setStatus("SAVED");
                    discovery.setFailureReason(null);
                    discovery.setUpdatedAt(now);
                    saveSuccessfulDiscovery(discovery);
                    if ("DISK".equals(type)) markResourceAvailable(movie, now);
                    result.setUpdated(result.getUpdated() + 1);
                    result.getResourceIds().add(linked.getId());
                    return;
                }
            }
            if (existing != null) {
                updateResourceLink(existing, discovery, movie, type, provider, url, urlHash, now);
                discovery.setStatus("SAVED");
                discovery.setResourceLinkId(existing.getId());
                discovery.setFailureReason(null);
                discovery.setUpdatedAt(now);
                saveSuccessfulDiscovery(discovery);
                if ("DISK".equals(type)) markResourceAvailable(movie, now);
                result.setUpdated(result.getUpdated() + 1);
                result.getResourceIds().add(existing.getId());
                return;
            }

            ResourceLink link = new ResourceLink();
            link.setMovieId(discovery.getMovieId());
            link.setName(trim(resourceTitle(movie, discovery), 255));
            link.setType(type);
            link.setProvider(provider);
            link.setUrl(url);
            link.setUrlHash(urlHash);
            link.setCode(publishedCode(discovery, type));
            link.setUploaderId(null);
            link.setAuditStatus(resourceHubProperties.isAutoApprove() ? 1 : 0);
            link.setStatus("ACTIVE");
            link.setLinkStatus("NORMAL");
            link.setReportCount(0);
            link.setSource("RESOURCE_HUB");
            link.setSourceRef(publishedReference(discovery));
            link.setSourceUrl(firstText(discovery.getOriginalUrl(), url));
            link.setAutoCollected(true);
            link.setValidatedAt(now);
            link.setLastCheckError(null);
            link.setQuality(trim(discovery.getQuality(), 50));
            link.setSubtitle(trim(discovery.getSubtitle(), 50));
            link.setFileSize(trim(discovery.getFileSize(), 50));
            link.setVersionNote(trim(discovery.getVersionNote(), 255));
            link.setRejectReason(null);
            link.setCreatedAt(now);
            link.setUpdatedAt(now);
            link.setDeletedAt(null);
            resourceLinkService.save(link);

            discovery.setStatus("SAVED");
            discovery.setResourceLinkId(link.getId());
            discovery.setFailureReason(null);
            discovery.setUpdatedAt(now);
            saveSuccessfulDiscovery(discovery);
            if ("DISK".equals(type)) markResourceAvailable(movie, now);
            result.setPublished(result.getPublished() + 1);
            result.getResourceIds().add(link.getId());
        } catch (Exception e) {
            discovery.setFailureReason(trim(e.getMessage(), 1000));
            discovery.setUpdatedAt(LocalDateTime.now());
            discoveryResultService.updateById(discovery);
            result.setFailed(result.getFailed() + 1);
            addError(result, "discovery " + discovery.getId() + ": " + e.getMessage());
        }
    }

    private void saveSuccessfulDiscovery(ResourceDiscoveryResult discovery) {
        discoveryResultService.updateById(discovery);
        discoveryResultService.update(new UpdateWrapper<ResourceDiscoveryResult>()
                .eq("id", discovery.getId())
                .set("status", discovery.getStatus())
                .set("resource_link_id", discovery.getResourceLinkId())
                .set("share_url", discovery.getShareUrl())
                .set("share_url_hash", discovery.getShareUrlHash())
                .set("failure_reason", null)
                .set("updated_at", discovery.getUpdatedAt()));
    }

    private boolean ensurePublishableShare(ResourceDiscoveryResult discovery, ResourceHubPublishResult result) {
        String collectionType = firstText(discovery.getResourceType(), "DISK").toUpperCase(java.util.Locale.ROOT);
        var cloud = com.gying.movie.config.CloudDriveProvider.from(discovery.getProvider());
        if (cloud != null && (("DISK".equals(collectionType) && !resourceHubProperties.isDriveVideoEnabled(cloud.name()))
                || ("TORRENT".equals(collectionType) && !resourceHubProperties.isDriveTorrentEnabled(cloud.name())))) {
            result.setSkipped(result.getSkipped() + 1); return false;
        }
        if (cloud == com.gying.movie.config.CloudDriveProvider.BAIDU) {
            if (baiduWebClient == null || baiduTransferTaskService == null || !hasText(discovery.getShareUrl())) {
                result.setSkipped(result.getSkipped() + 1); return false;
            }
            var task = baiduTransferTaskService.getOne(new QueryWrapper<BaiduTransferTask>().eq("scope_key", BaiduTemporaryScope.PERMANENT)
                    .eq("discovery_result_id", discovery.getId()).eq("status", "SUCCEEDED").eq("phase", "SHARED")
                    .eq("share_url", discovery.getShareUrl()).last("LIMIT 1"), false);
            if (!BaiduTemporaryScope.isPermanent(task) || !baiduWebClient.validateOwnShare(discovery.getShareUrl())) {
                result.setSkipped(result.getSkipped() + 1); return false;
            }
            return true;
        }
        if (!"DISK".equalsIgnoreCase(firstText(discovery.getResourceType(), "DISK"))) {
            return true;
        }
        var provider = com.gying.movie.config.CloudDriveProvider.from(discovery.getProvider());
        if (provider == null || !provider.isSupported()) {
            result.setSkipped(result.getSkipped() + 1);
            return false;
        }
        if (isXunleiDiscovery(discovery)) {
            if (hasText(discovery.getShareUrl())) {
                return true;
            }
            discovery.setFailureReason("Xunlei own share is not ready");
            discovery.setUpdatedAt(LocalDateTime.now());
            discoveryResultService.updateById(discovery);
            result.setSkipped(result.getSkipped() + 1);
            return false;
        }
        if (hasText(discovery.getShareUrl())) {
            return true;
        }
        if (!resourceHubProperties.getQuark().isShareEnabled()
                || !resourceHubProperties.isDriveTransferEnabled("QUARK") || !isQuarkDiscovery(discovery)) {
            result.setSkipped(result.getSkipped() + 1);
            return false;
        }
        QuarkTransferTask transfer = findTransferTask(discovery);
        if (transfer != null && hasText(transfer.getShareUrl())) {
            return applyTransferShare(discovery, transfer.getShareUrl(), transfer.getShareUrlHash());
        }
        if (transfer != null) {
            try {
                String shareUrl = quarkShareService.ensureShareUrl(transfer);
                if (hasText(shareUrl)) {
                    return applyTransferShare(discovery, shareUrl, transfer.getShareUrlHash());
                }
            } catch (Exception e) {
                discovery.setFailureReason(trim(e.getMessage(), 1000));
                discovery.setUpdatedAt(LocalDateTime.now());
                discoveryResultService.updateById(discovery);
                result.setFailed(result.getFailed() + 1);
                addError(result, "discovery " + discovery.getId() + ": " + e.getMessage());
                return false;
            }
        }
        result.setSkipped(result.getSkipped() + 1);
        return false;
    }

    private boolean applyTransferShare(
            ResourceDiscoveryResult discovery,
            String shareUrl,
            String shareUrlHash) {
        discovery.setShareUrl(shareUrl);
        discovery.setShareUrlHash(firstText(shareUrlHash, ResourceHubHashUtils.sha256(shareUrl)));
        discovery.setStatus("DISCOVERED");
        discovery.setFailureReason(null);
        discovery.setUpdatedAt(LocalDateTime.now());
        discoveryResultService.updateById(discovery);
        return true;
    }

    private boolean isQuarkDiscovery(ResourceDiscoveryResult discovery) {
        return discovery != null
                && ("QUARK".equalsIgnoreCase(discovery.getProvider())
                        || (hasText(discovery.getOriginalUrl())
                                && discovery.getOriginalUrl().toLowerCase().contains("pan.quark.cn/s/")));
    }

    private boolean isXunleiDiscovery(ResourceDiscoveryResult discovery) {
        return discovery != null
                && ("XUNLEI".equalsIgnoreCase(discovery.getProvider())
                        || (hasText(discovery.getOriginalUrl())
                                && discovery.getOriginalUrl().toLowerCase().contains("pan.xunlei.com/s/")));
    }

    private QuarkTransferTask findTransferTask(ResourceDiscoveryResult discovery) {
        if (discovery.getId() != null) {
            QuarkTransferTask byDiscovery = quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                    .eq("discovery_result_id", discovery.getId())
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (byDiscovery != null) {
                return byDiscovery;
            }
        }
        if (!hasText(discovery.getOriginalUrlHash())) {
            return null;
        }
        return quarkTransferTaskService.getOne(new QueryWrapper<QuarkTransferTask>()
                .eq("movie_id", discovery.getMovieId())
                .eq("original_url_hash", discovery.getOriginalUrlHash())
                .notExists(ResourceHubWorkerServiceImpl.SELECTED_TRANSFER)
                .orderByDesc("updated_at")
                .last("LIMIT 1"), false);
    }

    private ResourceLink findExistingResource(String movieId, String url, String urlHash, String sourceUrl, boolean selectedOnly) {
        ResourceLink existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url_hash", urlHash)
                .isNull("deleted_at")
                .last("LIMIT 1"));
        if (existing != null && !isTemporaryResource(existing)) {
            return existing;
        }
        existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url", url)
                .isNull("deleted_at")
                .last("LIMIT 1"));
        if (existing != null && !isTemporaryResource(existing)) {
            return existing;
        }
        if (hasText(sourceUrl)) {
            existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                    .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                    .eq("movie_id", movieId)
                    .eq("source_url", sourceUrl)
                    .eq(selectedOnly, "source", "RESOURCE_HUB")
                    .isNull(selectedOnly, "deleted_at")
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (existing != null && !isTemporaryResource(existing)) {
                return existing;
            }
        }
        if (!selectedOnly) {
            existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                    .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                    .eq("movie_id", movieId)
                    .eq("source", "RESOURCE_HUB")
                    .eq("provider", "QUARK")
                    .and(w -> w.ne("status", "ACTIVE")
                            .or().in("link_status", List.of("INVALID", "SUSPECTED_INVALID")))
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"), false);
            if (existing != null && !isTemporaryResource(existing)) {
                return existing;
            }
        }
        existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url_hash", urlHash)
                .last("LIMIT 1"));
        if (existing != null && !isTemporaryResource(existing)) {
            return existing;
        }
        existing = resourceLinkService.getOne(new QueryWrapper<ResourceLink>()
                .and(q -> q.isNull("source").or().ne("source", BaiduTemporaryScope.RESOURCE_SOURCE))
                .eq("movie_id", movieId)
                .eq("url", url)
                .last("LIMIT 1"));
        return isTemporaryResource(existing) ? null : existing;
    }

    private boolean isTemporaryResource(ResourceLink resource) {
        return resource != null && BaiduTemporaryScope.RESOURCE_SOURCE.equalsIgnoreCase(resource.getSource());
    }

    // A manual origin's local ID and extraction code belong to the source, not the new share.
    private String publishedReference(ResourceDiscoveryResult discovery) {
        return ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(discovery.getSource())
                ? null : trim(discovery.getSourceRef(), 100);
    }

    private String publishedCode(ResourceDiscoveryResult discovery, String type) {
        if (ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(discovery.getSource())) return null;
        return ("DISK".equals(type) || "TORRENT".equals(type)) ? trim(discovery.getCode(), 50) : null;
    }

    private void updateResourceLink(ResourceLink link,
            ResourceDiscoveryResult discovery,
            MovieMetadata movie,
            String type,
            String provider,
            String url,
            String urlHash,
            LocalDateTime now) {
        if (isTemporaryResource(link)) {
            throw new IllegalStateException("BAIDU_TEMPORARY_RESOURCE_NOT_PUBLISHABLE");
        }
        if ("DISK".equals(type) && GyingPublicationScope.shared(resourceLinkService, link)) {
            throw new IllegalStateException("合集或跨影片共享资源已保护，不能用单片覆盖");
        }
        link.setMovieId(discovery.getMovieId());
        link.setName(trim(resourceTitle(movie, discovery), 255));
        link.setType(type);
        link.setProvider(provider);
        link.setUrl(url);
        link.setUrlHash(urlHash);
        link.setCode(publishedCode(discovery, type));
        link.setAuditStatus(resourceHubProperties.isAutoApprove() ? 1 : link.getAuditStatus());
        link.setStatus("ACTIVE");
        link.setLinkStatus("NORMAL");
        link.setSource("RESOURCE_HUB");
        link.setSourceRef(publishedReference(discovery));
        link.setSourceUrl(firstText(discovery.getOriginalUrl(), link.getSourceUrl(), url));
        link.setAutoCollected(true);
        link.setValidatedAt(now);
        link.setLastCheckError(null);
        link.setQuality(trim(discovery.getQuality(), 50));
        link.setSubtitle(trim(discovery.getSubtitle(), 50));
        link.setFileSize(trim(discovery.getFileSize(), 50));
        link.setVersionNote(trim(discovery.getVersionNote(), 255));
        link.setRejectReason(null);
        link.setUpdatedAt(now);
        link.setDeletedAt(null);
        resourceLinkService.updateById(link);
        resourceLinkService.update(new UpdateWrapper<ResourceLink>()
                .eq("id", link.getId())
                .set("code", link.getCode())
                .set(ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(discovery.getSource()), "source_ref", null)
                .set("deleted_at", null)
                .set("last_check_error", null)
                .set("reject_reason", null)
                .set("updated_at", now));
    }

    private void markResourceAvailable(MovieMetadata movie, LocalDateTime now) {
        if (movie == null || "AVAILABLE".equalsIgnoreCase(movie.getResourceStatus())) {
            return;
        }
        movie.setResourceStatus("AVAILABLE");
        movie.setUpdatedAt(now);
        movieService.updateById(movie);
    }

    private String resourceTitle(MovieMetadata movie, ResourceDiscoveryResult discovery) {
        return ResourceNamingUtils.resourceName(movie, discovery);
    }

    private String normalizeType(String type) {
        String normalized = hasText(type) ? type.trim().toUpperCase() : "DISK";
        if (!ALLOWED_TYPES.contains(normalized)) {
            throw new IllegalStateException("Invalid resource type: " + normalized);
        }
        return normalized;
    }

    private String normalizeProvider(String type, String provider) {
        if (!"DISK".equals(type) && !("TORRENT".equals(type) && "BAIDU".equalsIgnoreCase(provider))) {
            return "OTHER";
        }
        return hasText(provider) ? provider.trim().toUpperCase() : "QUARK";
    }

    private void validateUrl(String type, String url, String provider) {
        String lowerUrl = url.trim().toLowerCase();
        if ("MAGNET".equals(type) && !lowerUrl.startsWith("magnet:?xt=urn:btih:")) {
            throw new IllegalStateException("Magnet resources must start with magnet:?xt=urn:btih:");
        }
        if ("TORRENT".equals(type) && "BAIDU".equals(provider)) {
            BaiduWebClient.normalizeShareUrl(url, null);
        } else if ("TORRENT".equals(type) && !(isHttpUrl(lowerUrl) && lowerUrl.contains(".torrent"))) {
            throw new IllegalStateException("Torrent resources must be an http(s) .torrent URL");
        }
        if (("DISK".equals(type) || "ONLINE".equals(type)) && !isHttpUrl(lowerUrl)) {
            throw new IllegalStateException("Cloud disk and online resources must be http(s) URLs");
        }
    }

    private boolean isHttpUrl(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    private void ensureEnabled() {
        if (!resourceHubProperties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Resource Hub is disabled");
        }
    }

    private void addError(ResourceHubPublishResult result, String message) {
        if (result.getErrors().size() < 10 && hasText(message)) {
            result.getErrors().add(trim(message, 500));
        }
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
}
