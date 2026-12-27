package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.client.XunleiClient;
import com.gying.movie.entity.QqTransferCleanupJob;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IQqTransferCleanupJobService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.service.IXunleiTransferTaskService;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class QqQuarkAccountCleanupTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OWNER = "b".repeat(64);
    private static final String PATH = "/GYing QQ Temp/quark-14";

    @Test
    void aBoundCleanupDeletesOnlyTheOwnerFolderBeforeInvalidatingItsResource() throws Exception {
        var f = new Fixture();
        f.marker(OWNER, PATH);
        f.bindTemporaryResource();

        f.service.cleanupDueTransfers();

        var order = inOrder(f.accountClient, f.resources, f.discoveries);
        order.verify(f.accountClient).trashPath(PATH, OWNER);
        var linkUpdate = ArgumentCaptor.forClass(UpdateWrapper.class);
        var discoveryUpdate = ArgumentCaptor.forClass(UpdateWrapper.class);
        order.verify(f.resources).update(linkUpdate.capture());
        order.verify(f.discoveries).update(discoveryUpdate.capture());
        assertTrue(linkUpdate.getValue().getSqlSegment().contains("source_url"));
        assertTrue(linkUpdate.getValue().getParamNameValuePairs().containsValue(f.task.getShareUrl()));
        assertTrue(discoveryUpdate.getValue().getSqlSegment().contains("resource_link_id"));
        assertTrue(discoveryUpdate.getValue().getParamNameValuePairs().containsValue(f.resource.getId()));
        verify(f.primaryClient, never()).deletePath(anyString());
        assertEquals("SUCCEEDED", f.job.getStatus());
        assertNotNull(f.job.getFinishedAt());
        assertEquals(1, f.job.getAttempts());
    }

    @Test
    void anOwnerlessHistoricalTaskRetainsItsPrimaryCleanupPath() throws Exception {
        var f = new Fixture();
        f.marker(null, PATH);

        f.service.cleanupDueTransfers();

        verify(f.primaryClient).deletePath(PATH);
        verify(f.accountClient, never()).trashPath(anyString(), anyString());
        assertEquals("SUCCEEDED", f.job.getStatus());
    }

    @Test
    void anInvalidOrNontextualOwnerNeverFallsBackToThePrimaryAccount() throws Exception {
        for (Object owner : List.of("invalid-owner", "", "B".repeat(64), 1)) {
            var f = new Fixture();
            f.marker(owner, PATH);

            f.service.cleanupDueTransfers();

            f.assertNoDelete();
            assertEquals("FAILED", f.job.getStatus());
            assertTrue(f.job.getLastError().contains("owner marker"));
        }
    }

    @Test
    void aMissingOwnerSpecificClientCannotDeleteTheFolderFromPrimary() throws Exception {
        var f = new Fixture();
        f.marker(OWNER, PATH);
        f.service.configureQuarkAccountCleanup(null);

        f.service.cleanupDueTransfers();

        f.assertNoDelete();
        assertEquals("FAILED", f.job.getStatus());
        assertTrue(f.job.getLastError().contains("account-bound cleanup is unavailable"));
    }

    @Test
    void anUnconfirmedOwnerDeletionIsNotReplayedOnEitherAccount() throws Exception {
        var f = new Fixture();
        f.marker(OWNER, PATH);
        f.bindTemporaryResource();
        doThrow(new IllegalStateException("QUARK_DELETE_RESPONSE_TIMEOUT"))
                .when(f.accountClient).trashPath(PATH, OWNER);

        f.service.cleanupDueTransfers();
        f.service.cleanupDueTransfers();

        verify(f.accountClient).trashPath(PATH, OWNER);
        verify(f.primaryClient, never()).deletePath(anyString());
        verify(f.resources, never()).update(any(UpdateWrapper.class));
        verify(f.discoveries, never()).update(any(UpdateWrapper.class));
        assertEquals("UNKNOWN", f.job.getStatus());
        assertNull(f.job.getFinishedAt());
        assertEquals(1, f.job.getAttempts());
        assertEquals("ACTIVE", f.resource.getStatus());
    }

    @Test
    void everyPathInTheMarkerTaskAndJobMustMatchBeforeDeletion() throws Exception {
        for (String mismatch : List.of("marker", "task", "jobSaved", "jobTarget")) {
            var f = new Fixture();
            String other = "/GYing QQ Temp/quark-15";
            f.marker(OWNER, "marker".equals(mismatch) ? other : PATH);
            if ("task".equals(mismatch)) f.task.setSavedPath(other);
            if ("jobSaved".equals(mismatch)) f.job.setSavedPath(other);
            if ("jobTarget".equals(mismatch)) f.job.setTargetPath(other);

            f.service.cleanupDueTransfers();

            f.assertNoDelete();
            assertEquals("FAILED", f.job.getStatus(), mismatch);
            verify(f.resources, never()).updateById(any());
            verify(f.discoveries, never()).updateById(any());
        }
    }

    @Test
    void anOtherwiseConsistentPathCannotBelongToAnotherTransferTask() throws Exception {
        var f = new Fixture();
        String otherTaskFolder = "/GYing QQ Temp/quark-15";
        f.marker(OWNER, otherTaskFolder);
        f.task.setSavedPath(otherTaskFolder);
        f.job.setSavedPath(otherTaskFolder);
        f.job.setTargetPath(otherTaskFolder);

        f.service.cleanupDueTransfers();

        f.assertNoDelete();
        assertEquals("FAILED", f.job.getStatus());
    }

    @Test
    void rootTraversalOrUnmarkedTasksCannotDeleteFromEitherAccount() throws Exception {
        for (String unsafe : List.of("/GYing Resource Hub/quark-14", "/GYing QQ Temp/quark-14/../quark-15", "/GYing QQ Temp//quark-14")) {
            var f = new Fixture();
            f.marker(OWNER, unsafe);
            f.task.setSavedPath(unsafe);
            f.job.setSavedPath(unsafe);
            f.job.setTargetPath(unsafe);

            f.service.cleanupDueTransfers();

            f.assertNoDelete();
            assertEquals("FAILED", f.job.getStatus());
        }
        var regular = new Fixture();
        regular.task.setRequestPayload("{\"origin\":\"AUTO\",\"targetPath\":\"" + PATH + "\"}");
        regular.service.cleanupDueTransfers();
        regular.assertNoDelete();
        assertEquals("FAILED", regular.job.getStatus());
    }

    @Test
    void aFailedRunningCheckpointStopsCleanupBeforeAnyRemoteDelete() throws Exception {
        var f = new Fixture();
        f.marker(OWNER, PATH);
        when(f.jobs.updateById(any(QqTransferCleanupJob.class))).thenReturn(false);

        f.service.cleanupDueTransfers();

        f.assertNoDelete();
        assertEquals("FAILED", f.job.getStatus());
        assertTrue(f.job.getLastError().contains("persisted"));
        verify(f.resources, never()).updateById(any());
        verify(f.discoveries, never()).updateById(any());
    }

    @Test
    void aMissingTransferTaskCannotInvokeEitherDeletionClient() {
        var f = new Fixture();
        when(f.tasks.getById(14L)).thenReturn(null);

        f.service.cleanupDueTransfers();

        f.assertNoDelete();
        assertEquals("FAILED", f.job.getStatus());
    }

    @Test
    void aNewProtocolProgressMarkerWithoutAnOwnerCannotUseLegacyPrimaryCleanup() throws Exception {
        for (String state : List.of("VERIFICATION", "TRANSFER_STARTED", "TRANSFER_COMPLETE")) {
            var f = new Fixture();
            var marker = MAPPER.createObjectNode().put("origin", QqTransferMarker.ORIGIN).put("targetPath", PATH)
                    .put(QqTransferMarker.QUARK_EXECUTION_STATE, state);
            f.task.setRequestPayload(marker.toString());

            f.service.cleanupDueTransfers();

            f.assertNoDelete();
            assertEquals("FAILED", f.job.getStatus(), state);
            assertTrue(f.job.getLastError().contains("owner"), state);
        }
    }

    private static final class Fixture {
        final IQqTransferCleanupJobService jobs = mock(IQqTransferCleanupJobService.class);
        final IQuarkTransferTaskService tasks = mock(IQuarkTransferTaskService.class);
        final IXunleiTransferTaskService xunleiTasks = mock(IXunleiTransferTaskService.class);
        final IResourceDiscoveryResultService discoveries = mock(IResourceDiscoveryResultService.class);
        final IResourceLinkService resources = mock(IResourceLinkService.class);
        final QuarkAutoSaveClient primaryClient = mock(QuarkAutoSaveClient.class);
        final QuarkShareClient accountClient = mock(QuarkShareClient.class);
        final XunleiClient xunleiClient = mock(XunleiClient.class);
        final QuarkTransferTask task = new QuarkTransferTask();
        final QqTransferCleanupJob job = new QqTransferCleanupJob();
        final ResourceLink resource = new ResourceLink();
        final ResourceDiscoveryResult discovery = new ResourceDiscoveryResult();
        final QqTransferCleanupService service;

        Fixture() {
            ISysConfigService configuration = mock(ISysConfigService.class);
            when(configuration.getConfigValue(eq(QqTransferCleanupSettings.KEY_ENABLED), any())).thenReturn("true");
            when(configuration.getConfigValue(eq(QqTransferCleanupSettings.KEY_QUARK_ROOT), any())).thenReturn("/GYing QQ Temp");
            service = new QqTransferCleanupService(new QqTransferCleanupSettings(configuration), jobs, tasks, xunleiTasks,
                    discoveries, resources, primaryClient, xunleiClient);
            service.configureQuarkAccountCleanup(accountClient);
            task.setId(14L);
            task.setMovieId("VPL8");
            task.setSavedPath(PATH);
            task.setRequestPayload(QqTransferMarker.payload(PATH));
            task.setStatus("SUBMITTED");
            job.setId(90L);
            job.setProvider("QUARK");
            job.setTransferTaskId(14L);
            job.setMovieId("VPL8");
            job.setDiscoveryResultId(21L);
            job.setResourceLinkId(31L);
            job.setSavedPath(PATH);
            job.setTargetPath(PATH);
            job.setStatus("PENDING");
            job.setAttempts(0);
            job.setDeleteAfter(LocalDateTime.now().minusMinutes(1));
            resource.setId(31L);
            resource.setStatus("ACTIVE");
            resource.setLinkStatus("NORMAL");
            discovery.setId(21L);
            discovery.setStatus("SAVED");
            when(jobs.list(any(QueryWrapper.class))).thenReturn(List.of(job));
            when(jobs.updateById(any(QqTransferCleanupJob.class))).thenReturn(true);
            when(tasks.getById(14L)).thenReturn(task);
            when(resources.getById(31L)).thenReturn(resource);
            when(discoveries.getById(21L)).thenReturn(discovery);
        }

        void marker(Object owner, String target) throws Exception {
            Map<String, Object> marker = new LinkedHashMap<>();
            marker.put("origin", QqTransferMarker.ORIGIN);
            marker.put("targetPath", target);
            if (owner != null) marker.put(QqTransferMarker.QUARK_ACCOUNT_ID, owner);
            if (owner != null) marker.put(QqTransferMarker.QUARK_EXECUTION_STATE, "TRANSFER_COMPLETE");
            task.setRequestPayload(MAPPER.writeValueAsString(marker));
        }

        void bindTemporaryResource() {
            task.setShareUrl("https://pan.quark.cn/s/owned-fixture");
            task.setOriginalUrl("https://pan.quark.cn/s/source-fixture");
            task.setDiscoveryResultId(discovery.getId());
            resource.setMovieId(task.getMovieId());
            resource.setProvider(job.getProvider());
            resource.setUrl(task.getShareUrl());
            resource.setUrlHash(ResourceHubHashUtils.sha256(task.getShareUrl()));
            resource.setSource("RESOURCE_HUB");
            resource.setSourceUrl(task.getOriginalUrl());
            discovery.setMovieId(task.getMovieId());
            discovery.setProvider(job.getProvider());
            discovery.setResourceLinkId(resource.getId());
            discovery.setShareUrl(task.getShareUrl());
            discovery.setShareUrlHash(resource.getUrlHash());
            discovery.setOriginalUrl(task.getOriginalUrl());
            when(resources.update(any(UpdateWrapper.class))).thenReturn(true);
        }
        void assertNoDelete() {
            verify(primaryClient, never()).deletePath(anyString());
            verify(accountClient, never()).trashPath(anyString(), anyString());
        }
    }
}
