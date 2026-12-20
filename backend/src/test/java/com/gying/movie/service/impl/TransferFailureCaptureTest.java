package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.QqBotSearchLog;
import com.gying.movie.mapper.QuarkTransferTaskMapper;
import com.gying.movie.mapper.QqBotSearchLogMapper;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class TransferFailureCaptureTest {
    @AfterEach
    void clearTransactionContext() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void committedFailureSnapshotSurvivesAConcurrentRetryBeforeTheCallback() {
        TransferFailureReviewService review = mock(TransferFailureReviewService.class);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        QuarkTransferTaskMapper mapper = mock(QuarkTransferTaskMapper.class);
        QuarkTransferTaskServiceImpl service = new QuarkTransferTaskServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        service.configureFailureReview(review);
        QuarkTransferTask task = task();
        when(mapper.updateById(task)).thenReturn(1);
        assertTrue(service.updateById(task));
        task.setStatus("SUCCEEDED"); task.setLastError(null);
        verifyNoInteractions(review);
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) synchronization.afterCommit();
        ArgumentCaptor<TransferFailureReviewRepository.FailureRow> captured = ArgumentCaptor.forClass(TransferFailureReviewRepository.FailureRow.class);
        verify(review).captureSnapshot(captured.capture());
        assertEquals("directory inventory unavailable", captured.getValue().failureReason());
        assertEquals("FAILED", captured.getValue().status());
    }

    @Test
    void rolledBackTransactionNeverCreatesAnArchivedFailure() {
        TransferFailureReviewService review = mock(TransferFailureReviewService.class);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransferFailureCapture.afterWrite(review, snapshot());
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations())
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        verifyNoInteractions(review);
    }

    @Test
    void telemetryStorageFailureDoesNotChangeThePersistenceResult() {
        TransferFailureReviewService review = mock(TransferFailureReviewService.class);
        doThrow(new IllegalStateException("storage unavailable")).when(review).captureSnapshot(any());
        QuarkTransferTaskMapper mapper = mock(QuarkTransferTaskMapper.class);
        QuarkTransferTaskServiceImpl service = new QuarkTransferTaskServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        service.configureFailureReview(review);
        QuarkTransferTask task = task();
        when(mapper.updateById(task)).thenReturn(1);
        assertTrue(service.updateById(task));
        verify(review).captureSnapshot(any());
    }

    @Test
    void unsuccessfulDatabaseWriteDoesNotArchiveAnUnpersistedEvent() {
        TransferFailureReviewService review = mock(TransferFailureReviewService.class);
        QuarkTransferTaskMapper mapper = mock(QuarkTransferTaskMapper.class);
        QuarkTransferTaskServiceImpl service = new QuarkTransferTaskServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        service.configureFailureReview(review);
        QuarkTransferTask task = task();
        when(mapper.updateById(task)).thenReturn(0);
        assertFalse(service.updateById(task));
        verifyNoInteractions(review);
    }

    @Test
    void qqInternalFallbackDiagnosticIsCapturedWithoutCopyingTheReply() {
        TransferFailureReviewService review = mock(TransferFailureReviewService.class);
        QqBotSearchLogMapper mapper = mock(QqBotSearchLogMapper.class);
        QqBotSearchLogServiceImpl service = new QqBotSearchLogServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        service.configureFailureReview(review);
        QqBotSearchLog item = new QqBotSearchLog();
        item.setId(51L); item.setStatus("ORIGINAL_LINK"); item.setFailureReason("provider request timed out");
        item.setReplyPreview("private reply must stay outside telemetry");
        item.setCreatedAt(LocalDateTime.of(2026, 12, 20, 1, 2));
        when(mapper.insert(item)).thenReturn(1);
        assertTrue(service.save(item));
        ArgumentCaptor<TransferFailureReviewRepository.FailureRow> captured = ArgumentCaptor.forClass(TransferFailureReviewRepository.FailureRow.class);
        verify(review).captureSnapshot(captured.capture());
        assertEquals("QQ_SEARCH", captured.getValue().kind());
        assertFalse(captured.getValue().toString().contains("private reply"));
    }

    @Test
    void payloadOnlyContributesTheKnownOriginToTheSnapshot() {
        var captured = TransferFailureCapture.snapshot("QUARK_TASK", 42L, "movie_1", "FAILED", "failure",
                LocalDateTime.of(2026, 12, 20, 1, 2), 1,
                "{\"cookie\":\"private-cookie\",\"origin\":\"GYING_WEEKLY_ONE_SHOT\"}", null, null, null);
        assertEquals("GYING_WEEKLY_ONE_SHOT", captured.origin());
        assertFalse(captured.toString().contains("private-cookie"));
    }

    @Test
    void recoveredRecordWithAStaleErrorDoesNotCreateAnotherFailure() {
        for (String status : new String[]{"SUCCEEDED", "SAVED", "PUBLISHED", "CANCELED"})
            assertFalse(TransferFailureCapture.eligible(status, "old error"));
        assertTrue(TransferFailureCapture.eligible("FAILED", null));
        assertTrue(TransferFailureCapture.eligible("WAITING_SHARE", "verification request failed"));
        assertFalse(TransferFailureCapture.eligible("PENDING", null));
        assertDoesNotThrow(() -> TransferFailureCapture.afterWrite(null, snapshot()));
    }

    private QuarkTransferTask task() {
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(42L); task.setMovieId("movie_1"); task.setStatus("FAILED"); task.setAttempts(1);
        task.setUpdatedAt(LocalDateTime.of(2026, 12, 20, 1, 2));
        task.setLastError("directory inventory unavailable");
        return task;
    }
    private TransferFailureReviewRepository.FailureRow snapshot() {
        QuarkTransferTask task = task();
        return TransferFailureCapture.snapshot("QUARK_TASK", task.getId(), task.getMovieId(), task.getStatus(),
                task.getLastError(), task.getUpdatedAt(), task.getAttempts(), null, null, null, null);
    }
}
