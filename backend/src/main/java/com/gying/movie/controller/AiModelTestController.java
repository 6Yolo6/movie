package com.gying.movie.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.client.AiModelProbeClient;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.service.impl.AiModelSettingsService;
import com.gying.movie.utils.AuthHelper;
import java.time.Duration;
import org.springframework.web.bind.annotation.*;

@RestController
public class AiModelTestController {
    private final AuthHelper auth;
    private final AiModelSettingsService settings;
    private final AiModelProbeClient probe;
    private final RedisRateLimiter limits;

    public AiModelTestController(AuthHelper auth, AiModelSettingsService settings, AiModelProbeClient probe,
            RedisRateLimiter limits) {
        this.auth = auth; this.settings = settings; this.probe = probe; this.limits = limits;
    }

    @PostMapping("/api/admin/ai-models/test")
    public JsonNode test(@RequestHeader(value = "Authorization", required = false) String token,
            @RequestBody JsonNode body) {
        var user = auth.requireAdmin(token);
        var configuration = settings.testConfiguration(body);
        limits.require("ai-model-test", user.getId().toString(), 12, Duration.ofMinutes(1));
        return probe.test(configuration);
    }
}
