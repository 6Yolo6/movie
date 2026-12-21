package com.gying.movie.service.impl;

import com.gying.movie.service.ISysConfigService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MonitoringLogRetentionService {
    private static final Logger log = LoggerFactory.getLogger(MonitoringLogRetentionService.class);
    static final String ACCESS_RETENTION_KEY = "monitoring.access_log.retention_days";
    static final String RESOURCE_OP_RETENTION_KEY = "monitoring.resource_operation_log.retention_days";
    static final int DEFAULT_ACCESS_RETENTION_DAYS = 30;
    static final int MIN_ACCESS_RETENTION_DAYS = 7;
    static final int DEFAULT_RESOURCE_OP_RETENTION_DAYS = 90;
    static final int MIN_RESOURCE_OP_RETENTION_DAYS = 90;
    static final int MAX_RETENTION_DAYS = 3650;
    static final String DELETE_ACCESS_SQL =
            "DELETE FROM site_access_log WHERE created_at < ? ORDER BY created_at ASC LIMIT ?";
    static final String DELETE_RESOURCE_OP_SQL =
            "DELETE FROM resource_operation_log WHERE created_at < ? ORDER BY created_at ASC LIMIT ?";

    private final JdbcTemplate jdbc;
    private final ISysConfigService sysConfigService;
    private final Clock clock;
    private final boolean enabled;
    private final int batchSize;
    private final int maxBatchesPerRun;

    @Autowired
    public MonitoringLogRetentionService(
            JdbcTemplate jdbc,
            ISysConfigService sysConfigService,
            @Value("${app.monitoring.retention-enabled:true}") boolean enabled,
            @Value("${app.monitoring.retention-batch-size:2000}") int batchSize,
            @Value("${app.monitoring.retention-max-batches:20}") int maxBatchesPerRun) {
        this(jdbc, sysConfigService, Clock.systemDefaultZone(), enabled, batchSize, maxBatchesPerRun);
    }

    MonitoringLogRetentionService(
            JdbcTemplate jdbc,
            ISysConfigService sysConfigService,
            Clock clock,
            boolean enabled,
            int batchSize,
            int maxBatchesPerRun) {
        this.jdbc = jdbc;
        this.sysConfigService = sysConfigService;
        this.clock = clock;
        this.enabled = enabled;
        this.batchSize = Math.max(100, Math.min(batchSize, 10000));
        this.maxBatchesPerRun = Math.max(1, Math.min(maxBatchesPerRun, 200));
    }

    public record RetentionResult(int accessDays, int accessDeleted, int resourceOpDays, int resourceOpDeleted) { }

    @Scheduled(cron = "${app.monitoring.retention-cron:0 20 4 * * *}", zone = "Asia/Shanghai")
    public RetentionResult purgeExpiredLogs() {
        if (!enabled) {
            return new RetentionResult(0, 0, 0, 0);
        }
        int accessDays = resolveRetentionDays(ACCESS_RETENTION_KEY, DEFAULT_ACCESS_RETENTION_DAYS, MIN_ACCESS_RETENTION_DAYS);
        int resourceOpDays = resolveRetentionDays(
                RESOURCE_OP_RETENTION_KEY, DEFAULT_RESOURCE_OP_RETENTION_DAYS, MIN_RESOURCE_OP_RETENTION_DAYS);
        LocalDateTime now = LocalDateTime.now(clock);
        int accessDeleted = purgeTable("site_access_log", DELETE_ACCESS_SQL, now.minusDays(accessDays));
        int resourceOpDeleted = purgeTable(
                "resource_operation_log", DELETE_RESOURCE_OP_SQL, now.minusDays(resourceOpDays));
        if (accessDeleted > 0 || resourceOpDeleted > 0) {
            log.info("Monitoring log retention pruned access={} (days={}) resourceOp={} (days={})",
                    accessDeleted, accessDays, resourceOpDeleted, resourceOpDays);
        }
        return new RetentionResult(accessDays, accessDeleted, resourceOpDays, resourceOpDeleted);
    }

    int resolveRetentionDays(String configKey, int defaultDays, int minDays) {
        if (sysConfigService == null) {
            return Math.max(defaultDays, minDays);
        }
        try {
            String raw = sysConfigService.getConfigValue(configKey, Integer.toString(defaultDays));
            if (raw == null || raw.isBlank()) {
                return Math.max(defaultDays, minDays);
            }
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(minDays, Math.min(parsed, MAX_RETENTION_DAYS));
        } catch (RuntimeException error) {
            log.warn("Invalid retention config key={}, falling back to default={}", configKey, defaultDays);
            return Math.max(defaultDays, minDays);
        }
    }

    private int purgeTable(String tableName, String sql, LocalDateTime cutoff) {
        int totalDeleted = 0;
        Timestamp cutoffTimestamp = Timestamp.valueOf(cutoff);
        try {
            for (int batch = 0; batch < maxBatchesPerRun; batch++) {
                int deleted = jdbc.update(sql, cutoffTimestamp, batchSize);
                if (deleted <= 0) {
                    break;
                }
                totalDeleted += deleted;
                if (deleted < batchSize) {
                    break;
                }
            }
        } catch (RuntimeException error) {
            log.warn("Monitoring log retention failed for table={} type={}", tableName, error.getClass().getSimpleName());
        }
        return totalDeleted;
    }
}
