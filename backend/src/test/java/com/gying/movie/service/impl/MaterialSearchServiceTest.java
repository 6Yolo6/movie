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
        assertFalse(reply.contains(OWN));
        verifyNoInteractions(transfers);
        assertTrue(service.choose("user", 1, "").text().contains(OWN));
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
        assertFalse(reply.contains(OWN));
        verifyNoInteractions(transfers);
        assertTrue(service.choose("user", 1, "").text().contains(OWN));
        verify(transfers).select(anyString(), any(), any());
    }

    @Test void onlySelectionReturnsVerifiedOwnLinkAndTime() {
        successfulTransfer();
        when(pan.searchWithStatus(eq("红楼梦"), eq(java.util.Set.of("QUARK", "BAIDU")), anyInt()))
                .thenReturn(new PanSouClient.SearchResult(List.of(hit("红楼梦.epub"), hit("红楼梦 电视剧 1080p")), true));
        String reply = service.reply("电子书 红楼梦", "alice", "").text();
        assertTrue(reply.contains("1. 红楼梦.epub [夸克]"));
        verifyNoInteractions(transfers);
        var chosen = service.choose("alice", 1, "");
        assertNotNull(chosen.expiresAt());
        assertTrue(chosen.text().contains(OWN) && chosen.text().contains("提取码：1234") && chosen.text().contains("临时分享至北京时间"));
        assertTrue(reply.contains("部分来源暂不可用"));
        assertFalse(reply.contains("电视剧") || reply.contains("授权") || reply.contains("fixture"));
        assertFalse(MaterialSearchService.isCommand("转存资料 abc12345"));
    }

    @Test void onlyExplicitSelectionResumesTheExistingTransfer() {
        var book = hit("红楼梦.epub");
        book.setProvider("BAIDU");
        book.setUrl("https://pan.baidu.com/s/1book");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(book), false));
        when(transfers.resume(anyString(), any())).thenReturn(new MaterialTransferService.Result(
                MaterialTransferService.Status.READY, "红楼梦.epub", "BAIDU",
                "https://pan.baidu.com/s/1owned?pwd=1234", "1234", System.currentTimeMillis() + 60_000));

        assertFalse(service.reply("电子书 红楼梦", "alice", "").text().contains("http"));
        verifyNoInteractions(transfers);
        String reply = service.choose("alice", 1, "").text();
        assertTrue(reply.contains("/s/1owned") && reply.contains("提取码：1234"));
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
        verifyNoInteractions(transfers);
        assertTrue(service.choose("alice", 1, "").text().contains("同一序号"));
        verify(transfers, times(1)).select(anyString(), any(), any());
    }

    @Test void expiredOrNewlyBlockedCandidateCannotBeTransferred() {
        var clock = mock(java.time.Clock.class);
        var start = java.time.Instant.now();
        when(clock.instant()).thenReturn(start);
        var sut = new MaterialSearchService(pan, transfers, clock);
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(hit("猎魔人全集.epub")), false));
        sut.reply("电子书 猎魔人", "alice", "");
        assertTrue(sut.hasChoices("alice"));
        assertTrue(sut.choose("alice", 1, "全集").text().contains("不可用"));
        sut.reply("电子书 猎魔人", "alice", "");
        when(clock.instant()).thenReturn(start.plusSeconds(300));
        assertFalse(sut.hasChoices("alice"));
        assertTrue(sut.choose("alice", 1, "").text().contains("过期"));
        verifyNoInteractions(transfers);
    }

    @Test void rejectedBeforeWriteNeverTriesAnotherDriveWithoutSelection() {
        var alternative = hit("考研数学讲义.pdf");
        alternative.setProvider("BAIDU");
        alternative.setUrl("https://pan.baidu.com/s/1safe");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(new PanSouClient.SearchResult(
                List.of(hit("考研数学.pdf"), alternative), false));
        when(transfers.select(anyString(), any(), any())).thenReturn(MaterialTransferService.Result.pending(MaterialTransferService.Status.SKIP),
                new MaterialTransferService.Result(MaterialTransferService.Status.READY, "考研数学讲义", "BAIDU",
                        "https://pan.baidu.com/s/1owned?pwd=1234", "1234", System.currentTimeMillis() + 60_000));
        String reply = service.reply("考研 数学", "web:alice", "").text();
        assertTrue(reply.contains("2. 考研数学讲义.pdf [百度]"));
        assertNull(service.choose("alice", 1, ""));
        assertTrue(service.choose("web:alice", 3, "").text().contains("无效"));
        verifyNoInteractions(transfers);
        assertTrue(service.choose("web:alice", 1, "").text().contains("其他序号"));
        verify(transfers, times(1)).select(anyString(), any(), any());
        assertTrue(service.choose("web:alice", 2, "").text().contains("/s/1owned"));
        verify(transfers).select(anyString(), argThat(c -> "BAIDU".equals(c.provider())), any());
        var keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(transfers, times(2)).select(keys.capture(), any(), any());
        assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        assertFalse(reply.contains("fixture") || reply.contains("1safe"));
    }

    @Test void filteringKeepsNumbersAndDeadlineAndDoesNotChangeTheRetrySource() {
        var clock = mock(java.time.Clock.class);
        var start = java.time.Instant.now();
        when(clock.instant()).thenReturn(start);
        var sut = new MaterialSearchService(pan, transfers, clock);
        var alternative = hit("考研政治真题.pdf");
        alternative.setProvider("BAIDU");
        alternative.setUrl("https://pan.baidu.com/s/1alternative");
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(hit("考研政治讲义.pdf"), alternative), false));
        when(transfers.select(anyString(), any(), any())).thenReturn(
                MaterialTransferService.Result.pending(MaterialTransferService.Status.WAITING));

        sut.reply("考研 政治", "reader", "");
        when(clock.instant()).thenReturn(start.plusSeconds(280));
        String reply = sut.filter("reader", "BAIDU", "").text();
        assertTrue(reply.contains("2. 考研政治真题.pdf [百度]"));
        assertFalse(reply.contains("讲义") || reply.contains("http"));
        assertTrue(sut.choose("reader", 1, "").text().contains("无效"));
        assertTrue(sut.filter("reader", "XUNLEI", "").text().contains("仍显示原列表"));
        verifyNoInteractions(transfers);

        sut.choose("reader", 2, "");
        var key = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(transfers).select(key.capture(), argThat(c -> c.source().endsWith("/s/1alternative")), any());
        when(transfers.resume(eq(key.getValue()), any())).thenReturn(
                MaterialTransferService.Result.pending(MaterialTransferService.Status.WAITING));
        sut.choose("reader", 2, "");
        verify(transfers, times(2)).resume(eq(key.getValue()), any());
        verify(transfers, times(1)).select(anyString(), any(), any());
        when(clock.instant()).thenReturn(start.plusSeconds(300));
        assertFalse(sut.hasChoices("reader"));
        sut.prune();
        assertNull(sut.choose("reader", 2, ""));
    }

    @Test void bareDriveAddressesAndCodesInTitlesAreNotDisplayed() {
        when(pan.searchWithStatus(anyString(), anySet(), anyInt())).thenReturn(
                new PanSouClient.SearchResult(List.of(hit("Python.pdf pan.baidu.com/s/fixture"),
                        hit("Python.pdf pan.quark.cn/s/fixture"), hit("Python.pdf pwd=fixture")), false));
        assertFalse(service.reply("资料 Python", "reader", "").text().contains("fixture"));
        assertFalse(service.hasChoices("reader"));
        verifyNoInteractions(transfers);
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
