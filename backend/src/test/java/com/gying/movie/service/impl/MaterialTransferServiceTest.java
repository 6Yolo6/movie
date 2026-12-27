package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.MaterialTaskStore.Phase;
import static com.gying.movie.service.impl.MaterialTransferService.Status;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gying.movie.client.BaiduSessionVault;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.MaterialFiles;
import com.gying.movie.client.PanSouClient;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.ResourceHubTask;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MaterialTransferServiceTest {
    private static final String TITLE = "Python 入门.pdf";
    private static final String OWNER = "a".repeat(64);
    private static final String QUARK_PATH = "/GYing QQ Temp/quark-8000000000000000007";
    private static final String BAIDU_PATH = "/GYing QQ Temp/materials/baidu-7";
    private static final String QUARK_SOURCE = "https://pan.quark.cn/s/source";
    private static final String QUARK_OWN = "https://pan.quark.cn/s/owned?pwd=1234";
    private static final String BAIDU_SOURCE = "https://pan.baidu.com/s/1source";
    private static final String BAIDU_OWN = "https://pan.baidu.com/s/1owned?pwd=1234";
    private final MaterialTaskStore store = mock(MaterialTaskStore.class);
    private final ResourceHubProperties hub = new ResourceHubProperties();
    private final QqTransferCleanupSettings settings = mock(QqTransferCleanupSettings.class);
    private final QuarkAutoSaveClient quark = mock(QuarkAutoSaveClient.class);
    private final QuarkShareClient shares = mock(QuarkShareClient.class);
    private final BaiduWebClient baidu = mock(BaiduWebClient.class);
    private final BaiduSessionVault vault = mock(BaiduSessionVault.class);
    private final MaterialTransferService worker = new MaterialTransferService(
            store, hub, new QqBotProperties(), settings, quark, shares, baidu, vault);
    private final ResourceHubTask task = new ResourceHubTask();
    private final MaterialTaskStore.State state = new MaterialTaskStore.State();
    private final MaterialTaskStore.Claim claim = new MaterialTaskStore.Claim(task, state);
    private final List<MaterialFiles.Entry> files = List.of(new MaterialFiles.Entry(TITLE, false, 12));
    private final MaterialFiles policy = new MaterialFiles("资料", "Python", "", System.currentTimeMillis() + 45_000);
    private final QuarkShareClient.MaterialFolder quarkFolder = new QuarkShareClient.MaterialFolder("folder", Map.of(TITLE, "file"));
    private final BaiduWebClient.DestinationEvidence baiduFolder = new BaiduWebClient.DestinationEvidence("100", BAIDU_PATH, "9",
            List.of(new BaiduWebClient.DestinationFile(TITLE, "10", 12, false, null)));

    @BeforeEach void setup() {
        task.setId(7L);
        state.title = TITLE;
        hub.setEnabled(true);
        when(settings.enabled()).thenReturn(true);
        when(store.findOpen("request", false)).thenReturn(task);
        when(store.claim(task)).thenReturn(claim);
        when(store.acquire(eq("request"), anyString(), eq(TITLE), anyString())).thenReturn(claim);
    }

    private void quarkTask() {
        task.setSource("QUARK");
        state.source = QUARK_SOURCE;
        when(settings.quarkTarget(8_000_000_000_000_000_007L)).thenReturn(QUARK_PATH);
        when(quark.getConfiguredAccountIds()).thenReturn(List.of(OWNER, "b".repeat(64)));
        when(quark.planMaterials(QUARK_SOURCE, policy)).thenReturn(new MaterialFiles.Plan(Map.of("0", "plan"), files));
        when(quark.buildTaskPayload(TITLE, QUARK_SOURCE, QUARK_PATH, ".*")).thenReturn(new LinkedHashMap<>());
        when(quark.runTaskNow(anyMap(), eq(OWNER))).thenReturn("data: GYING_QQ_TRANSFER_COMPLETE account_bound=true\ndata: [DONE]");
        when(shares.inspectMaterials(QUARK_PATH, OWNER, files)).thenReturn(quarkFolder);
        when(shares.startMaterialShare(OWNER, quarkFolder, TITLE)).thenReturn("task");
        when(shares.materialShareId(OWNER, "task")).thenReturn("share");
        when(shares.materialShareUrl(OWNER, "share")).thenReturn(QUARK_OWN);
        when(shares.verifyAnonymousShareNotEmpty(QUARK_OWN)).thenReturn(new PanSouClient.LinkCheckResult(QUARK_OWN, true, true, "ok"));
    }

    private void baiduTask() {
        task.setSource("BAIDU");
        state.source = BAIDU_SOURCE;
        when(vault.metadata()).thenReturn(new BaiduSessionVault.Metadata(true, "100", "fixture", 0));
        when(settings.baiduRoot()).thenReturn("/GYing QQ Temp");
        hub.getBaidu().setDiscoveryEnabled(true);
        hub.getBaidu().setEnabled(true);
        hub.getBaidu().setShareEnabled(true);
        when(baidu.isConfigured()).thenReturn(true);
        var plan = new BaiduWebClient.TransferPlan(BAIDU_SOURCE, null, BAIDU_PATH, "5", "200", List.of("8"),
                List.of(new BaiduWebClient.ExpectedFile(TITLE, 12, false)));
        when(baidu.planMaterials(BAIDU_SOURCE, BAIDU_PATH, policy)).thenReturn(plan);
        when(baidu.inspectMaterialTransfer(plan)).thenReturn(baiduFolder);
        when(baidu.inspectTemporaryDirectory(baiduFolder)).thenReturn(BaiduWebClient.DestinationState.MATCHING);
        when(baidu.createMaterialShare(baiduFolder)).thenReturn(BAIDU_OWN);
        when(baidu.validateOwnShare(BAIDU_OWN)).thenReturn(true);
    }

    private MaterialTransferService.Result select() {
        return worker.select("request", new MaterialSearchService.Candidate(TITLE, task.getSource(), state.source, true), policy);
    }

    @Test void returnsOnlyVerifiedOwnShareAndReusesTheOriginalDeadline() {
        quarkTask();
        var first = select();
        assertEquals(Status.READY, first.status());
        assertEquals(QUARK_OWN, first.url());
        assertEquals("1234", first.code());
        assertEquals(state.confirmedAt + 60_000, first.expiresAt());
        assertEquals(first, worker.resume("request", policy));
        verify(quark).runTaskNow(argThat(payload -> payload.get("qq_file_plan").equals(Map.of("0", "plan"))), eq(OWNER));
        verify(shares).startMaterialShare(OWNER, quarkFolder, TITLE);
        verify(shares, times(2)).verifyAnonymousShareNotEmpty(QUARK_OWN);
        verify(store, times(2)).release(claim, null);
    }

    @Test void recoveryAfterTimeoutDoesNotSubmitAnotherShare() {
        quarkTask();
        when(shares.materialShareUrl(OWNER, "share")).thenThrow(new IllegalStateException("timeout")).thenReturn(QUARK_OWN);
        assertNull(select().url());
        assertEquals(Phase.SHARING, state.phase);
        assertEquals("share", state.quarkShareId);
        assertEquals(QUARK_OWN, worker.resume("request", policy).url());
        verify(shares).startMaterialShare(OWNER, quarkFolder, TITLE);
        verify(shares).materialShareId(OWNER, "task");
    }

    @Test void sourceUrlAndUncommittedResultsAreNeverReturned() {
        quarkTask();
        when(shares.materialShareUrl(OWNER, "share")).thenReturn(QUARK_SOURCE + "?pwd=9999");
        assertNull(select().url());
        assertEquals(0, state.confirmedAt);
        state.shareUrl = QUARK_OWN;
        doThrow(new IllegalStateException("commit failed")).when(store).release(claim, null);
        assertNull(worker.resume("request", policy).url());
    }

    @Test void partialTreeCannotBeSharedAndReplacementCannotBeTrashed() {
        quarkTask();
        var partial = new QuarkShareClient.MaterialFolder("folder", Map.of());
        when(shares.inspectMaterials(QUARK_PATH, OWNER, files)).thenReturn(partial, quarkFolder,
                new QuarkShareClient.MaterialFolder("other-folder", quarkFolder.fileIds()));
        assertNull(select().url());
        verify(shares, never()).startMaterialShare(any(), any(), any());
        assertEquals(QUARK_OWN, worker.resume("request", policy).url());
        state.cleanupAt = System.currentTimeMillis() - 10;
        assertNull(worker.resume("request", policy).url());
        verify(shares, never()).trashMaterialFolder(any(), any(), any(), any());
    }

    @Test void expiredQuarkShareRequiresBothDirectoryAndLinkToDisappear() {
        quarkTask();
        assertEquals(QUARK_OWN, select().url());
        state.cleanupAt = System.currentTimeMillis() - 10;
        assertNull(worker.resume("request", policy).url());
        assertEquals(Phase.TRASHING, state.phase);
        when(shares.inspectMaterials(QUARK_PATH, OWNER, files)).thenReturn(null);
        when(shares.verifyAnonymousShareNotEmpty(QUARK_OWN)).thenReturn(new PanSouClient.LinkCheckResult(QUARK_OWN, true, false, "expired"));
        assertEquals(Status.SKIP, worker.resume("request", policy).status());
        verify(shares).trashMaterialFolder(OWNER, QUARK_PATH, files, quarkFolder);
        assertEquals(Phase.CLEANED, state.phase);
    }

    @Test void baiduUsesOnlyTheRecordedDirectoryWhenResolvingAnUnknownSubmission() {
        baiduTask();
        when(baidu.createMaterialShare(baiduFolder)).thenThrow(new IllegalStateException("timeout"));
        assertNull(select().url());
        assertEquals(Phase.SHARING, state.phase);
        when(baidu.findOwnShare(BAIDU_PATH, "9")).thenReturn(BAIDU_OWN);
        assertEquals(BAIDU_OWN, worker.resume("request", policy).url());
        assertNull(state.quarkShareId);
        verify(baidu).transfer(state.baiduPlan);
        verify(baidu).createMaterialShare(baiduFolder);
    }

    @Test void missingShareRecordAfterTrashDoesNotProveCleanup() {
        baiduTask();
        when(baidu.createMaterialShare(baiduFolder)).thenThrow(new IllegalStateException("timeout"));
        assertNull(select().url());
        state.recoverUntil = System.currentTimeMillis() - 10;
        assertNull(worker.resume("request", policy).url());
        assertEquals(Phase.TRASHING, state.phase);
        when(baidu.inspectTemporaryDirectory(baiduFolder)).thenReturn(BaiduWebClient.DestinationState.MISSING);
        when(baidu.findOwnShare(BAIDU_PATH, "9")).thenReturn(BAIDU_OWN);
        assertNull(worker.resume("request", policy).url());
        assertEquals(Phase.TRASHING, state.phase);
        when(baidu.validateOwnShare(BAIDU_OWN)).thenReturn(false);
        assertEquals(Status.SKIP, worker.resume("request", policy).status());
        verify(baidu).trashTemporaryDirectory(baiduFolder);
        assertEquals(Phase.CLEANED, state.phase);
    }

    @Test void changedBaiduAccountAndUncertainDeletionNeverReplayWrites() {
        baiduTask();
        assertEquals(BAIDU_OWN, select().url());
        state.cleanupAt = System.currentTimeMillis() - 10;
        when(vault.metadata()).thenReturn(new BaiduSessionVault.Metadata(true, "200", "other", 0),
                new BaiduSessionVault.Metadata(true, "100", "fixture", 0));
        assertNull(worker.resume("request", policy).url());
        verify(baidu, never()).trashTemporaryDirectory(any());
        doThrow(new IllegalStateException("timeout")).when(baidu).trashTemporaryDirectory(baiduFolder);
        assertNull(worker.resume("request", policy).url());
        assertNull(worker.resume("request", policy).url());
        verify(baidu).trashTemporaryDirectory(baiduFolder);
        assertEquals(Phase.TRASHING, state.phase);
    }
}
