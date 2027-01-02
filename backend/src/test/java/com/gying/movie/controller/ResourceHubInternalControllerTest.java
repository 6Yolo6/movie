package com.gying.movie.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.ResourceHubIngestRequest;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.utils.InternalAuthHelper;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ResourceHubInternalControllerTest {
    @Mock InternalAuthHelper auth;
    @Mock ResourceHubProperties properties;
    @Mock IMovieMetadataService movies;
    @Mock IResourceLinkService links;
    @Mock IResourceDiscoveryResultService discoveries;
    @InjectMocks ResourceHubInternalController controller;
    private final ResourceHubIngestRequest request = new ResourceHubIngestRequest();
    private final ResourceLink existing = new ResourceLink();

    @BeforeEach
    void setup() {
        when(properties.isEnabled()).thenReturn(true);
        when(movies.getById("movie")).thenReturn(new MovieMetadata());
        request.setMovieId("movie");
        request.setUrl("https://pan.quark.cn/s/example");
        request.setName("Imported");
        existing.setId(42L);
        existing.setMovieId(request.getMovieId());
        existing.setUrl(request.getUrl());
        existing.setName("Original");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ingestLeavesManualSharesAndTheirDeletionStateIntact(boolean deleted) {
        LocalDateTime deletedAt = deleted ? LocalDateTime.of(2026, 1, 1, 12, 0) : null;
        existing.setSource("ADMIN_MANUAL");
        existing.setAutoCollected(false);
        existing.setStatus(deleted ? "DELETED" : "ACTIVE");
        existing.setDeletedAt(deletedAt);
        if (deleted) when(links.getOne(any())).thenReturn(null, null, existing);
        else when(links.getOne(any())).thenReturn(existing);

        var result = controller.ingest("internal", request).getData();

        assertTrue(result.isDuplicate());
        assertEquals("DUPLICATE", result.getStatus());
        assertEquals(existing.getId(), result.getResourceId());
        assertNull(result.getDiscoveryResultId());
        assertEquals("ADMIN_MANUAL", existing.getSource());
        assertFalse(existing.getAutoCollected());
        assertEquals("Original", existing.getName());
        assertEquals(deleted ? "DELETED" : "ACTIVE", existing.getStatus());
        assertEquals(deletedAt, existing.getDeletedAt());
        verify(links, never()).save(any());
        verify(links, never()).updateById(any());
        verify(links, never()).update(any());
        verifyNoInteractions(discoveries);
    }

    @Test
    void ingestStillRefreshesAnExistingCollectedResource() {
        existing.setSource("RESOURCE_HUB");
        when(links.getOne(any())).thenReturn(existing);

        var result = controller.ingest("internal", request).getData();

        assertFalse(result.isDuplicate());
        assertEquals("SAVED", result.getStatus());
        assertEquals(request.getName(), existing.getName());
        verify(links).updateById(existing);
        verify(discoveries).save(any(ResourceDiscoveryResult.class));
    }
}
