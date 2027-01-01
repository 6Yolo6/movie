package com.gying.movie.service;

import com.gying.movie.dto.ResourceHubPublishResult;
import com.gying.movie.entity.ResourceDiscoveryResult;

public interface IResourceHubPublishService {
    ResourceHubPublishResult publishDiscovery(Long discoveryResultId);

    /** Publish a verified selection without replacing a different source from the same film. */
    ResourceHubPublishResult publishDiscovery(Long discoveryResultId, ResourceDiscoveryResult expectedSelection);

    ResourceHubPublishResult publishPending(int limit);
}
