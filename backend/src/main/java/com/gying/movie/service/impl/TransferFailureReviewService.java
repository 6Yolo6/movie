package com.gying.movie.service.impl;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TransferFailureReviewService {
    private static final Logger log = LoggerFactory.getLogger(TransferFailureReviewService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int PAGE_SIZE = 250;
    private static final int PAGES_PER_KIND = 40;
    private static final List<String> LIMITATIONS = List.of(
            "旧记录只补录首次采集时仍保留的失败证据；已被清空的旧原因无法还原。",
            "失败事件按已观察到的记录版本计数，不代表独立用户或实际网盘尝试次数。",
            "转存任务、发现记录、QQ搜索及后台任务分别计数，不能相加视为转存失败次数。",
            "缺少阶段或原始返回码时保留未知；目录识别失败本身不能证明资源误拒。",
            "管理导航只打开已有管理页面，不会触发修复、重试、转存或发布。"
    );
    private final TransferFailureReviewRepository repository;
    private final TransferFailureReviewClassifier classifier;
    private final TransferFailureReviewArchive archive;
    private final long refreshIntervalSeconds;
    private final long fullReconcileHours;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final Map<String, Long> nextAfter = new ConcurrentHashMap<>();
    private final Object aggregateLock = new Object();
    private volatile List<Map<String, Object>> sourceStatuses = List.of();
    private volatile String collectionStatus = "COLLECTING";
    private volatile String lastRefreshAt;
    private volatile LocalDateTime lastFullScanAt;
    private volatile LocalDateTime lastWatermarkAt;
    private volatile String lastErrorType;
    private TransferFailureReviewCounts cachedCounts;
    private volatile CachedAggregate cachedAggregate;

    private record CachedAggregate(String fingerprint, Map<String, Object> aggregate, long total) { }

    public TransferFailureReviewService(TransferFailureReviewRepository repository,
            TransferFailureReviewClassifier classifier, TransferFailureReviewArchive archive,
            long delayMs) {
        this(repository, classifier, archive, delayMs, 0L);
    }

    @Autowired
    public TransferFailureReviewService(TransferFailureReviewRepository repository,
            TransferFailureReviewClassifier classifier, TransferFailureReviewArchive archive,
            @Value("${resource-failure-review.scan-delay-ms:900000}") long delayMs,
            @Value("${resource-failure-review.full-reconcile-hours:24}") long fullReconcileHours) {
        this.repository = repository;
        this.classifier = classifier;
        this.archive = archive;
        this.refreshIntervalSeconds = Math.max(60, delayMs / 1000);
        this.fullReconcileHours = Math.max(0L, fullReconcileHours);
        this.lastRefreshAt = archive.persistedRefreshAt();
        this.lastFullScanAt = parseTimestamp(archive.persistedFullScanAt());
        this.lastWatermarkAt = parseTimestamp(archive.persistedWatermarkAt());
        this.nextAfter.putAll(archive.persistedCursors());
    }

    /** Compatibility entry for periodic repair of telemetry, with no business writes. */
    public void captureFailure(String kind, Long recordId) {
        if (kind == null || recordId == null || recordId <= 0 || !TransferFailureReviewRepository.KINDS.contains(kind)) return;
        try { repository.failure(kind, recordId).ifPresent(this::captureSnapshot); }
        catch (RuntimeException error) { captureWarning(kind, error); }
    }

    /** The diagnostic/version is an immutable copy made at persistence time, before any later retry. */
    public void captureSnapshot(TransferFailureReviewRepository.FailureRow captured) {
        if (captured == null || !TransferFailureReviewRepository.KINDS.contains(captured.kind()) || captured.recordId() < 1) return;
        try {
            TransferFailureReviewRepository.FailureRow row = captured;
            try {
                var current = repository.record(captured.kind(), captured.recordId());
                if (current.isPresent()) row = enrich(captured, current.get());
            } catch (RuntimeException unavailable) {
                // Metadata is optional. Never lose the immutable failure just because the current row changed.
            }
            archive.capture(classifier.classify(row, LocalDateTime.now(ZONE)));
        } catch (RuntimeException error) { captureWarning(captured.kind(), error); }
    }

    private TransferFailureReviewRepository.FailureRow enrich(TransferFailureReviewRepository.FailureRow old,
            TransferFailureReviewRepository.FailureRow current) {
        boolean sameVersion = Objects.equals(old.failureReason(), current.failureReason())
                && Objects.equals(old.status(), current.status()) && Objects.equals(old.phase(), current.phase())
                && old.version() != null && current.version() != null
                && old.version().split(":", 2)[0].equals(current.version().split(":", 2)[0])
                && old.occurredAt() != null && current.occurredAt() != null
                && Duration.between(old.occurredAt(), current.occurredAt()).abs().compareTo(Duration.ofSeconds(1)) <= 0;
        return new TransferFailureReviewRepository.FailureRow(old.kind(), old.recordId(),
                choose(old.movieId(), current.movieId()), choose(current.movieTitle(), old.movieTitle()),
                choose(old.provider(), current.provider()), current.source(), current.sourceRef(),
                choose(old.origin(), current.origin()), old.phase(), old.failureCode(), old.failureReason(),
                sameVersion ? current.occurredAt() : old.occurredAt(), old.status(),
                old.discoveryId() == null ? current.discoveryId() : old.discoveryId(),
                old.resourceLinkId() == null ? current.resourceLinkId() : old.resourceLinkId(),
                sameVersion ? current.version() : old.version());
    }

    private String choose(String first, String second) {
        return first != null && !first.isBlank() && !"UNKNOWN".equals(first) ? first : second;
    }

    private void captureWarning(String kind, RuntimeException error) {
        log.warn("Failure review capture unavailable: kind={}, type={}", kind, error.getClass().getSimpleName());
    }

    /** Bounded source batches. Completing a pass resets to zero to revisit changes on older IDs. */
    public boolean refresh() {
        if (!refreshing.compareAndSet(false, true)) return false;
        boolean more = false;
        boolean failed = false;
        List<Map<String, Object>> states = new ArrayList<>();
        LocalDateTime scanStartedAt = LocalDateTime.now(ZONE);
        boolean incremental = isIncrementalEligible(scanStartedAt);
        LocalDateTime updatedSince = incremental ? lastWatermarkAt.minusMinutes(2) : null;
        try {
            collectionStatus = "COLLECTING";
            ensureInitializedAggregate();
            archive.initialize();
            drainInbox();
            for (String kind : TransferFailureReviewRepository.KINDS) {
                long after = incremental ? 0L : nextAfter.getOrDefault(kind, 0L);
                int scanned = 0;
                boolean complete = false;
                try {
                    for (int page = 0; page < PAGES_PER_KIND; page++) {
                        List<TransferFailureReviewRepository.FailureRow> rows = incremental
                                ? repository.failuresAfter(kind, after, updatedSince, PAGE_SIZE)
                                : repository.failuresAfter(kind, after, PAGE_SIZE);
                        for (var row : rows) archive.capture(classifier.classify(row, LocalDateTime.now(ZONE)));
                        scanned += rows.size();
                        if (!rows.isEmpty()) after = rows.get(rows.size() - 1).recordId();
                        if (rows.size() < PAGE_SIZE) { complete = true; break; }
                    }
                    if (!incremental) nextAfter.put(kind, complete ? 0L : after);
                    more |= !complete;
                    states.add(Map.of("kind", kind, "status", complete ? "OK" : "COLLECTING", "scannedRecords", scanned));
                } catch (RuntimeException error) {
                    failed = true;
                    if (!incremental) nextAfter.put(kind, after);
                    states.add(Map.of("kind", kind, "status", "UNAVAILABLE", "scannedRecords", scanned,
                            "errorType", error.getClass().getSimpleName()));
                    log.warn("Failure review source unavailable: kind={}, type={}", kind, error.getClass().getSimpleName());
                }
                drainInbox();
                sourceStatuses = List.copyOf(states);
            }
            drainInbox();
            if (!failed && !more) {
                lastWatermarkAt = scanStartedAt;
                if (!incremental) lastFullScanAt = scanStartedAt;
            }
            CachedAggregate summarySnapshot = loadUnfilteredAggregate();
            String state = failed || archive.unreadableRecords() > 0 ? "PARTIAL" : more ? "COLLECTING" : "OK";
            LocalDateTime now = LocalDateTime.now(ZONE);
            Map<String, Object> persisted = new LinkedHashMap<>(summarySnapshot.aggregate());
            persisted.put("lastRefreshAt", now.toString());
            persisted.put("collectionStatus", state);
            persisted.put("sourceStatuses", states);
            Map<String, Object> cursor = new LinkedHashMap<>();
            cursor.put("version", 1);
            cursor.put("lastRefreshAt", now.toString());
            if (lastFullScanAt != null) cursor.put("lastFullScanAt", lastFullScanAt.toString());
            if (lastWatermarkAt != null) cursor.put("lastWatermarkAt", lastWatermarkAt.toString());
            cursor.put("collectionStatus", state);
            cursor.put("nextRecordIds", new LinkedHashMap<>(nextAfter));
            archive.writeState(persisted, cursor);
            lastRefreshAt = now.toString();
            collectionStatus = state;
            lastErrorType = null;
            log.info("Failure review census completed: mode={}, eventCount={}, state={}",
                    incremental ? "INCREMENTAL" : "FULL", summarySnapshot.total(), state);
        } catch (IOException | RuntimeException error) {
            collectionStatus = "DEGRADED";
            lastErrorType = error.getClass().getSimpleName();
            log.warn("Failure review census unavailable: type={}", lastErrorType);
        } finally { refreshing.set(false); }
        return more;
    }

    private boolean isIncrementalEligible(LocalDateTime now) {
        if (fullReconcileHours <= 0L || lastFullScanAt == null || lastWatermarkAt == null) return false;
        if (Duration.between(lastFullScanAt, now).toHours() >= fullReconcileHours) return false;
        for (String kind : TransferFailureReviewRepository.KINDS) {
            if (nextAfter.getOrDefault(kind, 0L) > 0L) return false;
        }
        return true;
    }

    private static LocalDateTime parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return LocalDateTime.parse(raw.trim()); }
        catch (RuntimeException invalid) { return null; }
    }

    public Map<String, Object> page(String provider, String category, String kind, String movieId,
            String keyword, LocalDate from, LocalDate to, int page, int size) {
        validate(provider, category, kind, movieId, keyword, from, to, page, size);
        long offset = ((long) page - 1) * size;
        List<TransferFailureReviewEvent> selected = new ArrayList<>(size);
        Map<String, Object> aggregate;
        long total;
        try {
            boolean unfiltered = isBlankOrAll(provider) && isBlankOrAll(category) && isBlankOrAll(kind)
                    && isBlankOrAll(movieId) && (keyword == null || keyword.isBlank()) && from == null && to == null;
            if (unfiltered) {
                ensureInitializedAggregate();
                String fingerprint = archive.archiveFingerprint();
                CachedAggregate cached = cachedAggregate;
                if (cached != null && fingerprint.equals(cached.fingerprint())) {
                    long[] position = {0L};
                    long stopAfter = offset + size;
                    archive.visitEventsWhile(null, null, event -> {
                        long current = position[0]++;
                        if (current >= offset && selected.size() < size) selected.add(event);
                        return position[0] < stopAfter;
                    });
                    aggregate = new LinkedHashMap<>(cached.aggregate());
                    total = cached.total();
                } else {
                    TransferFailureReviewCounts counts = new TransferFailureReviewCounts();
                    archive.visitEvents(event -> {
                        long position = counts.total();
                        counts.add(event);
                        if (position >= offset && selected.size() < size) selected.add(event);
                    });
                    Map<String, Object> computed = counts.aggregate();
                    String freshFingerprint = archive.archiveFingerprint();
                    synchronized (aggregateLock) {
                        cachedCounts = counts;
                        cachedAggregate = new CachedAggregate(freshFingerprint, computed, counts.total());
                    }
                    aggregate = new LinkedHashMap<>(computed);
                    total = counts.total();
                }
            } else {
                TransferFailureReviewCounts counts = new TransferFailureReviewCounts();
                archive.visitEventsWhile(from, to, event -> {
                    if (!filter(provider, event.provider()) || !filter(category, event.category())
                            || !filter(kind, event.kind()) || !filter(movieId, event.movieId())
                            || !dateMatches(event, from, to) || !searchMatches(event, keyword)) return true;
                    long position = counts.total();
                    counts.add(event);
                    if (position >= offset && selected.size() < size) selected.add(event);
                    return true;
                });
                aggregate = counts.aggregate();
                total = counts.total();
            }
        } catch (IOException | RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Failure review archive temporarily unavailable");
        }
        Map<String, String> statuses = repository.currentStatuses(selected);
        Map<String, Object> response = aggregate;
        response.put("records", selected.stream().map(event -> row(event,
                statuses.getOrDefault(event.kind() + ":" + event.recordId(), "UNAVAILABLE"))).toList());
        response.put("total", total);
        response.put("page", page); response.put("size", size);
        response.put("pages", (total + size - 1L) / size);
        response.put("lastRefreshAt", lastRefreshAt);
        response.put("refreshIntervalSeconds", refreshIntervalSeconds);
        response.put("archiveStartedAt", archive.startedAt());
        response.put("collectionStatus", archive.unreadableRecords() > 0 && "OK".equals(collectionStatus) ? "PARTIAL" : collectionStatus);
        response.put("sourceStatuses", sourceStatuses);
        response.put("unreadableArchiveRecords", archive.unreadableRecords());
        response.put("limitations", LIMITATIONS);
        if (lastErrorType != null) response.put("collectionErrorType", lastErrorType);
        return response;
    }

    private Map<String, Object> row(TransferFailureReviewEvent event, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("eventId", event.eventId()); row.put("kind", event.kind()); row.put("recordId", event.recordId());
        row.put("movieId", event.movieId()); row.put("movieTitle", event.movieTitle()); row.put("provider", event.provider());
        row.put("source", event.source()); row.put("sourceRef", event.sourceRef()); row.put("origin", event.origin());
        row.put("stage", event.stage()); row.put("category", event.category()); row.put("failureCode", event.failureCode());
        row.put("failureReason", event.failureReason()); row.put("occurredAt", event.occurredAt());
        row.put("observedAt", event.observedAt()); row.put("capturedStatus", event.capturedStatus());
        row.put("currentStatus", TransferFailureReviewClassifier.sanitize(status)); row.put("discoveryId", event.discoveryId());
        row.put("resourceLinkId", event.resourceLinkId()); row.put("repairAction", event.repairAction());
        return row;
    }

    /** Keep fsync-heavy archive work out of the request path; the next scheduled pass continues the backlog. */
    private void drainInbox() {
        for (int batch = 0; batch < 2; batch++) {
            TransferFailureReviewArchive.DrainResult result = archive.drainWithDelta(100);
            if (result.processed() > 0) {
                applyDrainDelta(result);
            }
            if (result.processed() == 0) break;
        }
    }

    private void ensureInitializedAggregate() {
        if (cachedAggregate != null) return;
        synchronized (aggregateLock) {
            if (cachedAggregate != null) return;
            TransferFailureReviewCounts counts = new TransferFailureReviewCounts();
            String fingerprint = archive.initializeAndVisit(counts::add);
            if (fingerprint != null) {
                cachedCounts = counts;
                cachedAggregate = new CachedAggregate(fingerprint, counts.aggregate(), counts.total());
            }
        }
    }

    private void applyDrainDelta(TransferFailureReviewArchive.DrainResult result) {
        if (result.beforeFingerprint() == null || result.afterFingerprint() == null) return;
        synchronized (aggregateLock) {
            CachedAggregate current = cachedAggregate;
            if (current == null || cachedCounts == null || !result.beforeFingerprint().equals(current.fingerprint())) {
                return;
            }
            for (TransferFailureReviewEvent event : result.appended()) {
                cachedCounts.add(event);
            }
            cachedAggregate = new CachedAggregate(
                    result.afterFingerprint(),
                    result.appended().isEmpty() ? current.aggregate() : cachedCounts.aggregate(),
                    cachedCounts.total());
        }
    }

    private CachedAggregate loadUnfilteredAggregate() throws IOException {
        ensureInitializedAggregate();
        String fingerprint = archive.archiveFingerprint();
        CachedAggregate cached = cachedAggregate;
        if (cached != null && fingerprint.equals(cached.fingerprint())) return cached;
        TransferFailureReviewCounts counts = new TransferFailureReviewCounts();
        archive.visitEvents(counts::add);
        String freshFingerprint = archive.archiveFingerprint();
        CachedAggregate fresh = new CachedAggregate(freshFingerprint, counts.aggregate(), counts.total());
        synchronized (aggregateLock) {
            cachedCounts = counts;
            cachedAggregate = fresh;
        }
        return fresh;
    }
    private boolean isBlankOrAll(String value) { return value == null || value.isBlank() || "all".equalsIgnoreCase(value.trim()); }
    private boolean filter(String expected, String actual) { return expected == null || expected.isBlank()
            || "all".equalsIgnoreCase(expected.trim()) || expected.trim().equalsIgnoreCase(actual); }
    private boolean dateMatches(TransferFailureReviewEvent event, LocalDate from, LocalDate to) {
        LocalDate day = (event.occurredAt() == null ? event.observedAt() : event.occurredAt()).toLocalDate();
        return (from == null || !day.isBefore(from)) && (to == null || !day.isAfter(to));
    }
    private boolean searchMatches(TransferFailureReviewEvent event, String keyword) {
        if (keyword == null || keyword.isBlank()) return true;
        return String.join(" ", event.movieId(), event.movieTitle(), event.provider(), event.source(), event.sourceRef(),
                event.failureCode(), event.failureReason(), event.stage(), event.category())
                .toLowerCase(Locale.ROOT).contains(keyword.trim().toLowerCase(Locale.ROOT));
    }
    private void validate(String provider, String category, String kind, String movieId, String keyword,
            LocalDate from, LocalDate to, int page, int size) {
        for (String value : new String[]{provider, category, kind, movieId, keyword}) if (value != null && value.length() > 100) badRequest();
        if (page < 1 || page > 100000 || size < 1 || size > 100) badRequest();
        if (category != null && !category.isBlank() && !"all".equalsIgnoreCase(category)
                && !TransferFailureReviewClassifier.CATEGORIES.contains(category.toUpperCase(Locale.ROOT))) badRequest();
        if (kind != null && !kind.isBlank() && !"all".equalsIgnoreCase(kind)
                && !TransferFailureReviewRepository.KINDS.contains(kind.toUpperCase(Locale.ROOT))) badRequest();
        if (from != null && to != null && from.isAfter(to)) badRequest();
    }
    private void badRequest() { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid failure review filters"); }
}
