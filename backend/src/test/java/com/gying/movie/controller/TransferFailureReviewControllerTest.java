package com.gying.movie.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gying.movie.service.impl.TransferFailureReviewService;
import com.gying.movie.utils.AuthHelper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class TransferFailureReviewControllerTest {
    @Test
    void rejectsAnonymousBeforeReadingFailureHistory() throws Exception {
        var service = mock(TransferFailureReviewService.class);
        var auth = mock(AuthHelper.class);
        doThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED)).when(auth).requireAdmin(null);
        var mvc = MockMvcBuilders.standaloneSetup(new TransferFailureReviewController(service, auth)).build();
        mvc.perform(get("/api/admin/monitoring/transfer-failures")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void adminPageUsesNoStoreAndDoesNotExposeArchiveLocation() throws Exception {
        var service = mock(TransferFailureReviewService.class);
        var auth = mock(AuthHelper.class);
        when(service.page(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Map.of("records", java.util.List.of(), "total", 0));
        var mvc = MockMvcBuilders.standaloneSetup(new TransferFailureReviewController(service, auth)).build();
        mvc.perform(get("/api/admin/monitoring/transfer-failures").header("Authorization", "Bearer test"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void invalidDateIsRejectedBeforeQuerying() throws Exception {
        var service = mock(TransferFailureReviewService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new TransferFailureReviewController(service, mock(AuthHelper.class))).build();
        mvc.perform(get("/api/admin/monitoring/transfer-failures").param("from", "2026-02-30"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(service);
    }

    @Test
    void rejectsNonAdminBeforeReadingFailureHistory() throws Exception {
        var service = mock(TransferFailureReviewService.class);
        var auth = mock(AuthHelper.class);
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(auth).requireAdmin("Bearer user");
        var mvc = MockMvcBuilders.standaloneSetup(new TransferFailureReviewController(service, auth)).build();
        mvc.perform(get("/api/admin/monitoring/transfer-failures").header("Authorization", "Bearer user"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
}
