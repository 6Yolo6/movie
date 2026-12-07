package com.gying.movie.service.impl;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** A permanent exact-case alias; aliases are flattened in the merge transaction. */
@Service
public class MovieMergeAliasResolver {
    private static final long CACHE_TTL_NANOS = 60_000_000_000L;
    private final JdbcTemplate jdbc;
    private volatile Map<String, String> cache;
    private volatile long loadedAtNanos;

    public MovieMergeAliasResolver(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public String resolve(String id) {
        if (id == null) return null;
        Map<String, String> snapshot = snapshot();
        return snapshot.getOrDefault(id, id);
    }

    public void invalidate() {
        cache = null;
        loadedAtNanos = 0L;
    }

    private Map<String, String> snapshot() {
        Map<String, String> current = cache;
        long now = System.nanoTime();
        if (current != null && (now - loadedAtNanos) < CACHE_TTL_NANOS) {
            return current;
        }
        synchronized (this) {
            current = cache;
            now = System.nanoTime();
            if (current != null && (now - loadedAtNanos) < CACHE_TTL_NANOS) {
                return current;
            }
            Map<String, String> next = new HashMap<>();
            jdbc.query("SELECT source_movie_id, canonical_movie_id FROM movie_merge_alias", rs -> {
                String source = rs.getString(1);
                String target = rs.getString(2);
                if (source != null && target != null) {
                    next.put(source, target);
                }
            });
            Map<String, String> frozen = Collections.unmodifiableMap(next);
            cache = frozen;
            loadedAtNanos = System.nanoTime();
            return frozen;
        }
    }
}
