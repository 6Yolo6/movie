package com.gying.movie.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.service.impl.AiModelSettingsService;
import com.gying.movie.utils.AiBridgeAuth;
import com.gying.movie.utils.AuthHelper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiModelSettingsControllerTest {
    @Test void bothAdminReadsAndWritesRequireAdministratorBeforeAccessingSettings() {
        var settings = mock(AiModelSettingsService.class); var auth = mock(AuthHelper.class);
        when(auth.requireAdmin(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var controller = new AiModelSettingsController(settings, auth, mock(AiBridgeAuth.class));
        assertThrows(ResponseStatusException.class, () -> controller.view(null));
        assertThrows(ResponseStatusException.class, () -> controller.save(null, new ObjectMapper().createObjectNode()));
        verifyNoInteractions(settings);
    }
    @Test void credentialBearingSynchronizationRequiresTheExistingBridgeAuthentication() {
        var settings = mock(AiModelSettingsService.class); var bridge = mock(AiBridgeAuth.class);
        doThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED)).when(bridge).require(null);
        var controller = new AiModelSettingsController(settings, mock(AuthHelper.class), bridge);
        assertThrows(ResponseStatusException.class, () -> controller.synchronize(null, new ObjectMapper().createObjectNode()));
        verifyNoInteractions(settings);
    }
}
