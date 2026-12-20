package com.gying.movie.service.impl;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Immutable telemetry snapshots after persistence; business writes keep their original result. */
final class TransferFailureCapture {
    private static final Logger log = LoggerFactory.getLogger(TransferFailureCapture.class);
    private static final Set<String> FAILURE_STATES = Set.of("FAILED", "ERROR", "UNKNOWN", "ACTION_REQUIRED", "REVIEW_REQUIRED");
    private static final Set<String> SUCCESS_STATES = Set.of("SUCCEEDED", "SAVED", "PUBLISHED", "CLEANED", "CANCELED");
    private static final DateTimeFormatter VERSION_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern ORIGIN = Pattern.compile("\\\"origin\\\"\\s*:\\s*\\\"([A-Z_]{1,60})\\\"");
    private TransferFailureCapture() { }

    static boolean eligible(String status, String diagnostic) {
        String normalized = status == null ? "" : status.toUpperCase(java.util.Locale.ROOT);
        return !SUCCESS_STATES.contains(normalized)
                && (FAILURE_STATES.contains(normalized) || diagnostic != null && !diagnostic.isBlank());
    }

    static LocalDateTime time(LocalDateTime... dates) {
        for (LocalDateTime date : dates) if (date != null) return date;
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
    }

    static TransferFailureReviewRepository.FailureRow snapshot(String kind, Long id, String movieId,
            String status, String diagnostic, LocalDateTime occurredAt, Integer attempts, String payload,
            String phase, Long discoveryId, Long resourceId) {
        String provider = switch (kind) {
            case "QUARK_TASK" -> "QUARK";
            case "BAIDU_TASK" -> "BAIDU";
            case "XUNLEI_TASK" -> "XUNLEI";
            case "QQ_SEARCH" -> "QQ";
            default -> "UNKNOWN";
        };
        String date = occurredAt == null ? "" : VERSION_TIME.format(occurredAt);
        String version = kind.endsWith("_TASK") ? (attempts == null ? 0 : attempts) + ":" + date : date;
        String origin = "QQ_SEARCH".equals(kind) ? "QQ_BOT" : "";
        if (payload != null) {
            var match = ORIGIN.matcher(payload.substring(0, Math.min(65_536, payload.length())));
            if (match.find()) origin = match.group(1);
        }
        return new TransferFailureReviewRepository.FailureRow(kind, id == null ? 0 : id, movieId, "",
                provider, "", "", origin, phase, null, diagnostic, occurredAt, status, discoveryId, resourceId, version);
    }

    static void afterWrite(TransferFailureReviewService review, TransferFailureReviewRepository.FailureRow snapshot) {
        if (review == null || snapshot == null || snapshot.recordId() < 1) return;
        Runnable capture = () -> {
            try { review.captureSnapshot(snapshot); }
            catch (RuntimeException failure) {
                log.warn("Unable to archive failure telemetry: kind={} type={}", snapshot.kind(), failure.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { capture.run(); }
            });
        } else { capture.run(); }
    }
}
