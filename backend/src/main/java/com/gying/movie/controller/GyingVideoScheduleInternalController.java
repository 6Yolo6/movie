package com.gying.movie.controller;

import com.gying.movie.dto.ApiResponse;
import com.gying.movie.dto.GyingWeeklyTransferSchedule;
import com.gying.movie.service.impl.GyingWeeklyTransferSettings;
import com.gying.movie.utils.InternalAuthHelper;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/internal/resource-hub/gying-video-schedules")
public class GyingVideoScheduleInternalController {
    private final InternalAuthHelper auth;
    private final GyingWeeklyTransferSettings settings;

    public GyingVideoScheduleInternalController(InternalAuthHelper auth, GyingWeeklyTransferSettings settings) {
        this.auth = auth;
        this.settings = settings;
    }

    @GetMapping
    public ApiResponse<List<GyingWeeklyTransferSchedule>> get(
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        auth.requireInternal(token);
        return ApiResponse.ok(settings.get());
    }

    @PutMapping
    public ApiResponse<List<GyingWeeklyTransferSchedule>> update(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestBody List<GyingWeeklyTransferSchedule> schedules) {
        auth.requireInternal(token);
        settings.update(schedules);
        return ApiResponse.ok(settings.get());
    }
}
