package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransferFailureReviewServiceTest {
    @TempDir Path temp;

    @Test
    void retainsBothFailureVersionsAfterTheLiveRowChangesToSuccess() {
        var repository = repository(); var service = service(repository, archive());
        var first = row("QUARK_TASK", 1, "1:v1", "first directory failure", 10);
        var second = row("QUARK_TASK", 1, "1:v2", "second directory failure", 11);
        when(repository.failuresAfter(eq("QUARK_TASK"), eq(0L), anyInt())).thenReturn(List.of(first));
        service.refresh();
        when(repository.failuresAfter(eq("QUARK_TASK"), eq(0L), anyInt())).thenReturn(List.of(second));
        service.refresh();
        when(repository.failuresAfter(eq("QUARK_TASK"), eq(0L), anyInt())).thenReturn(List.of());
        when(repository.currentStatuses(any())).thenReturn(Map.of("QUARK_TASK:1", "SUCCEEDED"));
        service.refresh();
        var page = service.page("QUARK", null, "QUARK_TASK", null, null, null, null, 1, 20);
        var summary = (Map<?, ?>) page.get("summary");
        assertEquals(2L, number(summary.get("eventCount")));
        assertEquals(1L, number(summary.get("distinctTransferTaskCount")));
        var rows = (List<?>) page.get("records");
        assertEquals(2, rows.size());
        assertTrue(String.valueOf(rows.get(0)).contains("second directory failure"));
        assertTrue(String.valueOf(rows.get(0)).contains("SUCCEEDED"));
    }

    @Test
    void concurrentRetryCannotReplaceTheSnapshotDiagnosticWithTheLatestSuccessfulRow() {
        var repository = repository(); var service = service(repository, archive());
        var failed = row("QUARK_TASK", 1, "1:v1", "original failure before retry", 10);
        var succeeded = new TransferFailureReviewRepository.FailureRow("QUARK_TASK", 1L, "movie_1", "当前标题",
                "QUARK", "GYING", "ref", "QQ_BOT", null, null, null, failed.occurredAt().plusMinutes(1),
                "SUCCEEDED", null, null, "2:v2");
        when(repository.record("QUARK_TASK", 1L)).thenReturn(Optional.of(succeeded));
        service.captureSnapshot(failed);
        service.refresh();
        var page = service.page(null, null, null, null, null, null, null, 1, 20);
        assertEquals(1L, number(page.get("total")));
        assertTrue(String.valueOf(page.get("records")).contains("original failure before retry"));
        assertTrue(String.valueOf(page.get("records")).contains("当前标题"));
    }

    @Test
    void completeHistoryPaginationKeepsOnlyTheRequestedPageAndNeverMaterializesAllEvents() throws Exception {
        var repository = repository(); var archive = spy(archive()); var service = service(repository, archive);
        var classifier = new TransferFailureReviewClassifier();
        for (int index = 1; index <= 221; index++) archive.capture(classifier.classify(
                row("QUARK_TASK", index, "1:v1", "directory failure", 10), LocalDateTime.of(2026, 12, 20, 1, 2)));
        archive.drain(1000);
        doThrow(new AssertionError("must stream the archive")).when(archive).readEvents();
        when(repository.currentStatuses(any())).thenAnswer(call -> {
            assertTrue(((Collection<?>) call.getArgument(0)).size() <= 100); return Map.of();
        });
        var page = service.page(null, null, null, null, null, null, null, 3, 100);
        assertEquals(221L, number(page.get("total")));
        assertEquals(21, ((List<?>) page.get("records")).size());
        assertEquals(3L, number(page.get("pages")));
        verify(archive, never()).readEvents();
    }

    @Test
    void aSharedRecordNumberInDifferentStreamsDoesNotInflateTheTransferTaskCount() {
        var repository = repository(); var service = service(repository, archive());
        for (String kind : List.of("QUARK_TASK", "DISCOVERY", "QQ_SEARCH")) service.captureSnapshot(
                row(kind, 1, "1:v1", "directory failure", 10));
        service.refresh();
        var page = service.page(null, null, null, null, null, null, null, 1, 20);
        var summary = (Map<?, ?>) page.get("summary");
        assertEquals(3L, number(summary.get("eventCount")));
        assertEquals(1L, number(summary.get("distinctTransferTaskCount")));
        assertEquals(1L, number(summary.get("discoveryEventCount")));
        assertEquals(1L, number(summary.get("qqEventCount")));
    }

    @Test
    void resumesThePersistedBackfillCursorAndReturnsToZeroAfterCompletingThePass() {
        var archive = archive(); archive.writeState(Map.of(), Map.of("nextRecordIds", Map.of("QUARK_TASK", 500L)));
        var repository = repository(); var service = service(repository, archive);
        when(repository.failuresAfter(eq("QUARK_TASK"), eq(500L), anyInt())).thenReturn(List.of(
                row("QUARK_TASK", 501, "1:v1", "directory failure", 10)));
        service.refresh();
        service.refresh();
        verify(repository).failuresAfter("QUARK_TASK", 500L, 250);
        verify(repository).failuresAfter("QUARK_TASK", 0L, 250);
    }

    @Test
    void anUnavailableSourcePreservesOtherHistoryAndMarksTheStatisticsPartial() {
        var repository = repository(); var service = service(repository, archive());
        service.captureSnapshot(row("QUARK_TASK", 1, "1:v1", "old failure", 10));
        when(repository.failuresAfter(eq("BAIDU_TASK"), anyLong(), anyInt())).thenThrow(new IllegalStateException("offline"));
        service.refresh();
        var page = service.page(null, null, null, null, null, null, null, 1, 20);
        assertEquals("PARTIAL", page.get("collectionStatus"));
        assertEquals(1L, number(page.get("total")));
    }

    @Test
    void databaseTimestampPrecisionDoesNotCreateADuplicateSnapshotOnTheNextScan() {
        var repository = repository(); var service = service(repository, archive());
        LocalDateTime databaseTime = LocalDateTime.of(2026, 12, 20, 1, 2, 1);
        var old = row("QUARK_TASK", 1, "1:2026-12-20 01:02:00", "same failure", 2);
        old = new TransferFailureReviewRepository.FailureRow(old.kind(), old.recordId(), old.movieId(), old.movieTitle(),
                old.provider(), old.source(), old.sourceRef(), old.origin(), null, null, old.failureReason(),
                databaseTime.minusNanos(1_000_000), old.status(), null, null, old.version());
        var current = new TransferFailureReviewRepository.FailureRow(old.kind(), old.recordId(), old.movieId(), old.movieTitle(),
                old.provider(), old.source(), old.sourceRef(), old.origin(), null, null, old.failureReason(),
                databaseTime, old.status(), null, null, "1:2026-12-20 01:02:01");
        when(repository.record("QUARK_TASK", 1L)).thenReturn(Optional.of(current));
        when(repository.failuresAfter(eq("QUARK_TASK"), eq(0L), anyInt())).thenReturn(List.of(current));
        service.captureSnapshot(old);
        service.refresh();
        assertEquals(1L, number(service.page(null, null, null, null, null, null, null, 1, 20).get("total")));
    }

    @Test
    void fusedStartupAndIncrementalDrainAvoidFullArchiveRescans() throws Exception {
        var initialArchive = archive();
        var classifier = new TransferFailureReviewClassifier();
        initialArchive.capture(classifier.classify(
                row("QUARK_TASK", 1, "1:v1", "persisted failure", 10), LocalDateTime.of(2026, 12, 20, 1, 2)));
        initialArchive.drain(10);

        var restartedArchive = spy(archive());
        var repository = repository();
        var service = service(repository, restartedArchive);
        service.refresh();
        service.captureSnapshot(row("QUARK_TASK", 2, "1:v1", "new failure", 11));
        service.refresh();

        var page = service.page(null, null, null, null, null, null, null, 1, 20);
        assertEquals(2L, number(page.get("total")));
        var summary = (Map<?, ?>) page.get("summary");
        assertEquals(2L, number(summary.get("eventCount")));
        assertEquals(2L, number(summary.get("distinctTransferTaskCount")));
        verify(restartedArchive, never()).visitEvents(any());
    }

    @Test
    void incrementalRefreshUsesPersistedWatermarkAfterInitialFullPass() {
        var repository = repository();
        when(repository.failuresAfter(anyString(), anyLong(), any(LocalDateTime.class), anyInt())).thenReturn(List.of());
        var archive = archive();
        var service = new TransferFailureReviewService(repository, new TransferFailureReviewClassifier(), archive, 900_000L, 24L);
        service.refresh();
        verify(repository).failuresAfter("QUARK_TASK", 0L, 250);
        verify(repository, never()).failuresAfter(eq("QUARK_TASK"), anyLong(), any(LocalDateTime.class), anyInt());
        assertNotNull(archive.persistedFullScanAt());
        assertNotNull(archive.persistedWatermarkAt());

        var restarted = new TransferFailureReviewService(repository, new TransferFailureReviewClassifier(), archive(), 900_000L, 24L);
        restarted.refresh();
        verify(repository).failuresAfter(eq("QUARK_TASK"), eq(0L), any(LocalDateTime.class), eq(250));
    }

    private TransferFailureReviewRepository repository() {
        var repository = mock(TransferFailureReviewRepository.class);
        when(repository.failuresAfter(anyString(), anyLong(), anyInt())).thenReturn(List.of());
        when(repository.currentStatuses(any())).thenReturn(Map.of());
        return repository;
    }
    private TransferFailureReviewArchive archive() { return new TransferFailureReviewArchive(new ObjectMapper(), temp.toString()); }
    private TransferFailureReviewService service(TransferFailureReviewRepository repository, TransferFailureReviewArchive archive) {
        return new TransferFailureReviewService(repository, new TransferFailureReviewClassifier(), archive, 900_000L);
    }
    private long number(Object value) { return ((Number) value).longValue(); }
    private TransferFailureReviewRepository.FailureRow row(String kind, long id, String version, String reason, int minute) {
        return new TransferFailureReviewRepository.FailureRow(kind, id, "movie_1", "片名", "QUARK", "GYING", "abc", "QQ_BOT",
                null, null, reason, LocalDateTime.of(2026, 12, 20, 1, minute), "FAILED", null, null, version);
    }
}
