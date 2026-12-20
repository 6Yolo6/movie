package com.gying.movie.service.impl;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Spring's shared scheduler only submits work; census IO runs on its own bounded single worker. */
@Component
public class TransferFailureReviewScheduler {
    private final TransferFailureReviewService service;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "gying-transfer-failure-review");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    public TransferFailureReviewScheduler(TransferFailureReviewService service) { this.service = service; }

    @PostConstruct
    public void start() { executor.schedule(this::submit, 60, TimeUnit.SECONDS); }

    @Scheduled(fixedDelayString = "${resource-failure-review.scan-delay-ms:900000}",
            initialDelayString = "${resource-failure-review.scan-delay-ms:900000}")
    public void submit() {
        if (closed || !running.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                boolean more = false;
                try { more = service.refresh(); }
                finally {
                    running.set(false);
                    if (more && !closed) executor.schedule(this::submit, 1, TimeUnit.SECONDS);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { running.set(false); }
    }

    @PreDestroy
    public void close() {
        closed = true;
        executor.shutdown();
        try { if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch (InterruptedException interrupted) { executor.shutdownNow(); Thread.currentThread().interrupt(); }
    }
}
