package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TransferFailureReviewSchedulerTest {
    @Test
    void submitsWithoutBlockingTheSharedSchedulerOrQueueingRepeatedScans() throws Exception {
        var service = mock(TransferFailureReviewService.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        when(service.refresh()).thenAnswer(invocation -> {
            started.countDown();
            try { assertTrue(release.await(3, TimeUnit.SECONDS)); return false; }
            finally { finished.countDown(); }
        });
        var scheduler = new TransferFailureReviewScheduler(service);
        try {
            scheduler.submit();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            // The work is still waiting; submit already returned to the caller.
            assertTrue(finished.getCount() == 1);
            scheduler.submit(); scheduler.submit();
            release.countDown();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
        } finally { release.countDown(); scheduler.close(); }
        verify(service, times(1)).refresh();
    }
}
