package com.gying.movie.service.impl;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static com.gying.movie.service.impl.CatalogRecommendationEngine.Film;
import static org.junit.jupiter.api.Assertions.*;

class CatalogTextIndexTest {
    private static Film film(String id, String titleCn, String titleEn, List<String> genres,
                             List<String> directors, List<String> actors, double rating, String summary) {
        return new Film(id, titleCn, titleEn, 2024, "mv", "poster/" + id + ".jpg", "",
                genres, directors, actors, rating, 10, 1, summary, "", List.of("美国"), List.of("英语"), 120);
    }

    @Test
    void csrIndexMatchesDirectTermsConceptsAndEmptyQueriesDeterministically() {
        Film space = film("space", "星际探索", "Interstellar", List.of("科幻"), List.of("诺兰"),
                List.of("马修"), 9.2, "宇航员在太空和宇宙中寻找人类新家园。");
        Film detective = film("detective", "神探迷案", "Detective Story", List.of("悬疑"), List.of("王家卫"),
                List.of("梁朝伟"), 8.6, "侦探在古宅破案揭开真相。");
        CatalogTextIndex index = new CatalogTextIndex(List.of(space, detective));

        List<CatalogTextIndex.Hit> spaceHits = index.search(NaturalMovieQuery.parse("太空 宇航员"));
        assertEquals(1, spaceHits.size());
        assertEquals("space", spaceHits.get(0).movie().id());
        assertTrue(spaceHits.get(0).score() > 0D);
        assertTrue(spaceHits.get(0).reasons().stream().anyMatch(r -> r.contains("主题匹配：太空")));

        List<CatalogTextIndex.Hit> recallHits = index.recall("侦探 破案", f -> true, 5);
        assertEquals(1, recallHits.size());
        assertEquals("detective", recallHits.get(0).movie().id());

        assertTrue(index.search(NaturalMovieQuery.parse("完全不存在的词条xyz")).isEmpty());
        assertTrue(new CatalogTextIndex(List.of()).search(NaturalMovieQuery.parse("太空")).isEmpty());
    }

    @Test
    void forCatalogViewSharesFlatCsrArraysWhenTextMatchesAndRebuildsWhenDifferent() {
        Film ai = film("f1", "时间循环", "Loop", List.of("科幻"), List.of("导演甲"),
                List.of("演员甲"), 8.0, "主角陷入时间循环并寻找出口。");
        Film viewSameText = new Film("f1", "时间循环", "Loop", 2024, "mv", null, "",
                List.of("科幻"), List.of("导演甲"), List.of("演员甲"), 7.5, 0, 0,
                "主角陷入时间循环并寻找出口。", "", List.of("美国"), List.of("英语"), 120);
        Film viewDifferentText = new Film("f1", "时间循环", "Loop", 2024, "mv", null, "",
                List.of("科幻", "动作"), List.of("导演甲"), List.of("演员甲"), -1, 0, 0,
                "主角陷入时间循环并寻找出口。", "", List.of("美国"), List.of("英语"), 120);

        CatalogTextIndex original = new CatalogTextIndex(List.of(ai));
        CatalogTextIndex shared = original.forCatalogView(List.of(viewSameText));
        CatalogTextIndex rebuilt = original.forCatalogView(List.of(viewDifferentText));

        assertSame(ReflectionTestUtils.getField(original, "postings"), ReflectionTestUtils.getField(shared, "postings"));
        assertSame(ReflectionTestUtils.getField(original, "lengths"), ReflectionTestUtils.getField(shared, "lengths"));
        assertNotSame(ReflectionTestUtils.getField(original, "postings"), ReflectionTestUtils.getField(rebuilt, "postings"));

        var plan = NaturalMovieQuery.parse("时间循环");
        var sharedHits = shared.search(plan);
        assertEquals(1, sharedHits.size());
        assertSame(viewSameText, sharedHits.get(0).movie());
        assertEquals(original.search(plan).get(0).score(), sharedHits.get(0).score(), 0D);
        var recallHits = shared.recall("时间循环", ignored -> true, 5);
        assertEquals(1, recallHits.size());
        assertSame(viewSameText, recallHits.get(0).movie());
    }
}
