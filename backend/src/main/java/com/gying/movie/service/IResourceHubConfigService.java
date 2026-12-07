package com.gying.movie.service;

import com.gying.movie.dto.ResourceHubConfigRequest;
import com.gying.movie.dto.ResourceHubConfigResponse;

public interface IResourceHubConfigService {
    ResourceHubConfigResponse reload();

    /** Refresh runtime properties without constructing the full admin status response. */
    default void refreshProperties() {
        reload();
    }

    ResourceHubConfigResponse getConfig();

    ResourceHubConfigResponse updateConfig(ResourceHubConfigRequest request);

    void setGyingSourcePaused(String source, boolean paused);
}
