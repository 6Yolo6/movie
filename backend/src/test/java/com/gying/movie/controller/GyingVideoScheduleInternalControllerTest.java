package com.gying.movie.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.dto.GyingWeeklyTransferSchedule;
import com.gying.movie.service.impl.GyingWeeklyTransferSettings;
import com.gying.movie.utils.InternalAuthHelper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class GyingVideoScheduleInternalControllerTest {
    private final InternalAuthHelper auth = new InternalAuthHelper();
    private final GyingWeeklyTransferSettings settings = mock(GyingWeeklyTransferSettings.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new GyingVideoScheduleInternalController(auth, settings)).build();
    private static final String PATH = "/api/internal/resource-hub/gying-video-schedules";

    @Test void missingOrIncorrectTokenCannotReadOrUpdateSchedules() throws Exception {
        ReflectionTestUtils.setField(auth, "internalToken", "test-internal-token");
        for (String token : List.of("", "wrong-token")) {
            mvc.perform(get(PATH).header("X-Internal-Token", token)).andExpect(status().isUnauthorized());
            mvc.perform(put(PATH).header("X-Internal-Token", token).contentType(MediaType.APPLICATION_JSON)
                    .content("[]")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(settings);
    }

    @Test void unconfiguredInternalTokenFailsClosed() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(settings);
    }

    @Test void trustedUpdateUsesExistingValidatedSettingsAndReturnsPersistedState() throws Exception {
        ReflectionTestUtils.setField(auth, "internalToken", "test-internal-token");
        var requested = List.of("mv", "tv", "ac").stream().map(type -> {
            var schedule = new GyingWeeklyTransferSchedule();
            schedule.setTypeCode(type);
            return schedule;
        }).toList();
        when(settings.get()).thenReturn(requested);
        mvc.perform(put(PATH).header("X-Internal-Token", "test-internal-token")
                .contentType(MediaType.APPLICATION_JSON).content(new ObjectMapper().writeValueAsString(requested)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].intervalDays").value(1));
        verify(settings).update(requested);
        verify(settings).get();
    }

    @Test void invalidSchedulesAreRejectedByTheExistingValidator() throws Exception {
        ReflectionTestUtils.setField(auth, "internalToken", "test-internal-token");
        doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST))
                .when(settings).update(any());
        mvc.perform(put(PATH).header("X-Internal-Token", "test-internal-token")
                .contentType(MediaType.APPLICATION_JSON).content("[]")).andExpect(status().isBadRequest());
        verify(settings, never()).get();
    }
}
