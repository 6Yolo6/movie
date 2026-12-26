package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.service.ISysConfigService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MaterialGrantServiceTest {
    @Mock
    private ISysConfigService config;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void savesOnlyValidGrantAndSurfacesPersistenceRejection() throws Exception {
        MaterialGrantService service = new MaterialGrantService(config, mapper);
        var body = mapper.readTree("""
                {"sourceUrl":"https://www.guangyapan.com/s/fixture",
                 "sha1":"0123456789abcdef0123456789abcdef01234567",
                 "licenseURL":"https://rights.example/license","holder":"Fixture holder",
                 "expiresAt":"%s"}
                """.formatted(Instant.now().plusSeconds(3600)));
        when(config.updateConfig(anyString(), anyString())).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> service.grant(body));
        verify(config).updateConfig(eq(MaterialGrantService.key("fixture")), anyString());
    }

    @Test
    void rejectsMalformedExpiryAndDoesNotPersist() throws Exception {
        MaterialGrantService service = new MaterialGrantService(config, mapper);
        var body = mapper.readTree("""
                {"sourceUrl":"https://www.guangyapan.com/s/fixture",
                 "sha1":"0123456789abcdef0123456789abcdef01234567",
                 "licenseURL":"https://rights.example/license","holder":"Fixture holder",
                 "expiresAt":"tomorrow"}
                """);

        assertThrows(IllegalArgumentException.class, () -> service.grant(body));
        assertTrue(service.digest("fixture") == null);
        verify(config, never()).updateConfig(anyString(), anyString());
    }
}
