package com.gying.movie.utils;

import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded daemon executor for coalesced stale-while-revalidate background cache refreshes.
 * Scales down to 0 threads when idle so it adds zero steady-state thread overhead.
 */
public final class BackgroundRefreshExecutor {
    private static final AtomicInteger THREAD_ID = new AtomicInteger(1);
    private static final ThreadPoolExecutor EXECUTOR = create();

    private BackgroundRefreshExecutor() {
    }

    private static ThreadPoolExecutor create() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2,
                2,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                runnable -> {
                    Thread thread = new Thread(runnable, "gying-cache-refresh-" + THREAD_ID.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static Executor shared() {
        return EXECUTOR;
    }
}
