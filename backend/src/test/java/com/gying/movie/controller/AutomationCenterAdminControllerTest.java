package com.gying.movie.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.gying.movie.service.impl.AccountHealthMonitorService;
import com.gying.movie.service.impl.AutomationCenterService;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class AutomationCenterAdminControllerTest {
    final AuthHelper auth = mock(AuthHelper.class);
    final AutomationCenterService center = mock(AutomationCenterService.class);
    final AccountHealthMonitorService health = mock(AccountHealthMonitorService.class);
    final com.gying.movie.service.impl.AutomationActionService actions = mock(com.gying.movie.service.impl.AutomationActionService.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AutomationCenterAdminController(auth, center, health, actions)).build();
    final String root = "/api/admin/automation";

    @Test void allEndpointsRequireAdminBeforeReadingAndDoNotAcceptWrites() throws Exception {
        when(auth.requireAdmin(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(auth.requireAdmin("member")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
        for (String path : List.of("/movies?q=m", "/overview", "/flow?movieId=m", "/gying-sync/job", "/events", "/events/SOCIAL_POST/5")) {
            mvc.perform(get(root + path)).andExpect(status().isUnauthorized());
            mvc.perform(get(root + path).header("Authorization", "member")).andExpect(status().isForbidden());
            mvc.perform(post(root + path)).andExpect(status().isMethodNotAllowed());
        }
        mvc.perform(post(root + "/action").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        mvc.perform(post(root + "/health/check")).andExpect(status().isUnauthorized());
        verifyNoInteractions(center, health, actions);
    }

    @Test void serializesReadOnlySnapshotAndFilteredEventDetails() throws Exception {
        Map<String,Object> item = Map.of("domain", "SOCIAL_POST", "recordId", 5, "retryEligible", false,
                "status", "UNKNOWN", "resourceLinkId", 10, "retryBlockedReason", "UNKNOWN_REQUIRES_REVIEW");
        when(center.overview(50, null, null)).thenReturn(Map.of("events", List.of(item)));
        when(health.snapshot()).thenReturn(Map.of("enabled", false));
        mvc.perform(get(root + "/overview").header("Authorization", "admin")).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK")).andExpect(jsonPath("$.data.health.enabled").value(false))
                .andExpect(jsonPath("$.data.events[0].recordId").value(5));
        when(center.events(3, "SOCIAL_POST", "UNKNOWN")).thenReturn(List.of(item));
        mvc.perform(get(root + "/events?limit=3&domain=SOCIAL_POST&status=UNKNOWN").header("Authorization","admin"))
                .andExpect(jsonPath("$.data[0].resourceLinkId").value(10));
        when(center.detail("SOCIAL_POST", 5L)).thenReturn(Map.of("record", item, "timeline", List.of(item)));
        mvc.perform(get(root + "/events/SOCIAL_POST/5").header("Authorization","admin"))
                .andExpect(jsonPath("$.data.record.retryEligible").value(false))
                .andExpect(jsonPath("$.data.timeline[0].retryBlockedReason").value("UNKNOWN_REQUIRES_REVIEW"));
        verify(auth, times(3)).requireAdmin("admin");
        verify(health).snapshot();
        verifyNoMoreInteractions(health);
    }
}
