package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.SysConfig;
import com.gying.movie.mapper.SysConfigMapper;
import com.gying.movie.service.ISysConfigService;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class SysConfigServiceImpl extends ServiceImpl<SysConfigMapper, SysConfig> implements ISysConfigService {
    private static final long CACHE_TTL_NANOS = 30_000_000_000L;
    private volatile Map<String, String> cachedValues;
    private volatile long loadedAtNanos;

    @Override
    public Map<String, String> getAllConfigValues() {
        Map<String, String> current = cachedValues;
        long now = System.nanoTime();
        if (current != null && (now - loadedAtNanos) < CACHE_TTL_NANOS) {
            return current;
        }
        synchronized (this) {
            current = cachedValues;
            now = System.nanoTime();
            if (current != null && (now - loadedAtNanos) < CACHE_TTL_NANOS) {
                return current;
            }
            List<SysConfig> rows = super.list();
            Map<String, String> next = new HashMap<>(Math.max(32, rows.size() * 2));
            for (SysConfig row : rows) {
                if (row != null && row.getConfigKey() != null) {
                    next.put(row.getConfigKey(), row.getConfigValue());
                }
            }
            Map<String, String> frozen = Collections.unmodifiableMap(next);
            cachedValues = frozen;
            loadedAtNanos = System.nanoTime();
            return frozen;
        }
    }

    private void invalidateCache() {
        cachedValues = null;
        loadedAtNanos = 0L;
    }

    @Override
    public String getConfigValue(String key, String defaultValue) {
        if (key == null) return defaultValue;
        Map<String, String> snapshot = getAllConfigValues();
        return snapshot.containsKey(key) ? snapshot.get(key) : defaultValue;
    }

    @Override
    public boolean updateConfig(String key, String value) {
        SysConfig config = getOne(new QueryWrapper<SysConfig>().eq("config_key", key));
        if (config != null) {
            config.setConfigValue(value);
            config.setUpdatedAt(LocalDateTime.now());
            boolean updated = updateById(config);
            invalidateCache();
            return updated;
        }
        SysConfig created = new SysConfig();
        created.setConfigKey(key);
        created.setConfigValue(value);
        created.setDescription("运行时配置");
        created.setCreatedAt(LocalDateTime.now());
        created.setUpdatedAt(LocalDateTime.now());
        boolean saved = save(created);
        invalidateCache();
        return saved;
    }

    @Override
    public boolean save(SysConfig entity) {
        boolean saved = super.save(entity);
        if (saved) invalidateCache();
        return saved;
    }

    @Override
    public boolean updateById(SysConfig entity) {
        boolean updated = super.updateById(entity);
        if (updated) invalidateCache();
        return updated;
    }

    @Override
    public boolean removeById(Serializable id) {
        boolean removed = super.removeById(id);
        if (removed) invalidateCache();
        return removed;
    }
}
