package com.gying.movie.service.impl;

import java.time.LocalDateTime;
import java.util.Map;

/** A sanitized record version, retained independently of the current task state. */
public record TransferFailureReviewEvent(
        String eventId, String kind, Long recordId, String movieId, String movieTitle,
        String provider, String source, String sourceRef, String origin,
        String stage, String category, String failureCode, String failureReason,
        LocalDateTime occurredAt, LocalDateTime observedAt, String capturedStatus,
        Long discoveryId, Long resourceLinkId, Map<String, Object> repairAction) {
}
