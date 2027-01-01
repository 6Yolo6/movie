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
    void invalidateAllDetachesOldLoadsAndPreventsStaleCacheWrites() throws Exception {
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
            assertEquals("fresh", cache.getOrCompute("movie-list", () -> "fresh"));
            release.countDown();
            assertEquals("stale", inflight.get(5, TimeUnit.SECONDS));
            assertEquals("fresh", cache.get("movie-list"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void invalidatingOneKeyDiscardsOnlyItsOwnQueuedRefresh() throws Exception {
        var cache = new BoundedTtlCache<String, String>(Duration.ofMillis(50), 16);
        List<Runnable> queued = new ArrayList<>();
        cache.put("home", "old-home");
        cache.put("series", "old-series");
        Thread.sleep(70);
        Duration window = Duration.ofSeconds(5);
        assertEquals("old-home", cache.getOrComputeAsyncRefresh("home", window, () -> "late-home", queued::add));
        assertEquals("old-series", cache.getOrComputeAsyncRefresh("series", window, () -> "new-series", queued::add));
        cache.invalidate("home");
        queued.forEach(Runnable::run);
        assertNull(cache.get("home"));
        assertEquals("new-series", cache.get("series"));
    }

    @Test
    void asyncRefreshServesStaleImmediatelyAndCoalescesBackgroundReload() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofMillis(30), 16);
        cache.put("home", "v1");
        Thread.sleep(45);

        AtomicInteger reloads = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            String first = cache.getOrComputeAsyncRefresh("home", Duration.ofSeconds(5), () -> {
                reloads.incrementAndGet();
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
                return "v2";
            }, pool);
            assertEquals("v1", first);
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            String second = cache.getOrComputeAsyncRefresh("home", Duration.ofSeconds(5), () -> {
                reloads.incrementAndGet();
                return "unexpected";
            }, pool);
            assertEquals("v1", second);
            release.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!"v2".equals(cache.get("home")) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals("v2", cache.get("home"));
            assertEquals(1, reloads.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void asyncRefreshFallsBackToSynchronousLoadAfterMaxStaleWindow() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofMillis(20), 16);
        cache.put("home", "expired");
        Thread.sleep(60);

        String reloaded = cache.getOrComputeAsyncRefresh("home", Duration.ofMillis(20), () -> "fresh", Runnable::run);
        assertEquals("fresh", reloaded);
        assertEquals("fresh", cache.get("home"));
    }

    @Test
    void purgeExpiredPreservesActiveSwrEntriesAndRemovesPastMaxStale() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofMillis(25), 16);
        cache.put("swr-key", "v1");
        Thread.sleep(45);

        assertNull(cache.peekFresh("swr-key"));
        assertEquals(0, cache.purgeExpired(Duration.ofSeconds(5)));
        assertEquals(1, cache.size());

        assertEquals(1, cache.purgeExpired(Duration.ofMillis(10)));
        assertEquals(0, cache.size());
    }

    @Test
    void purgeExpiredZeroArgRemovesExpiredEntriesAndKeepsFreshOnes() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(Duration.ofMillis(200), 16);
        cache.put("stale", "v1");
        Thread.sleep(230);
        cache.put("fresh", "v2");

        assertEquals(1, cache.purgeExpired());
        assertEquals(1, cache.size());
        assertNull(cache.get("stale"));
        assertEquals("v2", cache.get("fresh"));
    }
}
