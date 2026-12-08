package com.gying.movie.service.impl;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static com.gying.movie.service.impl.CatalogRecommendationEngine.Film;
import static org.junit.jupiter.api.Assertions.*;

class CatalogTextIndexViewTest {
    private Film film(String id, double rating, String titleEn, String poster, List<String> genres) {
        return new Film(id, "太空旅程", titleEn, 2026, "mv", poster, "", genres, List.of("导演"),
                List.of("演员"), rating, 0, 0, "宇航员探索太空。", "", List.of(), List.of(), 100);
    }

    @Test
    void equivalentTextSharesPostingArraysWhileKeepingTheConsumersRatingAndFields() {
        Film ai = film("fixture", 0, null, "mv/fixture.jpg", List.of("科幻"));
        Film research = film("fixture", -1, "", null, List.of("科幻"));
        CatalogTextIndex original = new CatalogTextIndex(List.of(ai));
        CatalogTextIndex shared = original.forCatalogView(List.of(research));
        assertSame(ReflectionTestUtils.getField(original, "postings"), ReflectionTestUtils.getField(shared, "postings"));
        assertSame(ReflectionTestUtils.getField(original, "lengths"), ReflectionTestUtils.getField(shared, "lengths"));
        var plan = NaturalMovieQuery.parse("太空");
        var result = shared.recall("太空", ignored -> true, 10).get(0);
        assertSame(research, result.movie());
        assertEquals(new CatalogTextIndex(List.of(research)).search(plan), shared.search(plan));
        assertEquals(new CatalogTextIndex(List.of(research)).recall("太空", ignored -> true, 10), shared.recall("太空", ignored -> true, 10));
        assertEquals(original.recall("太空", ignored -> true, 10).get(0).score(), result.score());
        assertSame(original, original.forCatalogView(List.of(ai)));
    }

    @Test
    void differentTokenInputsBuildTheirOwnPostingsInsteadOfChangingResearchRecall() {
        Film ai = film("fixture", 0, null, "mv/fixture.jpg", List.of("科幻", "42"));
        Film research = film("fixture", -1, "", null, List.of("科幻"));
        CatalogTextIndex original = new CatalogTextIndex(List.of(ai));
        CatalogTextIndex view = original.forCatalogView(List.of(research));
        assertNotSame(ReflectionTestUtils.getField(original, "postings"), ReflectionTestUtils.getField(view, "postings"));
        assertEquals(new CatalogTextIndex(List.of(research)).recall("42", ignored -> true, 10), view.recall("42", ignored -> true, 10));
    }

    @Test
    void changedDocumentOrderCannotReusePostingDocumentNumbers() {
        Film first = film("first", 8, "", null, List.of("科幻"));
        Film second = film("second", 7, "", null, List.of("科幻"));
        CatalogTextIndex original = new CatalogTextIndex(List.of(first, second));
        CatalogTextIndex view = original.forCatalogView(List.of(second, first));
        assertNotSame(ReflectionTestUtils.getField(original, "postings"), ReflectionTestUtils.getField(view, "postings"));
        assertEquals(new CatalogTextIndex(List.of(second, first)).search(NaturalMovieQuery.parse("太空")),
                view.search(NaturalMovieQuery.parse("太空")));
    }
}
