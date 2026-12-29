package com.gying.movie.controller;

import com.gying.movie.dto.ApiResponse;
import com.gying.movie.service.impl.AccountHealthMonitorService;
import com.gying.movie.service.impl.AutomationCenterService;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Unified read-only automation view. Existing state machines remain the write owners. */
@RestController
@RequestMapping("/api/admin/automation")
public class AutomationCenterAdminController {
    private final AuthHelper authHelper;
    private final AutomationCenterService center;
    private final AccountHealthMonitorService health;

    public AutomationCenterAdminController(AuthHelper authHelper, AutomationCenterService center, AccountHealthMonitorService health) {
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
        return ApiResponse.ok(result);
    }

    @GetMapping("/flow")
    public ApiResponse<Map<String, Object>> flow(@RequestParam String movieId,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        return ApiResponse.ok(center.flow(movieId));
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
