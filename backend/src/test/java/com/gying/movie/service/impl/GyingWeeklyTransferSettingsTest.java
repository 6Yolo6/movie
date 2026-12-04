package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.entity.SysConfig;
import com.gying.movie.service.ISysConfigService;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class GyingWeeklyTransferSettingsTest {
    private final ISysConfigService configs = mock(ISysConfigService.class);
    private SysConfig stored;
    private final ObjectMapper mapper = new ObjectMapper();
    private final GyingWeeklyTransferSettings settings = new GyingWeeklyTransferSettings(configs, mapper);
    GyingWeeklyTransferSettingsTest() {
        when(configs.getOne(any())).thenAnswer(call -> stored);
        when(configs.save(any())).thenAnswer(call -> { stored = call.getArgument(0); assertTrue(stored.getConfigValue().length() <= 500); stored.setId(1L); return true; });
        when(configs.updateById(any())).thenAnswer(call -> { stored = call.getArgument(0); assertTrue(stored.getConfigValue().length() <= 500); return true; });
    }
    @Test void defaultsAreThreeDailyPlansAndDoNotRunImmediately() {
        var all = settings.get(); assertEquals(3, all.size());
        for (var s : all) {
            assertTrue(s.isEnabled()); assertEquals(1, s.getIntervalDays()); assertEquals(5, s.getMaxItems());
            assertTrue(LocalDateTime.parse(s.getNextRunAt()).isAfter(LocalDateTime.now().plusHours(23)));
        }
        assertNull(settings.claimDue());
    }
    @Test void claimIsPersistedBeforeExecutionAndSurvivesServiceRestart() throws Exception {
        var all = settings.get(); all.get(1).setNextRunAt(LocalDateTime.now().minusMinutes(1).toString());
        stored.setConfigValue(mapper.writeValueAsString(all));
        assertEquals("tv", settings.claimDue().getTypeCode());
        assertNull(new GyingWeeklyTransferSettings(configs, mapper).claimDue());
        settings.finished("tv", "FAILED", 9L);
        assertNull(settings.claimDue());
        assertEquals("FAILED", settings.get().get(1).getLastStatus());
    }
    @Test void frequencyAndEnableChangesWaitFullIntervalAndIgnoreInjectedRuntimeFields() {
        var requested = settings.get(); requested.get(0).setIntervalDays(14);
        requested.get(0).setNextRunAt("2000-01-01T00:00:00"); requested.get(0).setLastStatus("SUCCEEDED");
        requested.get(1).setEnabled(false);
        settings.update(requested);
        var actual = settings.get();
        assertTrue(LocalDateTime.parse(actual.get(0).getNextRunAt()).isAfter(LocalDateTime.now().plusDays(13)));
        assertEquals("NOT_STARTED", actual.get(0).getLastStatus()); assertFalse(actual.get(1).isEnabled());
        assertNull(settings.claimDue());
    }
    @Test void invalidConfigDoesNotWriteAndCorruptPersistenceFailsClosed() {
        var all = settings.get(); String original = stored.getConfigValue();
        all.get(0).setIntervalDays(0);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> settings.update(all));
        assertEquals(original, stored.getConfigValue());
        stored.setConfigValue("bad-json");
        assertThrows(IllegalStateException.class, settings::claimDue);
    }
    @Test void disabledChartIsNotClaimedEvenWhenDue() throws Exception {
        var all = settings.get(); all.get(0).setEnabled(false); all.get(0).setNextRunAt("2000-01-01T00:00:00");
        stored.setConfigValue(mapper.writeValueAsString(all)); assertNull(settings.claimDue());
    }
    @Test void rejectsDuplicateChartsAndOversizedBatches() {
        var all = settings.get(); all.get(0).setMaxItems(21);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> settings.validate(all));
        all.get(0).setMaxItems(5); all.get(0).setTypeCode("tv");
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> settings.validate(all));
    }
    @Test void nullScheduleEntryIsAValidationError() {
        var requested = new java.util.ArrayList<>(settings.get()); requested.set(0, null);
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> settings.validate(requested));
    }
    @Test void failedClaimPersistenceStopsExecution() throws Exception {
        var all = settings.get(); all.get(0).setNextRunAt("2000-01-01T00:00:00");
        stored.setConfigValue(mapper.writeValueAsString(all));
        doReturn(false).when(configs).updateById(any());
        assertThrows(IllegalStateException.class, settings::claimDue);
    }
    @Test void changingOnlyBatchSizePreservesNextRunTime() {
        var all = settings.get(); String scheduled = all.get(0).getNextRunAt();
        all.get(0).setMaxItems(2); settings.update(all);
        assertEquals(scheduled, settings.get().get(0).getNextRunAt());
    }
    @Test void existingWeeklyPlansCanBeChangedToDailyWithoutLosingAuditOrReplaying() throws Exception {
        var all = settings.get();
        for (var schedule : all) {
            schedule.setIntervalDays(7);
            schedule.setNextRunAt(LocalDateTime.now().plusDays(3).toString());
            schedule.setLastRunAt("2026-11-30T00:40:00");
            schedule.setLastStatus("FAILED");
            schedule.setLastTaskId(18604L);
        }
        all.get(2).setEnabled(false);
        stored.setConfigValue(mapper.writeValueAsString(all));
        var requested = settings.get();
        requested.forEach(schedule -> schedule.setIntervalDays(1));
        settings.update(requested);
        var updated = new GyingWeeklyTransferSettings(configs, mapper).get();
        for (var schedule : updated) {
            assertEquals(1, schedule.getIntervalDays());
            assertTrue(LocalDateTime.parse(schedule.getNextRunAt()).isAfter(LocalDateTime.now().plusHours(23)));
            assertTrue(LocalDateTime.parse(schedule.getNextRunAt()).isBefore(LocalDateTime.now().plusDays(1).plusMinutes(1)));
            assertEquals("FAILED", schedule.getLastStatus());
            assertEquals(18604L, schedule.getLastTaskId());
        }
        assertFalse(updated.get(2).isEnabled());
        assertNull(settings.claimDue());
    }
    @Test void allRuntimeFieldsFitProductionVarchar500AndSurviveReload() throws Exception {
        var all = settings.get();
        for (var schedule : all) {
            schedule.setNextRunAt("2026-10-12T11:42:56.123456789");
            schedule.setLastRunAt("2026-10-05T11:42:56.123456789");
            schedule.setLastStatus("SUCCEEDED"); schedule.setLastTaskId(Long.MAX_VALUE);
            schedule.setIntervalDays(365); schedule.setMaxItems(20);
        }
        // Existing descriptive JSON is read, then transparently compacted on the next write.
        stored.setConfigValue(mapper.writeValueAsString(all));
        settings.finished("mv", "SUCCEEDED", Long.MAX_VALUE);
        assertTrue(stored.getConfigValue().length() <= 500);
        assertEquals(1, mapper.readTree(stored.getConfigValue()).path("v").asInt());
        var restored = new GyingWeeklyTransferSettings(configs, mapper).get();
        assertEquals(all, restored);
        assertTrue(mapper.writeValueAsString(restored).contains("intervalDays"));
    }
    @Test void malformedCompactVersionFailsClosed() {
        settings.get(); stored.setConfigValue("{\"v\":2,\"s\":[]}");
        assertThrows(IllegalStateException.class, settings::claimDue);
    }
}
