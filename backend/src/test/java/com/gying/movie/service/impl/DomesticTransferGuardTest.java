package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.controller.ResourceHubAdminController;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.service.*;
import com.gying.movie.utils.QqTransferMarker;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DomesticTransferGuardTest {
    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED", "SUBMITTED"})
    void domesticTaskCannotTransferOrRepairExistingShare(String status) {
        checkRunner(status, "中国大陆", false);
    }

    @Test void unknownMetadataIsRejectedBeforeAnyAccountAccess() { checkRunner("PENDING", null, false); }
    @Test void originalLinkModeCannotResumeForeignTemporaryTask() { checkRunner("SUBMITTED", "美国", true); }

    private void checkRunner(String status, String region, boolean originalMode) {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var client = mock(QuarkAutoSaveClient.class); var shares = mock(IQuarkShareService.class);
        var tasks = mock(IQuarkTransferTaskService.class); var discoveries = mock(IResourceDiscoveryResultService.class);
        var hub = mock(IResourceHubTaskService.class); var movies = mock(IMovieMetadataService.class);
        var task = new QuarkTransferTask(); task.setId(71L); task.setMovieId("fixture"); task.setStatus(status);
        task.setAttempts(2); task.setSavedPath("/existing/unchanged"); task.setRequestPayload(QqTransferMarker.payload("/existing/unchanged"));
        var movie = new MovieMetadata(); if (region != null) movie.setRegions(List.of(region));
        when(movies.getById(task.getMovieId())).thenReturn(movie); when(tasks.getById(71L)).thenReturn(task);
        var runner = new QuarkTransferRunnerServiceImpl(properties, client, shares, tasks, discoveries, hub, movies, new ObjectMapper());
        if (originalMode) {
            var config = mock(ISysConfigService.class); when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
            runner.configureQqFilePolicy(config, new QqBotProperties());
        }
        String payload = task.getRequestPayload();
        var result = runner.submitOne(71L);
        assertEquals(1, result.getSkipped()); assertEquals(0, result.getSubmitted()); assertEquals(2, task.getAttempts());
        assertEquals("/existing/unchanged", task.getSavedPath()); assertEquals(payload, task.getRequestPayload());
        assertEquals("PENDING".equals(status) && !originalMode ? "FAILED" : status, task.getStatus());
        assertTrue(task.getLastError().contains(originalMode ? "QQ_ORIGINAL_LINKS_ONLY" : region == null ? "QUARK_REGION_UNVERIFIED" : "QUARK_DOMESTIC_TRANSFER_DISABLED"));
        verifyNoInteractions(client, shares, discoveries, hub);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shareGuardRunsBeforeImageCopyAndAccountRead(boolean originalMode) {
        var properties = new ResourceHubProperties(); var client = mock(QuarkShareClient.class);
        var tasks = mock(IQuarkTransferTaskService.class); var discoveries = mock(IResourceDiscoveryResultService.class);
        var links = mock(IResourceLinkService.class); var movies = mock(IMovieMetadataService.class);
        var movie = new MovieMetadata(); movie.setRegions(List.of(originalMode ? "美国" : "香港"));
        when(movies.getById(any())).thenReturn(movie);
        var service = new QuarkShareServiceImpl(properties, client, tasks, discoveries, links, movies);
        var task = new QuarkTransferTask(); task.setMovieId("fixture"); task.setStatus("SUBMITTED"); task.setSavedPath("/unchanged");
        task.setShareUrl("https://pan.quark.cn/s/existing"); task.setRequestPayload(QqTransferMarker.payload("/unchanged"));
        if (originalMode) {
            var config = mock(ISysConfigService.class); when(config.getConfigValue("qq.bot.original_links_only", "false")).thenReturn("true");
            service.configureOriginalLinkMode(config);
        }
        var error = assertThrows(IllegalStateException.class, () -> service.ensureShareUrl(task));
        assertTrue(error.getMessage().contains(originalMode ? "QQ_ORIGINAL_LINKS_ONLY" : "QUARK_DOMESTIC_TRANSFER_DISABLED"));
        verifyNoInteractions(client, tasks, discoveries, links);
    }
    @ParameterizedTest
    @ValueSource(strings = {"GYING", "QQ_BOT_ORIGINAL_LINK"})
    void adminCannotCreateTasksForDomesticOrReadOnlyCandidates(String source) {
        var movies = mock(IMovieMetadataService.class); var tasks = mock(IQuarkTransferTaskService.class);
        var movie = new MovieMetadata(); movie.setRegions(List.of("中国")); when(movies.getById(any())).thenReturn(movie);
        var controller = mock(ResourceHubAdminController.class, CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "movieService", movies);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "quarkTransferTaskService", tasks);
        var row = new ResourceDiscoveryResult(); row.setId(12L); row.setMovieId("fixture"); row.setProvider("QUARK"); row.setSource(source);
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "findOrCreateTransfer", row));
        assertEquals(409, error.getStatusCode().value()); verifyNoInteractions(tasks);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUARK", "XUNLEI", "BAIDU"})
    void adminRejectsOriginalLinksFromPublishRepairAndReconciliation(String provider) {
        var controller = mock(ResourceHubAdminController.class, CALLS_REAL_METHODS);
        var discoveries = mock(IResourceDiscoveryResultService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "discoveryResultService", discoveries);
        var row = new ResourceDiscoveryResult(); row.setId(14L); row.setMovieId("fixture"); row.setProvider(provider);
        row.setSource("QQ_BOT_ORIGINAL_LINK"); row.setStatus("IGNORED"); row.setFailureReason("Resource title does not match movie title");
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "requirePermanentDiscovery", row));
        assertEquals(409, error.getStatusCode().value());
        assertNull(org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "permanentDiscovery", row));
        when(discoveries.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(List.of(row));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "reconcileDiscoveryStates", false, 10);
        verify(discoveries, never()).updateById(any()); verify(discoveries, never()).update(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oldQuarkTaskBoundToOriginalDiscoveryCannotResume(boolean shareOnly) {
        var properties = new ResourceHubProperties(); properties.setEnabled(true);
        var auto = mock(QuarkAutoSaveClient.class); var client = mock(QuarkShareClient.class);
        var shares = mock(IQuarkShareService.class); var tasks = mock(IQuarkTransferTaskService.class);
        var discoveries = mock(IResourceDiscoveryResultService.class); var hub = mock(IResourceHubTaskService.class);
        var links = mock(IResourceLinkService.class); var movies = mock(IMovieMetadataService.class);
        var movie = new MovieMetadata(); movie.setRegions(List.of("美国")); when(movies.getById(any())).thenReturn(movie);
        var task = new QuarkTransferTask(); task.setId(80L); task.setMovieId("foreign"); task.setDiscoveryResultId(90L);
        task.setStatus("SUBMITTED"); task.setAttempts(2); task.setSavedPath("/old/saved");
        var original = new ResourceDiscoveryResult(); original.setSource("QQ_BOT_ORIGINAL_LINK");
        when(tasks.getById(80L)).thenReturn(task); when(discoveries.getById(90L)).thenReturn(original);
        if (shareOnly) {
            var service = new QuarkShareServiceImpl(properties, client, tasks, discoveries, links, movies);
            assertThrows(IllegalStateException.class, () -> service.ensureShareUrl(task));
            verifyNoInteractions(tasks);
        } else {
            var service = new QuarkTransferRunnerServiceImpl(properties, auto, shares, tasks, discoveries, hub, movies, new ObjectMapper());
            assertEquals(1, service.submitOne(80L).getSkipped()); assertEquals(2, task.getAttempts());
            assertEquals("SUBMITTED", task.getStatus());
        }
        verifyNoInteractions(auto, client, shares, hub, links);
    }

}
