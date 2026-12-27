package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gying.movie.client.PanSouClient;
import com.gying.movie.dto.DiscoveredResource;
import java.util.List;
import org.junit.jupiter.api.Test;

class MaterialSearchServiceTest {
    private final PanSouClient pan = mock(PanSouClient.class);
    private final MaterialTransferService transfers = mock(MaterialTransferService.class);
    private final MaterialSearchService service = new MaterialSearchService(pan, transfers);
    private static final String OWN = "https://pan.quark.cn/s/owned?pwd=1234";

    private void successfulTransfer() {
        when(transfers.select(anyString(), any(), any())).thenAnswer(call -> {
            MaterialSearchService.Candidate item = call.getArgument(1);
            return new MaterialTransferService.Result(MaterialTransferService.Status.READY, item.title(), "QUARK",
                    OWN, "1234", System.currentTimeMillis() + 60_000);
        });
    }

    private DiscoveredResource hit(String title) {
        var hit = new DiscoveredResource();
        hit.setTitle(title);
        hit.setProvider("QUARK");
        hit.setUrl("https://pan.quark.cn/s/fixture");
        hit.setSource("PANSOU");
        return hit;
    }

    @Test void fallbackStillRequiresQueryAndYear() {
        when(pan.searchWithStatus(eq("考公 2026 行测"), anySet(), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(), false));
        when(pan.searchWithStatus(eq("考公"), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("2026 行测.pdf"), hit("2025 行测.pdf"), hit("2026 申论.pdf")), false));
        successfulTransfer();
        var reply = service.reply("考公 2026 行测", "user", "").text();
        assertTrue(reply.contains("2026 行测.pdf"));
        assertFalse(reply.contains("2025 行测.pdf"));
        assertFalse(reply.contains("申论"));
        assertFalse(reply.contains("转存资料"));
        assertFalse(reply.contains("/s/fixture"));
        assertTrue(reply.contains(OWN));
        verify(transfers).select(anyString(), any(), any());
    }

    @Test void genericMaterialsRetryTheCategoryAndKeepTheRequestedTitle() {
        when(pan.searchWithStatus(eq("Python"), anySet(), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(), false));
        when(pan.searchWithStatus(eq("资料"), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("Python 自动化教程.pdf"), hit("Java 自动化教程.pdf")), false));

        successfulTransfer();
        var reply = service.reply("资料 Python", "user", "").text();

        assertTrue(reply.contains("Python 自动化教程.pdf"));
        assertFalse(reply.contains("Java 自动化教程.pdf"));
        verify(pan).searchWithStatus(eq("资料"), anySet(), eq(300));
        assertTrue(reply.contains(OWN));
        verify(transfers).select(anyString(), any(), any());
    }

    @Test void automaticReplyContainsOnlyVerifiedOwnLinkAndTime() {
        successfulTransfer();
        when(pan.searchWithStatus(eq("红楼梦"), eq(java.util.Set.of("QUARK", "BAIDU")), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(hit("红楼梦.epub"), hit("红楼梦 电视剧 1080p")), true));
        String reply = service.reply("电子书 红楼梦", "alice", "").text();
        assertTrue(reply.contains(OWN) && reply.contains("提取码：1234") && reply.contains("临时分享至北京时间"));
        assertTrue(reply.contains("部分来源暂不可用"));
        assertFalse(reply.contains("电视剧") || reply.contains("授权") || reply.contains("fixture"));
        assertFalse(MaterialSearchService.isCommand("转存资料 abc12345"));
    }

    @Test void retryResumesTheExistingTransferBeforeSearchingPanSouAgain() {
        when(transfers.resume(anyString(), any())).thenReturn(new MaterialTransferService.Result(
                MaterialTransferService.Status.READY, "红楼梦.epub", "BAIDU",
                "https://pan.baidu.com/s/1owned?pwd=1234", "1234", System.currentTimeMillis() + 60_000));

        String reply = service.reply("电子书 红楼梦", "alice", "").text();

        assertTrue(reply.contains("/s/1owned") && reply.contains("提取码：1234"));
        verifyNoInteractions(pan);
        verify(transfers, never()).select(anyString(), any(), any());
    }

    @Test void failedTransfersNeverRevealSourcesOrTokensAndStopOnUncertainWrite() {
        var alternative = hit("考研数学讲义.pdf");
        alternative.setProvider("BAIDU");
        alternative.setUrl("https://pan.baidu.com/s/1safe?pwd=1234");
        var guangya = hit("考研数学资料");
        guangya.setProvider("GUANGYA");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("考研数学.pdf"), alternative, guangya), false));
        when(transfers.select(anyString(), any(), any())).thenReturn(MaterialTransferService.Result.pending(MaterialTransferService.Status.WAITING));
        String reply = service.reply("考研 数学", "alice", "").text();
        assertFalse(reply.contains("http") || reply.contains("1234") || reply.contains("授权"));
        verify(transfers, times(1)).select(anyString(), any(), any());
    }

    @Test void skippedRecoveryContinuesTheSearch() {
        when(transfers.resume(anyString(), any())).thenReturn(MaterialTransferService.Result.pending(MaterialTransferService.Status.SKIP));
        when(pan.searchWithStatus(eq("红楼梦"), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(hit("红楼梦.epub")), false));
        successfulTransfer();
        assertTrue(service.reply("电子书 红楼梦", "alice", "").text().contains(OWN));
    }

    @Test void rejectedBeforeWriteTriesAnotherDrive() {
        var alternative = hit("考研数学讲义.pdf");
        alternative.setProvider("BAIDU");
        alternative.setUrl("https://pan.baidu.com/s/1safe");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("考研数学.pdf"), alternative), false));
        when(transfers.select(anyString(), any(), any())).thenReturn(MaterialTransferService.Result.pending(MaterialTransferService.Status.SKIP),
                new MaterialTransferService.Result(MaterialTransferService.Status.READY, "考研数学讲义", "BAIDU",
                        "https://pan.baidu.com/s/1owned?pwd=1234", "1234", System.currentTimeMillis() + 60_000));
        String reply = service.reply("考研 数学", "web:alice", "").text();
        assertTrue(reply.contains("/s/1owned"));
        assertFalse(reply.contains("fixture") || reply.contains("1safe"));
    }

    @Test void disallowedTitleAndLookalikeHostCannotEnterTransfer() {
        var fake = hit("Python.pdf");
        fake.setUrl("https://pan.quark.cn.invalid/s/foo");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(fake, hit("Python.pdf https://other.invalid"), hit("Python.pdf 广告")), false));
        assertFalse(service.reply("资料 Python", "web:alice", "广告").text().contains("http"));
        verify(transfers, never()).select(anyString(), any(), any());
    }

    @Test void conflictingBaiduCodesAreRejectedBeforeTransfer() {
        var conflicting = hit("Python 自动化教程.pdf");
        conflicting.setProvider("BAIDU");
        conflicting.setUrl("https://pan.baidu.com/s/1safe?pwd=AB12");
        conflicting.setCode("CD34");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(conflicting), false));

        String reply = service.reply("资料 Python", "web:alice", "").text();

        assertFalse(reply.contains("http") || reply.contains("AB12") || reply.contains("CD34"));
        verify(transfers, never()).select(anyString(), any(), any());
    }
}
