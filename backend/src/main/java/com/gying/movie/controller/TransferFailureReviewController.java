package com.gying.movie.controller;

import com.gying.movie.service.impl.TransferFailureReviewService;
import com.gying.movie.utils.AuthHelper;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/monitoring")
public class TransferFailureReviewController {
    private final TransferFailureReviewService service;
    private final AuthHelper auth;

    public TransferFailureReviewController(TransferFailureReviewService service, AuthHelper auth) {
        this.service = service; this.auth = auth;
    }

    @GetMapping("/transfer-failures")
    public ResponseEntity<Map<String, Object>> page(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String movieId,
            @RequestParam(required = false, name = "q") String keyword,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        auth.requireAdmin(token);
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.page(provider, category,
                    kind, movieId, keyword, parseDate(from), parseDate(to), page, size));
        } catch (DateTimeParseException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "Invalid failure review date"));
        } catch (ResponseStatusException invalidFilter) {
            if (invalidFilter.getStatusCode().value() != 400) throw invalidFilter;
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "Invalid failure review filters"));
        }
    }

    private LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new DateTimeParseException("Invalid date", "", 0);
        }
        return LocalDate.parse(value);
    }
}
