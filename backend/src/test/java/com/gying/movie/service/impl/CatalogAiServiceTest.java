package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CatalogAiServiceTest {
    @Test void naturalTitleSearchRemovesPrefixAndSeriesRequest() {
        assertEquals("蜘蛛侠",CatalogAiService.intent("我想看蜘蛛侠").keyword());
        assertEquals("蜘蛛侠",CatalogAiService.intent("蜘蛛侠系列电影").keyword());
        assertEquals("蜘蛛侠",CatalogAiService.intent("帮我搜索 《蜘蛛侠》").keyword());
        assertEquals("Spider-Man",CatalogAiService.intent("search Spider-Man").keyword());
        assertEquals("n",CatalogAiService.intent("Batman").keyword().substring(5));
    }
    @Test void preferenceConstraintsAndFollowupsKeepSeparateRoutes() {
        var intent=CatalogAiService.intent("推荐2023年的高分科幻动作电影");
        assertTrue(intent.recommend());assertEquals(2023,intent.constraints().year());
        assertEquals(Set.of("科幻","动作"),intent.constraints().genres());assertEquals(8,intent.constraints().minRating());
        assertTrue(CatalogAiService.intent("推荐剧情电影").recommend());
        assertFalse(CatalogAiService.intent("爱情公寓").recommend());
        assertNull(CatalogAiService.intent("这部电影有哪些资源"));
        assertNull(CatalogAiService.intent("删除所有蜘蛛侠"));
        assertNull(CatalogAiService.intent("为什么没有结果"));
    }
    @SuppressWarnings("unchecked")
    @Test void paginationPreservesCompleteCountAndEscapesWildcards() {
        var jdbc=mock(JdbcTemplate.class);var service=new CatalogAiService(jdbc,new ObjectMapper());
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(),any(),any(),any())).thenReturn(41L);
        when(jdbc.query(anyString(),any(RowMapper.class),any(Object[].class))).thenReturn(List.of());
        var result=service.search("蜘蛛侠%_",3,20);
        assertEquals(41,result.path("catalog").path("total").asInt());
        assertEquals(3,result.path("catalog").path("pages").asInt());
        assertEquals(3,result.path("catalog").path("page").asInt());
        verify(jdbc).queryForObject(contains("deleted_at IS NULL"),eq(Long.class),eq("%蜘蛛侠!%!_%"),eq("%蜘蛛侠!%!_%"),eq("%蜘蛛侠!%!_%"),eq("%蜘蛛侠!%!_%"));
        assertThrows(ResponseStatusException.class,()->service.search(" ",1,20));
    }
    @SuppressWarnings("unchecked")
    @Test void actualUserQueriesNeverFallThroughToSentenceTitleLookup() {
        var jdbc=mock(JdbcTemplate.class);var mapper=new ObjectMapper();var service=new CatalogAiService(jdbc,mapper);
        var mystery=new CatalogRecommendationEngine.Film("m","悬疑样本",null,2024,"mv",null,null,List.of("悬疑"),List.of(),List.of("小罗伯特·唐尼"),8.5,1,0);
        when(jdbc.query(anyString(),any(RowMapper.class))).thenReturn(List.of(mystery));
        for(String query:List.of("想看几部高分悬疑片","小罗伯特唐尼演的片","推荐像《记忆碎片》的电影","不要那位导演","只要前面的喜剧")) {
            assertNull(service.answer(1L,mapper.createObjectNode().put("message",query)),query);
        }
        verify(jdbc,never()).queryForObject(contains("LIKE"),eq(Long.class),any(),any(),any(),any());
        assertNull(service.answer(1L,mapper.createObjectNode().put("message","这部电影剧情是什么")));
        assertNull(service.answer(1L,mapper.createObjectNode().put("message","联网查询星际穿越剧情")));
    }
    @SuppressWarnings("unchecked")
    @Test void relatedReusesSnapshotSeedAndCachesWithinSnapshot() {
        var jdbc = mock(JdbcTemplate.class);
        var service = new CatalogAiService(jdbc, new ObjectMapper());
        var seed = new CatalogRecommendationEngine.Film("seed", "Seed", null, 2022, "mv", null, null,
                List.of("Sci-Fi"), List.of("Nolan"), List.of("ActorA"), 8.5, 50, 1, "", "", List.of("US"), List.of("en"), 120);
        var peer = new CatalogRecommendationEngine.Film("peer", "Peer", null, 2021, "mv", null, null,
                List.of("Sci-Fi"), List.of("Nolan"), List.of("ActorA"), 8.2, 40, 1, "", "", List.of("US"), List.of("en"), 115);
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of(seed, peer));
        when(jdbc.query(anyString(), any(RowMapper.class), eq("missing"))).thenReturn(List.of());

        var first = service.related("seed", 8);
        var second = service.related("seed", 8);
        assertEquals(1, first.size());
        assertEquals("peer", first.get(0).path("id").asText());
        assertEquals(first, second);
        verify(jdbc, times(1)).query(anyString(), any(RowMapper.class));
        verify(jdbc, never()).query(anyString(), any(RowMapper.class), eq("seed"));
        assertThrows(ResponseStatusException.class, () -> service.related("missing", 8));
    }

    @SuppressWarnings("unchecked")
    @Test void evictIdleCachesClearsIdleIndexesAndSnapshotWhilePreservingActiveData() {
        var jdbc = mock(JdbcTemplate.class);
        var service = new CatalogAiService(jdbc, new ObjectMapper());
        var seed = new CatalogRecommendationEngine.Film("seed", "星际探索", "Interstellar", 2022, "mv", null, null,
                List.of("科幻"), List.of("诺兰"), List.of("马修"), 8.5, 50, 1, "宇航员在太空航行", "", List.of("美国"), List.of("英语"), 120);
        var peer = new CatalogRecommendationEngine.Film("peer", "火星救援", "Martian", 2021, "mv", null, null,
                List.of("科幻"), List.of("雷德利"), List.of("马特"), 8.2, 40, 1, "太空求生故事", "", List.of("美国"), List.of("英语"), 115);
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of(seed, peer));

        service.evictIdleCaches();
        assertNull(org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));

        assertEquals(1, service.related("seed", 8).size());
        assertTrue(service.naturalSearch("太空", 1, 10).path("catalog").path("total").asInt() >= 1);
        assertTrue(service.recommendations(1L, CatalogRecommendationEngine.Constraints.none(), 5)
                .path("catalog").path("total").asInt() >= 1);

        Object snap = org.springframework.test.util.ReflectionTestUtils.getField(service, "cached");
        assertNotNull(snap);
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "text"));
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "features"));

        service.evictIdleCaches();
        assertSame(snap, org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "text"));
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "features"));

        long staleIndex = System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(16);
        org.springframework.test.util.ReflectionTestUtils.setField(snap, "lastTextAccessNanos", staleIndex);
        service.evictIdleCaches();
        assertNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "text"));
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "features"));
        assertSame(snap, org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));

        org.springframework.test.util.ReflectionTestUtils.setField(snap, "lastFeaturesAccessNanos", staleIndex);
        service.evictIdleCaches();
        assertNull(org.springframework.test.util.ReflectionTestUtils.getField(snap, "features"));
        assertSame(snap, org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));

        org.springframework.test.util.ReflectionTestUtils.setField(service, "lastAccessNanos",
                System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(31));
        service.evictIdleCaches();
        assertNull(org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));
        assertEquals(0L, org.springframework.test.util.ReflectionTestUtils.getField(service, "refreshed"));

        assertTrue(service.naturalSearch("太空", 1, 10).path("catalog").path("total").asInt() >= 1);
        assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(service, "cached"));
    }
}
