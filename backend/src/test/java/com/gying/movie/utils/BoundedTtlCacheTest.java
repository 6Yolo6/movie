package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BoundedTtlCacheTest {

    @Test
    void singleFlightCoalescesConcurrentMissesForSameKey() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofSeconds(30), 16);
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                futures.add(pool.submit(() -> cache.getOrCompute("same-key", () -> {
                    loads.incrementAndGet();
                    entered.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(interrupted);
                    }
                    return "value-1";
                })));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Thread.sleep(50);
            release.countDown();
            for (Future<String> future : futures) {
                assertEquals("value-1", future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loads.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void distinctKeysLoadConcurrentlyWithoutBlockingEachOther() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofSeconds(30), 16);
        CountDownLatch bothEntered = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> cache.getOrCompute("key-a", () -> {
                bothEntered.countDown();
                try {
                    assertTrue(bothEntered.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "A";
            }));
            Future<String> second = pool.submit(() -> cache.getOrCompute("key-b", () -> {
                bothEntered.countDown();
                try {
                    assertTrue(bothEntered.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "B";
            }));
            assertEquals("A", first.get(5, TimeUnit.SECONDS));
            assertEquals("B", second.get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failingLoaderPropagatesAndDoesNotPoisonCache() {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofSeconds(30), 16);
        assertThrows(IllegalStateException.class, () -> cache.getOrCompute("flaky", () -> {
            throw new IllegalStateException("boom");
        }));
        assertNull(cache.get("flaky"));
        assertEquals("recovered", cache.getOrCompute("flaky", () -> "recovered"));
    }

    @Test
    void invalidationDuringInflightLoadPreventsStaleCacheWrite() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofSeconds(30), 16);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> inflight = pool.submit(() -> cache.getOrCompute("movie-list", () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "stale";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cache.invalidateAll();
            release.countDown();
            assertEquals("stale", inflight.get(5, TimeUnit.SECONDS));
            assertNull(cache.get("movie-list"));
        } finally {
            pool.shutdownNow();
        }
    }
}
