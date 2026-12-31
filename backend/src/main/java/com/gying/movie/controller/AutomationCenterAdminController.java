package com.gying.movie.controller;

import com.gying.movie.dto.ApiResponse;
import com.gying.movie.service.impl.AccountHealthMonitorService;
import com.gying.movie.service.impl.AutomationCenterService;
import com.gying.movie.service.impl.AutomationActionService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GETs only read local state. Explicit confirmations delegate to existing publishing services. */
@RestController
@RequestMapping("/api/admin/automation")
public class AutomationCenterAdminController {
    private final AuthHelper authHelper;
    private final AutomationCenterService center;
    private final AccountHealthMonitorService health;
    private final AutomationActionService actions;

    public AutomationCenterAdminController(AuthHelper authHelper, AutomationCenterService center,
            AccountHealthMonitorService health, AutomationActionService actions) {
        this.actions = actions;
        this.authHelper = authHelper;
        this.center = center;
        this.health = health;
    }

    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String status,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        Map<String, Object> result = new java.util.LinkedHashMap<>(center.overview(limit, domain, status));
        result.put("health", health.snapshot());
        result.put("tiebaFollowUp", actions.tiebaFollowUp());
        return ApiResponse.ok(result);
    }

    @GetMapping("/flow")
    public ApiResponse<Map<String, Object>> flow(@RequestParam String movieId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        var result = new java.util.LinkedHashMap<>(center.flow(movieId));
        result.put("actions", actions.options(movieId.trim()));
        String jobId = actions.activeSync(movieId.trim());
        if (jobId != null) result.put("gyingSyncId", jobId);
        result.put("gyingReceipt", actions.latestGyingReceipt(movieId.trim()));
        return ApiResponse.ok(result);
    }

    @GetMapping("/gying-sync/{jobId}")
    public ApiResponse<Map<String, String>> syncStatus(@PathVariable String jobId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(Map.of("status", actions.syncStatus(jobId)));
    }

    @GetMapping("/movies")
    public ApiResponse<List<AutomationCenterService.MovieOption>> movies(@RequestParam String q,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(center.searchMovies(q));
    }

    @PostMapping("/action")
    public ApiResponse<Map<String, Object>> action(@RequestBody AutomationActionService.Confirmation input,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(actions.execute(input));
    }

    @PostMapping("/health/check")
    public ApiResponse<Map<String, Object>> inspect(
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(health.inspectAccounts());
    }

    @GetMapping("/events")
    public ApiResponse<List<Map<String, Object>>> events(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String status,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(center.events(limit, domain, status));
    }

    @GetMapping("/events/{domain}/{id}")
    public ApiResponse<Map<String, Object>> detail(
            @PathVariable String domain,
            @PathVariable long id,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        if (id <= 0) throw new IllegalArgumentException("Record id must be positive");
        return ApiResponse.ok(center.detail(domain, id));
    }
}
