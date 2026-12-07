package com.gying.movie.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.service.impl.AiModelSettingsService;
import com.gying.movie.utils.AiBridgeAuth;
import com.gying.movie.utils.AuthHelper;
import org.springframework.web.bind.annotation.*;

@RestController
public class AiModelSettingsController {
    private final AiModelSettingsService settings;
    private final AuthHelper auth;
    private final AiBridgeAuth bridge;
    public AiModelSettingsController(AiModelSettingsService settings, AuthHelper auth, AiBridgeAuth bridge) {
        this.settings = settings; this.auth = auth; this.bridge = bridge;
    }
    @GetMapping("/api/admin/ai-models")
    public JsonNode view(@RequestHeader(value = "Authorization", required = false) String token) {
        auth.requireAdmin(token); return settings.view();
    }
    @PutMapping("/api/admin/ai-models")
    public JsonNode save(@RequestHeader(value = "Authorization", required = false) String token, @RequestBody JsonNode body) {
        auth.requireAdmin(token); return settings.save(body);
    }
    @PostMapping("/api/internal/ai/model-settings")
    public JsonNode synchronize(@RequestHeader(value = "X-AI-Bridge-Token", required = false) String token, @RequestBody JsonNode body) {
        bridge.require(token); return settings.bridge(body);
    }
}
