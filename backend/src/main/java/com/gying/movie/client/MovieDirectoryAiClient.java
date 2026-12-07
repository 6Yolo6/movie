package com.gying.movie.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.service.impl.AiModelSettingsService;
import org.springframework.stereotype.Component;

@Component
public class MovieDirectoryAiClient extends QuarkMovieDirectoryAiClient {
    private final AiModelSettingsService settings;
    public MovieDirectoryAiClient(ObjectMapper mapper, ResourceHubProperties properties, AiModelSettingsService settings) {
        super(mapper, properties); this.settings = settings;
    }
    @Override protected ResourceHubProperties.DirectoryAi settings() { return settings.directory(); }
}
