package com.gying.movie.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.AiModelProbeClient;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.service.impl.AiModelSettingsService;
import com.gying.movie.utils.AuthHelper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiModelTestControllerTest {
    @Test void unauthorizedUsersCannotResolveSecretsOrCallTheProvider() {
        var auth = mock(AuthHelper.class); var settings = mock(AiModelSettingsService.class);
        var probe = mock(AiModelProbeClient.class); var limits = mock(RedisRateLimiter.class);
        when(auth.requireAdmin(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(auth.requireAdmin("user")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
        var controller = new AiModelTestController(auth, settings, probe, limits);
        assertThrows(ResponseStatusException.class, () -> controller.test(null, new ObjectMapper().createObjectNode()));
        assertThrows(ResponseStatusException.class, () -> controller.test("user", new ObjectMapper().createObjectNode()));
        verifyNoInteractions(settings, probe, limits);
    }
    @Test void administratorProbeRequiresTheRateLimitAndNeverReturnsSecretConfiguration() {
        var auth = mock(AuthHelper.class); var settings = mock(AiModelSettingsService.class);
        var probe = mock(AiModelProbeClient.class); var limits = mock(RedisRateLimiter.class);
        var input = new ObjectMapper().createObjectNode(); var configuration = input.deepCopy().put("apiKey", "fixture-private");
        var result = input.deepCopy().put("ok", false).put("httpStatus", 403);
        when(auth.requireAdmin("admin")).thenReturn(new AuthUser(1L, "fixture", "ADMIN"));
        when(settings.testConfiguration(input)).thenReturn(configuration); when(probe.test(configuration)).thenReturn(result);
        var controller = new AiModelTestController(auth, settings, probe, limits);
        assertSame(result, controller.test("admin", input));
        var order = inOrder(limits, probe); order.verify(limits).require("ai-model-test", "1", 12, Duration.ofMinutes(1));
        order.verify(probe).test(configuration);
        doThrow(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS)).when(limits).require("ai-model-test", "1", 12, Duration.ofMinutes(1));
        assertThrows(ResponseStatusException.class, () -> controller.test("admin", input)); verify(probe, times(1)).test(configuration);
    }
}
