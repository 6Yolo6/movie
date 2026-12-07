package com.gying.movie.utils;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Lightweight bounded in-memory TTL cache with zero external dependencies. */
public final class BoundedTtlCache<K, V> {
    private record Entry<V>(V value, long expiresAtNanos) {
        boolean expired(long now) {
            return now >= expiresAtNanos;
        }
    }

    private final ConcurrentHashMap<K, Entry<V>> entries = new ConcurrentHashMap<>();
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
        V existing = get(key);
        if (existing != null) return existing;
        V computed = loader.get();
        if (computed != null) {
            put(key, computed);
        }
        return computed;
    }

    public void put(K key, V value) {
        if (key == null || value == null) return;
        long now = System.nanoTime();
        if (entries.size() >= maxSize && !entries.containsKey(key)) {
            evict(now);
        }
        entries.put(key, new Entry<>(value, now + ttlNanos));
    }

    public void invalidate(K key) {
        if (key != null) entries.remove(key);
    }

    public void invalidateAll() {
        entries.clear();
    }

    public int size() {
        return entries.size();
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
