package com.gying.movie.service.impl;

import com.gying.movie.service.ISysConfigService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MonitoringLogRetentionServiceTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-21T20:20:00Z"), ZONE);

    @Test
    void purgesAccessAndResourceOperationLogsInBoundedBatchesAndProtectsNinetyDayWindow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ISysConfigService sysConfig = mock(ISysConfigService.class);
        when(sysConfig.getConfigValue(MonitoringLogRetentionService.ACCESS_RETENTION_KEY, "30")).thenReturn("30");
        when(sysConfig.getConfigValue(MonitoringLogRetentionService.RESOURCE_OP_RETENTION_KEY, "90")).thenReturn("14");

        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        Timestamp accessCutoff = Timestamp.valueOf(now.minusDays(30));
        Timestamp resourceCutoff = Timestamp.valueOf(now.minusDays(90));

        when(jdbc.update(MonitoringLogRetentionService.DELETE_ACCESS_SQL, accessCutoff, 500))
                .thenReturn(500, 500, 120);
        when(jdbc.update(MonitoringLogRetentionService.DELETE_RESOURCE_OP_SQL, resourceCutoff, 500))
                .thenReturn(86);

        MonitoringLogRetentionService service = new MonitoringLogRetentionService(
                jdbc, sysConfig, FIXED_CLOCK, true, 500, 5);
        var result = service.purgeExpiredLogs();

        assertEquals(30, result.accessDays());
        assertEquals(1120, result.accessDeleted());
        assertEquals(90, result.resourceOpDays());
        assertEquals(86, result.resourceOpDeleted());
        verify(jdbc, times(3)).update(MonitoringLogRetentionService.DELETE_ACCESS_SQL, accessCutoff, 500);
        verify(jdbc, times(1)).update(MonitoringLogRetentionService.DELETE_RESOURCE_OP_SQL, resourceCutoff, 500);
    }

    @Test
    void capsBatchesPerRunAndContinuesSecondTableWhenFirstFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ISysConfigService sysConfig = mock(ISysConfigService.class);
        when(sysConfig.getConfigValue(MonitoringLogRetentionService.ACCESS_RETENTION_KEY, "30")).thenReturn("invalid");
        when(sysConfig.getConfigValue(MonitoringLogRetentionService.RESOURCE_OP_RETENTION_KEY, "90")).thenReturn("120");

        when(jdbc.update(eq(MonitoringLogRetentionService.DELETE_ACCESS_SQL), any(Timestamp.class), eq(200)))
                .thenThrow(new DataAccessResourceFailureException("transient outage"));
        when(jdbc.update(eq(MonitoringLogRetentionService.DELETE_RESOURCE_OP_SQL), any(Timestamp.class), eq(200)))
                .thenReturn(200, 200, 200);

        MonitoringLogRetentionService service = new MonitoringLogRetentionService(
                jdbc, sysConfig, FIXED_CLOCK, true, 200, 2);
        var result = service.purgeExpiredLogs();

        assertEquals(30, result.accessDays());
        assertEquals(0, result.accessDeleted());
        assertEquals(120, result.resourceOpDays());
        assertEquals(400, result.resourceOpDeleted());
        verify(jdbc, times(2)).update(eq(MonitoringLogRetentionService.DELETE_RESOURCE_OP_SQL), any(Timestamp.class), eq(200));
    }

    @Test
    void disabledRetentionSkipsConfigAndDatabaseWork() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ISysConfigService sysConfig = mock(ISysConfigService.class);
        MonitoringLogRetentionService service = new MonitoringLogRetentionService(
                jdbc, sysConfig, FIXED_CLOCK, false, 500, 5);

        var result = service.purgeExpiredLogs();
        assertEquals(0, result.accessDeleted());
        assertEquals(0, result.resourceOpDeleted());
        verifyNoInteractions(jdbc, sysConfig);
    }
}
