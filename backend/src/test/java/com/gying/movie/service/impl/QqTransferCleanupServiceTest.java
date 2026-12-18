package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.entity.QqTransferCleanupJob;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.service.IQqTransferCleanupJobService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.QqTransferMarker;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceDiscoveryResult;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class QqTransferCleanupServiceTest {
    private IQqTransferCleanupJobService jobService;
    private IQuarkTransferTaskService quarkTaskService;
    private IXunleiTransferTaskService xunleiTaskService;
    private IResourceDiscoveryResultService discoveryService;
    private IResourceLinkService resourceLinkService;
    private QuarkAutoSaveClient quarkClient;
    private XunleiClient xunleiClient;
    private QqTransferCleanupService service;
    private Clock clock;
    private static final Instant FIRST_CONFIRMATION = Instant.parse("2026-12-18T12:00:00Z");
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    @BeforeEach
    void setUp() {
        ISysConfigService config = mock(ISysConfigService.class);
        when(config.getConfigValue(eq(QqTransferCleanupSettings.KEY_ENABLED), any())).thenReturn("true");
        when(config.getConfigValue(eq(QqTransferCleanupSettings.KEY_DELAY_MINUTES), any())).thenReturn("1");
        when(config.getConfigValue(eq(QqTransferCleanupSettings.KEY_QUARK_ROOT), any()))
                .thenReturn("/GYing QQ Temp");
        when(config.getConfigValue(eq(QqTransferCleanupSettings.KEY_XUNLEI_ROOT), any()))
                .thenReturn("/Xunlei/GYing QQ Temp");

        jobService = mock(IQqTransferCleanupJobService.class);
        quarkTaskService = mock(IQuarkTransferTaskService.class);
        xunleiTaskService = mock(IXunleiTransferTaskService.class);
        discoveryService = mock(IResourceDiscoveryResultService.class);
        resourceLinkService = mock(IResourceLinkService.class);
        quarkClient = mock(QuarkAutoSaveClient.class);
        xunleiClient = mock(XunleiClient.class);
        clock = mock(Clock.class);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenReturn(FIRST_CONFIRMATION);
        service = new QqTransferCleanupService(
                new QqTransferCleanupSettings(config), jobService, quarkTaskService, xunleiTaskService,
                discoveryService, resourceLinkService, quarkClient, xunleiClient, clock);
    }

    @Test
    void schedulesMarkedQuarkTransferWithConfiguredDelay() {
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(11L);
        task.setMovieId("movie-1");
        task.setStatus("SUCCEEDED");
        task.setSavedPath("/GYing QQ Temp/quark-11");
        task.setShareUrl("https://example.invalid/share");
        task.setRequestPayload(QqTransferMarker.payload("/GYing QQ Temp/quark-11"));
        when(xunleiTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(null);
        when(quarkTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(jobService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(null);
        when(jobService.save(any())).thenReturn(true);

        LocalDateTime before = now().plusMinutes(10);
        service.scheduleForDiscovery(21L, 31L);
        LocalDateTime after = now().plusMinutes(10);

        ArgumentCaptor<QqTransferCleanupJob> captor = ArgumentCaptor.forClass(QqTransferCleanupJob.class);
        verify(jobService).save(captor.capture());
        QqTransferCleanupJob job = captor.getValue();
        assertEquals("QUARK", job.getProvider());
        assertEquals(11L, job.getTransferTaskId());
        assertEquals("/GYing QQ Temp/quark-11", job.getSavedPath());
        assertEquals("PENDING", job.getStatus());
        assertTrue(!job.getDeleteAfter().isBefore(before) && !job.getDeleteAfter().isAfter(after));
    }

    @Test
    void schedulesMarkedXunleiTransferUsingFolderIdAndSafeTargetPath() {
        XunleiTransferTask task = new XunleiTransferTask();
        task.setId(12L);
        task.setMovieId("movie-2");
        task.setStatus("SUCCEEDED");
        task.setSavedPath("folder-id-12");
        task.setRequestPayload(QqTransferMarker.payload("/Xunlei/GYing QQ Temp/xunlei-12"));
        when(xunleiTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(jobService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(null);
        when(jobService.save(any())).thenReturn(true);

        service.scheduleForDiscovery(22L, 32L);

        ArgumentCaptor<QqTransferCleanupJob> captor = ArgumentCaptor.forClass(QqTransferCleanupJob.class);
        verify(jobService).save(captor.capture());
        QqTransferCleanupJob job = captor.getValue();
        assertEquals("XUNLEI", job.getProvider());
        assertEquals("folder-id-12", job.getSavedPath());
        assertEquals("/Xunlei/GYing QQ Temp/xunlei-12", job.getTargetPath());
    }

    @Test
    void doesNotScheduleRegularResourceHubTransfer() {
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(13L);
        task.setStatus("SUCCEEDED");
        task.setSavedPath("/GYing Resource Hub/movie/title");
        task.setShareUrl("https://example.invalid/share");
        task.setRequestPayload("{\"origin\":\"AUTO\"}");
        when(xunleiTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(null);
        when(quarkTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);

        service.scheduleForDiscovery(23L, 33L);

        verify(jobService, never()).save(any());
        verify(jobService, never()).updateById(any());
    }

    @Test
    void cleanupDeletesOnlyMarkedPathBelowTemporaryRoot() {
        QqTransferCleanupJob job = dueQuarkJob("/GYing QQ Temp/quark-14");
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(14L);
        task.setSavedPath("/GYing QQ Temp/quark-14");
        task.setRequestPayload(QqTransferMarker.payload("/GYing QQ Temp/quark-14"));
        when(jobService.list(any(QueryWrapper.class))).thenReturn(List.of(job));
        when(jobService.updateById(any())).thenReturn(true);
        when(quarkTaskService.getById(14L)).thenReturn(task);

        service.cleanupDueTransfers();

        verify(quarkClient).deletePath("/GYing QQ Temp/quark-14");
        assertEquals("SUCCEEDED", job.getStatus());
        assertNotNull(job.getFinishedAt());
    }

    @Test
    void cleanupRejectsUnmarkedOrOutsideRootTransfer() {
        QqTransferCleanupJob job = dueQuarkJob("/GYing Resource Hub/movie/title");
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(14L);
        task.setRequestPayload("{\"origin\":\"AUTO\",\"targetPath\":\"/GYing Resource Hub/movie/title\"}");
        when(jobService.list(any(QueryWrapper.class))).thenReturn(List.of(job));
        when(jobService.updateById(any())).thenReturn(true);
        when(quarkTaskService.getById(14L)).thenReturn(task);

        service.cleanupDueTransfers();

        verify(quarkClient, never()).deletePath(any());
        assertEquals("FAILED", job.getStatus());
        assertEquals(1, job.getAttempts());
    }

    @Test
    void prepareTemporaryTaskFailsClosedWhenMarkerCannotBePersisted() {
        QuarkTransferTask task = new QuarkTransferTask();
        task.setId(15L);
        when(quarkTaskService.updateById(task)).thenReturn(false);

        boolean failed = false;
        try {
            service.prepareTemporaryTask(task);
        } catch (IllegalStateException expected) {
            failed = true;
        }

        assertTrue(failed);
        assertTrue(QqTransferMarker.isTemporary(task.getRequestPayload()));
    }

    @Test
    void newQuarkRetentionStartsAtFirstConfirmedShareAndNeverMovesDuringPolling() throws Exception {
        var task = readyTask(11L);
        task.setRequestPayload(null);
        when(quarkTaskService.updateById(task)).thenReturn(true);
        service.prepareTemporaryTask(task);
        assertEquals(1, new com.fasterxml.jackson.databind.ObjectMapper().readTree(task.getRequestPayload())
                .path("cleanupRetentionMinutes").asInt());
        task.setRequestPayload(task.getRequestPayload().replace("VERIFICATION", "TRANSFER_COMPLETE")
                .replace("}", ",\"quark_account_id\":\"" + "a".repeat(64) + "\"}"));
        when(quarkTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        var stored = new java.util.concurrent.atomic.AtomicReference<QqTransferCleanupJob>();
        when(jobService.getOne(any(QueryWrapper.class), eq(false))).thenAnswer(i -> stored.get());
        when(jobService.save(any())).thenAnswer(i -> { stored.set(i.getArgument(0)); return true; });
        service.scheduleForDiscovery(21L, 31L);
        assertEquals(now().plusMinutes(1), stored.get().getDeleteAfter());
        var fixed = stored.get().getDeleteAfter();
        when(clock.instant()).thenReturn(FIRST_CONFIRMATION.plusSeconds(45));
        service.scheduleForDiscovery(21L, 31L);
        assertEquals(fixed, stored.get().getDeleteAfter());
        stored.get().setStatus("UNKNOWN");
        service.scheduleForDiscovery(21L, 31L);
        assertEquals("UNKNOWN", stored.get().getStatus());
        verify(jobService, times(1)).save(any());
        verify(jobService, never()).updateById(any());
    }

    @Test
    void expiryNoticeRequiresMatchingLiveOneMinuteTemporaryScheduleAndNeverPermanentBinding() throws Exception {
        var task = readyTask(14L);
        task.setRequestPayload("{\"origin\":\"QQ_BOT\",\"targetPath\":\"/GYing QQ Temp/quark-14\",\"cleanupRetentionMinutes\":1}");
        task.setDiscoveryResultId(24L);
        var job = dueQuarkJob(task.getSavedPath());
        job.setDeleteAfter(now().plusMinutes(1));
        when(jobService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(job);
        when(quarkTaskService.getById(14L)).thenReturn(task);
        var link = new ResourceLink(); link.setId(34L); link.setProvider("QUARK"); link.setMovieId(task.getMovieId()); link.setUrl(task.getShareUrl());
        var discovery = new ResourceDiscoveryResult(); discovery.setId(24L); discovery.setResourceLinkId(34L); discovery.setShareUrl(task.getShareUrl());
        when(resourceLinkService.getById(34L)).thenReturn(link);
        when(discoveryService.getById(24L)).thenReturn(discovery);
        assertEquals(job.getDeleteAfter(), service.scheduledExpiresAtForDiscovery(24L, 34L));
        String validMarker = task.getRequestPayload();
        task.setRequestPayload(validMarker.replace("Minutes\":1", "Minutes\":\"bad\""));
        assertNull(service.scheduledExpiresAtForDiscovery(24L, 34L));
        task.setRequestPayload(validMarker);
        link.setUrl("https://example.invalid/permanent");
        assertNull(service.scheduledExpiresAtForDiscovery(24L, 34L));
        link.setUrl(task.getShareUrl()); job.setStatus("UNKNOWN");
        assertNull(service.scheduledExpiresAtForDiscovery(24L, 34L));
        assertFalse(service.isQuarkTaskExpiredOrCleaned(14L));
        job.setStatus("PENDING"); when(clock.instant()).thenReturn(FIRST_CONFIRMATION.plusSeconds(60));
        assertNull(service.scheduledExpiresAtForDiscovery(24L, 34L));
        assertTrue(service.isQuarkTaskExpiredOrCleaned(14L));
        verifyNoInteractions(quarkClient, xunleiClient);
    }

    @Test
    void fixedClockNeverCleansBeforeOneMinuteAndUsesTheTaskAccountAtDeadline() {
        var job = dueQuarkJob("/GYing QQ Temp/quark-14"); job.setDeleteAfter(now().plusMinutes(1));
        var task = readyTask(14L);
        task.setRequestPayload("{\"origin\":\"QQ_BOT\",\"targetPath\":\"/GYing QQ Temp/quark-14\",\"quark_account_id\":\"" + "a".repeat(64) + "\",\"quark_execution_state\":\"TRANSFER_COMPLETE\"}");
        var accountClient = mock(QuarkShareClient.class); service.configureQuarkAccountCleanup(accountClient);
        when(jobService.list(any(QueryWrapper.class))).thenReturn(List.of(job));
        when(jobService.updateById(any())).thenReturn(true); when(quarkTaskService.getById(14L)).thenReturn(task);
        when(clock.instant()).thenReturn(FIRST_CONFIRMATION.plusSeconds(59)); service.cleanupDueTransfers();
        verifyNoInteractions(accountClient, quarkClient);
        when(clock.instant()).thenReturn(FIRST_CONFIRMATION.plusSeconds(60)); service.cleanupDueTransfers();
        verify(accountClient).trashPath(task.getSavedPath(), "a".repeat(64));
        verifyNoInteractions(quarkClient);
        assertEquals("SUCCEEDED", job.getStatus());
    }

    @Test
    void failedScheduleCannotBeAdvertisedAndPreparingExistingTaskDoesNotRewriteItsOwner() {
        var task = readyTask(11L);
        when(quarkTaskService.getOne(any(QueryWrapper.class), eq(false))).thenReturn(task);
        when(jobService.save(any())).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.scheduleForDiscovery(21L, 31L));
        String original = task.getRequestPayload(); service.prepareTemporaryTask(task);
        assertEquals(original, task.getRequestPayload());
        verify(quarkTaskService, never()).updateById(any());
    }

    @Test
    void unknownDeleteAndPersistedIntentAreNotReplayedByFasterScheduler() {
        var job = dueQuarkJob("/GYing QQ Temp/quark-14"); var task = readyTask(14L);
        when(jobService.list(any(QueryWrapper.class))).thenReturn(List.of(job)); when(jobService.updateById(any())).thenReturn(true);
        when(quarkTaskService.getById(14L)).thenReturn(task);
        doThrow(new IllegalStateException("fixture timeout")).when(quarkClient).deletePath(task.getSavedPath());
        service.cleanupDueTransfers(); assertEquals("UNKNOWN", job.getStatus());
        service.cleanupDueTransfers(); job.setStatus("DELETE_SUBMITTING"); service.cleanupDueTransfers();
        verify(quarkClient, times(1)).deletePath(task.getSavedPath());
    }

    @Test
    void localCleanupRetriesOnlyBindingCasAfterRemoteDeletionAndProtectsPermanentRebinding() {
        var job = dueQuarkJob("/GYing QQ Temp/quark-14"); job.setMovieId("movie-1");
        var task = readyTask(14L); task.setDiscoveryResultId(24L); task.setOriginalUrl("https://example.invalid/source");
        var link = new ResourceLink(); link.setId(34L); link.setProvider("QUARK"); link.setMovieId(task.getMovieId());
        link.setUrl(task.getShareUrl()); link.setUrlHash(ResourceHubHashUtils.sha256(task.getShareUrl()));
        link.setSource("RESOURCE_HUB"); link.setSourceUrl(task.getOriginalUrl()); link.setUpdatedAt(now());
        var discovery = new ResourceDiscoveryResult(); discovery.setId(24L); discovery.setResourceLinkId(34L);
        discovery.setProvider("QUARK"); discovery.setMovieId(task.getMovieId()); discovery.setShareUrl(task.getShareUrl());
        discovery.setShareUrlHash(link.getUrlHash()); discovery.setOriginalUrl(task.getOriginalUrl()); discovery.setUpdatedAt(now());
        when(jobService.list(any(QueryWrapper.class))).thenReturn(List.of(job)); when(jobService.updateById(any())).thenReturn(true);
        when(quarkTaskService.getById(14L)).thenReturn(task); when(resourceLinkService.getById(34L)).thenReturn(link);
        when(discoveryService.getById(24L)).thenReturn(discovery);
        when(resourceLinkService.update(any(UpdateWrapper.class))).thenThrow(new IllegalStateException("fixture DB unavailable"))
                .thenReturn(true);
        service.cleanupDueTransfers(); assertEquals("REMOTE_DELETED", job.getStatus());
        service.cleanupDueTransfers(); assertEquals("SUCCEEDED", job.getStatus());
        verify(quarkClient,times(1)).deletePath(task.getSavedPath());
        var update = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(resourceLinkService,times(2)).update(update.capture());
        String sql=update.getValue().getSqlSegment();
        assertTrue(sql.contains("url_hash"));assertTrue(sql.contains("source_url"));assertTrue(sql.contains("updated_at"));
        verify(discoveryService).update(any(UpdateWrapper.class));
        // A permanent source that takes over the same ID must survive a late local-only retry.
        link.setSource("GYING_PUBLISHED"); job.setStatus("REMOTE_DELETED"); service.cleanupDueTransfers();
        verify(resourceLinkService,times(2)).update(any(UpdateWrapper.class));
        verify(discoveryService,times(1)).update(any(UpdateWrapper.class));
        verify(quarkClient,times(1)).deletePath(task.getSavedPath());
    }

    private QuarkTransferTask readyTask(Long id) {
        var task = new QuarkTransferTask(); task.setId(id); task.setMovieId("movie-1"); task.setDiscoveryResultId(21L);
        task.setStatus("SUBMITTED"); task.setShareUrl("https://example.invalid/share"); task.setSavedPath("/GYing QQ Temp/quark-" + id);
        task.setRequestPayload(QqTransferMarker.payload(task.getSavedPath())); return task;
    }

    private QqTransferCleanupJob dueQuarkJob(String targetPath) {
        QqTransferCleanupJob job = new QqTransferCleanupJob();
        job.setId(100L);
        job.setProvider("QUARK");
        job.setTransferTaskId(14L);
        job.setDiscoveryResultId(24L);
        job.setResourceLinkId(34L);
        job.setSavedPath(targetPath);
        job.setTargetPath(targetPath);
        job.setStatus("PENDING");
        job.setAttempts(0);
        job.setDeleteAfter(now().minusMinutes(1));
        return job;
    }
}
