package com.gying.movie.service.impl;

import com.gying.movie.client.QuarkAutoSaveClient.DirectoryFailure;
import com.gying.movie.entity.ResourceDiscoveryResult;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Short-lived diagnostic snapshots only. No directory labels in transfer errors, public replies or the database. */
final class DirectoryReview {
    private static final Pattern SCOPE = Pattern.compile("(?:^|; )scope=([A-Z_]{2,30})(?:;|$)");
    private static final Set<String> REASONS = Set.of("INCOMPLETE", "EMPTY", "METADATA_UNAVAILABLE", "IDENTITY",
            "UNSAFE", "CONFLICT", "MULTIPLE", "CHANGED");
    private static final Map<Long, Snapshot> snapshots = new LinkedHashMap<>();
    private record Snapshot(LocalDateTime at, String message, Map<String, Object> evidence) { }

    static synchronized void capture(Long discoveryId, LocalDateTime at, Exception error) {
        if (discoveryId == null) return;
        snapshots.remove(discoveryId);
        if (error instanceof DirectoryFailure failure) {
            if (snapshots.size() >= 256) snapshots.remove(snapshots.keySet().iterator().next());
            snapshots.put(discoveryId, new Snapshot(at, failure.getMessage(), failure.review()));
        }
    }

    static synchronized Map<String, Object> forRecord(ResourceDiscoveryResult row) {
        if (!"FAILED".equals(row.getStatus()) || !"QUARK".equalsIgnoreCase(row.getProvider())
                || row.getFailureReason() == null) return null;
        Snapshot data = snapshots.get(row.getId());
        if (data != null && row.getUpdatedAt() != null && data.at().isAfter(LocalDateTime.now().minusHours(24))
                && java.time.Duration.between(data.at(), row.getUpdatedAt()).abs().toMillis() < 1000
                && data.message().equals(row.getFailureReason())) return data.evidence();
        var match = SCOPE.matcher(row.getFailureReason());
        if (match.find() && REASONS.contains(match.group(1))) return Map.of("reason", match.group(1));
        return row.getFailureReason().matches("(?is).*(directory|directories|目录识别|范围识别).*")
                ? Map.of("reason", "UNRECORDED") : null;
    }
}
