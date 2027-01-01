package com.gying.movie.controller;

import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceReport;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IResourceReportService;
import com.gying.movie.service.IUserNotificationService;
import com.gying.movie.service.ResourceListFilter;
import com.gying.movie.utils.AuthHelper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/admin/resource-reports")
public class AdminResourceReportController {
    private final IResourceReportService reportService;
    private final IResourceLinkService resourceService;
    private final IUserNotificationService notificationService;
    private final AuthHelper authHelper;

    public AdminResourceReportController(
            IResourceReportService reportService,
            IResourceLinkService resourceService,
            IUserNotificationService notificationService,
            AuthHelper authHelper) {
        this.reportService = reportService;
        this.resourceService = resourceService;
        this.notificationService = notificationService;
        this.authHelper = authHelper;
    }

    @GetMapping
    public ResponseEntity<?> listReports(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String linkStatus,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);

        var filters = new ResourceListFilter(linkStatus, provider, keyword).reports(status);
        return ResponseEntity.ok(reportService.pageWithLabels(page, size, filters));
    }

    @PutMapping("/{id}/status")
    public ResponseEntity<?> updateReportStatus(
            @PathVariable Long id,
            @RequestParam String status,
            @RequestHeader(value = "Authorization", required = false) String token) {
        authHelper.requireAdmin(token);
        Set<String> allowed = Set.of("PENDING", "HANDLED", "FALSE_REPORT", "INVALID");
        if (!allowed.contains(status)) {
            return ResponseEntity.badRequest().body("Invalid report status");
        }
        ResourceReport report = reportService.getById(id);
        if (report == null) {
            return ResponseEntity.status(404).body("Report not found");
        }
        ResourceLink resource = resourceService.getById(report.getResourceId());
        String finalStatus = "INVALID".equals(status) ? "HANDLED" : status;
        report.setStatus(finalStatus);
        report.setHandledAt("PENDING".equals(finalStatus) ? null : LocalDateTime.now());
        reportService.updateById(report);

        if (resource != null && "INVALID".equals(status)) {
            resource.setLinkStatus("INVALID");
            resourceService.updateById(resource);
            notifyResourceLinkStatus(resource);
        }
        return ResponseEntity.ok(Map.of("status", finalStatus));
    }

    private void notifyResourceLinkStatus(ResourceLink resource) {
        if (resource.getUploaderId() == null) {
            return;
        }
        notificationService.notifyUser(
                resource.getUploaderId(),
                "RESOURCE_LINK_STATUS",
                "Resource link marked invalid",
                "Your submission \"" + (resource.getName() == null ? "resource" : resource.getName()) + "\" was marked invalid after review.",
                "RESOURCE",
                String.valueOf(resource.getId()));
    }
}
