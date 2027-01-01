package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.mapper.MovieMetadataMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MovieHomeServiceTest {
    @Test
    void oneLoadKeepsIndependentRanksTotalsCardsAndTheCompleteCarouselSummary() throws Exception {
        var movies = mock(MovieMetadataMapper.class);
        var mapper = new ObjectMapper();
        String summary = "完整剧情资料。".repeat(300);
        Map<String, Object> first = row("first", "MV", "mv", 2, 1, 61, summary);
        Map<String, Object> second = row("second", "mv", "mv", 1, 2, 61, summary);
        Map<String, Object> television = row("tv-first", "tv", "tv", 3, 1, 1, summary);
        when(movies.selectHomeCards()).thenReturn(List.of(first, second, television));
        var service = new MovieHomeService(movies, mapper, "/media/");
        assertNull(service.cachedShelf("mv"));
        verifyNoInteractions(movies);
        var result = service.home();
        assertSame(result.mv(), service.cachedShelf("mv"));
        assertSame(result.tv(), service.cachedShelf("tv"));
        assertSame(result.ac(), service.cachedShelf("ac"));
        assertNull(service.cachedShelf("unknown"));
        assertSame(result, service.home());
        verify(movies, times(1)).selectHomeCards();
        assertEquals(List.of("second", "first", "tv-first"), result.recentHot().getRecords().stream().map(card -> card.id()).toList());
        assertEquals(List.of("first", "second"), result.mv().getRecords().stream().map(card -> card.id()).toList());
        assertEquals(61, result.mv().getTotal());
        assertEquals(3, result.mv().getPages());
        assertEquals(30, result.mv().getSize());
        assertEquals(8, result.recentHot().getSize());
        assertEquals(summary, result.recentHot().getRecords().get(0).summary());
        assertNull(result.mv().getRecords().get(0).summary());
        assertEquals("MV", result.mv().getRecords().get(0).category());
        assertEquals("/media/mv/first.jpg", result.mv().getRecords().get(0).posterUrl());
        var serialized = mapper.valueToTree(result.mv().getRecords().get(0));
        assertFalse(serialized.has("summary"));
        assertFalse(serialized.has("actors"));
        assertEquals(List.of("科幻"), result.mv().getRecords().get(0).genres());
        assertEquals(0, result.ac().getTotal());
    }

    @Test
    void emptyCatalogRetainsAllFourPageContracts() {
        var movies = mock(MovieMetadataMapper.class);
        when(movies.selectHomeCards()).thenReturn(List.of());
        var result = new MovieHomeService(movies, new ObjectMapper(), "/media/").home();
        for (var page : List.of(result.recentHot(), result.mv(), result.tv(), result.ac())) {
            assertTrue(page.getRecords().isEmpty());
            assertEquals(0, page.getTotal());
            assertEquals(0, page.getPages());
            assertEquals(1, page.getCurrent());
        }
    }

    private Map<String, Object> row(String id, String category, String group, int overall, int ranked, int total, String summary) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", id); row.put("title_cn", id); row.put("category", category); row.put("category_group", group);
        row.put("overall_rank", overall); row.put("category_rank", ranked); row.put("overall_total", 62);
        row.put("category_total", total); row.put("summary", summary); row.put("poster_url", "mv/" + id + ".jpg");
        row.put("genres", "[\"科幻\"]");
        return row;
    }
}
