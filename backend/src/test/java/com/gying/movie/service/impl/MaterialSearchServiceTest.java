package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gying.movie.client.PanSouClient;
import com.gying.movie.dto.DiscoveredResource;
import java.util.List;
import org.junit.jupiter.api.Test;

class MaterialSearchServiceTest {
    private final PanSouClient pan = mock(PanSouClient.class);
    private final MaterialGrantService grants = mock(MaterialGrantService.class);
    private final GuangyaTemporaryTransferService transfers = mock(GuangyaTemporaryTransferService.class);
    private final MaterialSearchService service = new MaterialSearchService(pan, transfers, grants);

    private DiscoveredResource hit(String title) {
        var hit = new DiscoveredResource();
        hit.setTitle(title);
        hit.setProvider("GUANGYA");
        hit.setUrl("https://www.guangyapan.com/s/fixture");
        hit.setSource("PANSOU");
        return hit;
    }

    @Test void fallbackStillRequiresQueryAndYear() {
        when(pan.searchWithStatus(eq("考公 2026 行测"), anySet(), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(), false));
        when(pan.searchWithStatus(eq("考公"), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("2026 行测.pdf"), hit("2025 行测.pdf"), hit("2026 申论.pdf")), false));
        var reply = service.reply("考公 2026 行测", "user", "");
        assertTrue(reply.contains("2026 行测.pdf"));
        assertFalse(reply.contains("2025 行测.pdf"));
        assertFalse(reply.contains("申论"));
        assertFalse(reply.contains("转存资料"));
        assertFalse(reply.contains("/s/fixture"));
        verifyNoInteractions(transfers);
    }

    @Test void genericMaterialsRetryTheCategoryAndKeepTheRequestedTitle() {
        when(pan.searchWithStatus(eq("Python"), anySet(), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(), false));
        when(pan.searchWithStatus(eq("资料"), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("Python 自动化教程.pdf"), hit("Java 自动化教程.pdf")), false));

        var reply = service.reply("资料 Python", "user", "");

        assertTrue(reply.contains("Python 自动化教程.pdf"));
        assertFalse(reply.contains("Java 自动化教程.pdf"));
        verify(pan).searchWithStatus(eq("资料"), anySet(), eq(300));
        verifyNoInteractions(transfers);
    }

    @Test void choiceBoundToUserAndRecheckedBeforeTransfer() {
        var digest = "a".repeat(40);
        when(grants.digest("fixture")).thenReturn(digest);
        when(transfers.isReady()).thenReturn(true);
        when(pan.searchWithStatus(eq("红楼梦"), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("红楼梦.epub"), hit("红楼梦 电视剧 1080p")), true));
        var reply = service.reply("电子书 红楼梦", "alice", "");
        assertTrue(reply.contains("部分来源暂不可用"));
        assertFalse(reply.contains("电视剧"));
        var command = reply.lines().filter(line -> line.startsWith("转存资料 ")).findFirst().orElseThrow();
        assertTrue(service.reply(command, "bob", "").contains("无效"));
        assertTrue(service.reply(command, "alice", "").contains("无效"));
        verify(transfers, never()).selectMaterial(any(), any(), any(), any());
        when(grants.approved("fixture", digest)).thenReturn(true);
        service.reply(command, "alice", "");
        verify(transfers).selectMaterial("alice", "https://www.guangyapan.com/s/fixture", null, digest);
    }
}
