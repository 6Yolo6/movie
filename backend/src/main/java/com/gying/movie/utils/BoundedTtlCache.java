package com.gying.movie.utils;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Lightweight bounded in-memory TTL cache with zero external dependencies. */
public final class BoundedTtlCache<K, V> {
    private record Entry<V>(V value, long expiresAtNanos) {
        boolean expired(long now) {
            return now >= expiresAtNanos;
        }
    }

    private final ConcurrentHashMap<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<K, CompletableFuture<V>> inflight = new ConcurrentHashMap<>();
    private final long ttlNanos;
    private final int maxSize;

    public BoundedTtlCache(Duration ttl, int maxSize) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("TTL must be positive");
        }
        if (maxSize < 1) {
            throw new IllegalArgumentException("maxSize must be positive");
        }
        this.ttlNanos = ttl.toNanos();
        this.maxSize = maxSize;
    }

    /** Read an existing snapshot without evicting data needed by stale-while-revalidate. */
    public V peekFresh(K key) {
        Entry<V> entry = key == null ? null : entries.get(key);
        return entry == null || entry.expired(System.nanoTime()) ? null : entry.value();
    }

    public V get(K key) {
        if (key == null) return null;
        Entry<V> entry = entries.get(key);
        if (entry == null) return null;
        if (entry.expired(System.nanoTime())) {
            entries.remove(key, entry);
            return null;
        }
        return entry.value();
    }

    public V getOrCompute(K key, Supplier<V> loader) {
        if (key == null) return loader.get();
        V existing = get(key);
        if (existing != null) return existing;
        CompletableFuture<V> created = new CompletableFuture<>();
        CompletableFuture<V> prior = inflight.putIfAbsent(key, created);
        if (prior == null) {
            try {
                V rechecked = get(key);
                if (rechecked != null) {
                    created.complete(rechecked);
                    return rechecked;
                }
                V computed = loader.get();
                putIfCurrent(key, created, computed);
                created.complete(computed);
                return computed;
            } catch (Throwable error) {
                created.completeExceptionally(error);
                if (error instanceof RuntimeException runtime) throw runtime;
                if (error instanceof Error err) throw err;
                throw new RuntimeException(error);
            } finally {
                inflight.remove(key, created);
            }
        }
        try {
            return prior.join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error err) throw err;
            throw error;
        }
    }

    /**
     * Stale-while-revalidate read: returns fresh entries immediately, serves recently expired entries
     * within {@code maxStale} while triggering at most one coalesced background refresh, and falls back
     * to synchronous single-flight loading on cold misses or expired entries past {@code maxStale}.
     */
    public V getOrComputeAsyncRefresh(K key, Duration maxStale, Supplier<V> loader, Executor executor) {
        if (key == null || maxStale == null || maxStale.isZero() || maxStale.isNegative() || executor == null) {
            return getOrCompute(key, loader);
        }
        Entry<V> entry = entries.get(key);
        if (entry == null) {
            return getOrCompute(key, loader);
        }
        long now = System.nanoTime();
        if (!entry.expired(now)) {
            return entry.value();
        }
        if ((now - entry.expiresAtNanos()) >= maxStale.toNanos()) {
            entries.remove(key, entry);
            return getOrCompute(key, loader);
        }
        CompletableFuture<V> created = new CompletableFuture<>();
        if (inflight.putIfAbsent(key, created) == null) {
            try {
                executor.execute(() -> {
                    try {
                        V computed = loader.get();
                        putIfCurrent(key, created, computed);
                        created.complete(computed);
                    } catch (Throwable error) {
                        created.completeExceptionally(error);
                    } finally {
                        inflight.remove(key, created);
                    }
                });
            } catch (RuntimeException rejected) {
                inflight.remove(key, created);
                created.completeExceptionally(rejected);
            }
        }
        return entry.value();
    }

    public void put(K key, V value) {
        if (key == null || value == null) return;
        long now = System.nanoTime();
        if (entries.size() >= maxSize && !entries.containsKey(key)) {
            evict(now);
        }
        entries.put(key, new Entry<>(value, now + ttlNanos));
    }

    // An invalidation detaches the old load. Its original callers can still finish, but later
    // readers must not join it or let it replace a newer entry. Loaders run outside this lock.
    private synchronized void putIfCurrent(K key, CompletableFuture<V> load, V value) {
        if (inflight.get(key) == load) put(key, value);
    }

    public synchronized void invalidate(K key) {
        if (key != null) {
            entries.remove(key);
            inflight.remove(key);
        }
    }

    public synchronized void invalidateAll() {
        entries.clear();
        inflight.clear();
    }

    public int size() {
        return entries.size();
    }

    public int purgeExpired() {
        return purgeExpired(Duration.ZERO);
    }

    public int purgeExpired(Duration maxStale) {
        long maxStaleNanos = (maxStale == null || maxStale.isNegative()) ? 0L : maxStale.toNanos();
        long now = System.nanoTime();
        int removed = 0;
        for (Map.Entry<K, Entry<V>> item : entries.entrySet()) {
            Entry<V> entry = item.getValue();
            if (entry != null && (now - entry.expiresAtNanos()) >= maxStaleNanos) {
                if (entries.remove(item.getKey(), entry)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private void evict(long now) {
        Iterator<Map.Entry<K, Entry<V>>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<K, Entry<V>> item = iterator.next();
            if (item.getValue().expired(now)) {
                iterator.remove();
            }
        }
        if (entries.size() >= maxSize) {
            int toDrop = Math.max(1, maxSize / 4);
            Iterator<K> keys = entries.keySet().iterator();
            while (keys.hasNext() && toDrop-- > 0) {
                keys.next();
                keys.remove();
            }
        }
    }
}
