package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CatalogSnapshotServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AtomicLong clock = new AtomicLong(1);
    private final CatalogSnapshotService catalog = new CatalogSnapshotService(jdbc, mapper, clock::get);
    private final AtomicReference<String> summary = new AtomicReference<>("宇航员穿越太空，寻找回家的路。");
    private final AtomicReference<String> directors = new AtomicReference<>("[\"导演\"]");

    CatalogSnapshotServiceTest() throws Exception {
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(call -> {
            ResultSet row = mock(ResultSet.class);
            Map<String, String> values = Map.ofEntries(Map.entry("id", "fixture"), Map.entry("title_cn", "星际样本"),
                    Map.entry("title_en", "Fixture"), Map.entry("category", "mv"), Map.entry("poster_url", "mv/fixture.jpg"),
                    Map.entry("genres", "[\"科幻\"]"), Map.entry("directors", "[\"导演\"]"), Map.entry("actors", "[\"演员\"]"),
                    Map.entry("regions", "[\"中国\"]"), Map.entry("languages", "[\"中文\"]"), Map.entry("runtime", "118分钟"));
            when(row.getString(anyString())).thenAnswer(argument -> switch ((String) argument.getArgument(0)) {
                case "summary" -> summary.get();
                case "directors" -> directors.get();
                default -> values.get(argument.getArgument(0));
            });
            when(row.getObject("year")).thenReturn(2026);
            when(row.getObject("douban_score")).thenReturn(8.5);
            when(row.getDouble("douban_score")).thenReturn(8.5);
            when(row.getInt("resources")).thenReturn(1);
            return List.of(((RowMapper<?>) call.getArgument(1)).mapRow(row, 0));
        });
    }

    @Test
    void allConsumersShareOneLoadAndOneLazyTextIndex() {
        var ai = new CatalogAiService(jdbc, mapper);
        var research = new CatalogResearchService(jdbc, mapper);
        var search = new CatalogSearchIndexService(jdbc, mapper);
        for (Object service : List.of(ai, research, search)) ReflectionTestUtils.setField(service, "sharedCatalog", catalog);
        var source = catalog.current();
        assertNull(ReflectionTestUtils.getField(source, "text"));
        assertNull(ReflectionTestUtils.getField(source, "features"));
        assertEquals(List.of("fixture"), search.findMatchingIds("演员"));
        assertEquals(List.of("科幻"), search.filterOptions("mv").get("genres"));
        var natural = ai.naturalSearch("科幻", 1, 20);
        assertEquals("fixture", natural.path("evidence").get(0).path("movies").get(0).path("id").asText());
        var request = mapper.createObjectNode();
        request.putObject("plan").put("intent", "search").put("semanticText", "太空");
        assertEquals("fixture", research.query(request, mapper.createObjectNode()).path("movies").get(0).path("id").asText());
        assertSame(source, ReflectionTestUtils.getField(source.aiView(), "shared"));
        assertSame(source, ReflectionTestUtils.getField(source.researchView(), "shared"));
        assertNull(ReflectionTestUtils.getField(ai, "cached"));
        assertNull(ReflectionTestUtils.getField(research, "cached"));
        assertNull(ReflectionTestUtils.getField(source.aiView(), "text"));
        assertNull(ReflectionTestUtils.getField(source.researchView(), "lexical"));
        assertNotNull(ReflectionTestUtils.getField(source, "text"));
        assertNull(ReflectionTestUtils.getField(source, "features"));
        verify(jdbc, times(1)).query(contains("FROM movie_metadata m"), any(RowMapper.class));
    }

    @Test
    void exportedDocumentsKeepNullRatingsIdentityAndTheOriginalFingerprint() {
        var snapshot = catalog.current();
        var document = snapshot.documents().get(0);
        assertEquals(summary.get(), document.path("summary").asText());
        assertFalse(document.has("imdbScore"));
        assertEquals(8.5, document.path("doubanScore").asDouble());
        assertEquals(1, document.path("resourceCount").asInt());
        assertEquals(118, document.path("runtimeMinutes").asInt());
        assertTrue(document.has("mediaIdentity"));
        assertEquals(CatalogResearchService.fingerprint(document.path("embeddingText").asText()), document.path("fingerprint").asText());
        var research = new CatalogResearchService(jdbc, mapper);
        ReflectionTestUtils.setField(research, "sharedCatalog", catalog);
        var exported = research.documents(1, 20);
        ((com.fasterxml.jackson.databind.node.ObjectNode) exported.path("documents").get(0)).put("summary", "caller mutation");
        assertEquals(summary.get(), snapshot.documents().get(0).path("summary").asText());
    }

    @Test
    void invalidationRefreshesAllConsumersButUnchangedRowsKeepDerivedIndexes() {
        var before = catalog.current();
        var index = before.text();
        catalog.invalidate();
        assertSame(before, catalog.current());
        assertSame(index, catalog.current().text());
        summary.set("一家人经营旅馆。");
        catalog.invalidate();
        var after = catalog.current();
        assertNotSame(before, after);
        assertNotSame(index, after.text());
        assertEquals(summary.get(), after.documents().get(0).path("summary").asText());
    }

    @Test
    void scheduledReconciliationFindsChangesThatKeepTheWatermarkUnchanged() {
        var before = catalog.current();
        summary.set("同一秒内更新的简介。");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        assertNotSame(before, catalog.current());
        assertEquals(summary.get(), catalog.current().documents().get(0).path("summary").asText());
        verify(jdbc, never()).queryForMap(anyString());
    }

    @Test
    void searchKeepsItsExistingOutageFallbackWhileResearchRefreshRemainsFailClosed() {
        catalog.current();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        when(jdbc.query(anyString(), any(RowMapper.class))).thenThrow(new DataAccessResourceFailureException("fixture outage"));
        assertEquals(List.of("fixture"), catalog.findMatchingIds("演员"));
        assertEquals(List.of("科幻"), catalog.filterOptions("mv").get("genres"));
        assertThrows(DataAccessResourceFailureException.class, catalog::current);
        verify(jdbc, times(2)).query(anyString(), any(RowMapper.class));
    }

    @Test
    void concurrentRefreshLoadsOnceAndPublishesACompleteGeneration() throws Exception {
        var before = catalog.current();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            return List.of();
        });
        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        var first = CompletableFuture.supplyAsync(catalog::current);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var second = CompletableFuture.supplyAsync(catalog::current);
        assertFalse(first.isDone());
        assertEquals(1, before.films().size());
        release.countDown();
        var after = first.get(3, TimeUnit.SECONDS);
        assertSame(after, second.get(3, TimeUnit.SECONDS));
        assertNotSame(before, after);
        assertTrue(after.films().isEmpty());
        verify(jdbc, times(2)).query(anyString(), any(RowMapper.class));
    }

    @Test
    void unchangedRefreshReusesRowsAndIndexesWithoutReparsingJson() throws Exception {
        ObjectMapper observed = spy(new ObjectMapper());
        var source = new CatalogSnapshotService(jdbc, observed, clock::get);
        var before = source.current();
        var text = before.text();
        var documents = before.documents();
        clearInvocations(observed);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        assertSame(before, source.current());
        assertSame(text, source.current().text());
        assertSame(documents, source.current().documents());
        verify(observed, never()).readTree(anyString());
        verify(observed, never()).readValue(anyString(), any(com.fasterxml.jackson.core.type.TypeReference.class));
        verify(jdbc, times(2)).query(anyString(), any(RowMapper.class));
    }

    @Test
    void idleConsumersDoNotRetainAReplacedGeneration() {
        var ai = new CatalogAiService(jdbc, mapper);
        var research = new CatalogResearchService(jdbc, mapper);
        for (Object service : List.of(ai, research)) ReflectionTestUtils.setField(service, "sharedCatalog", catalog);
        ai.naturalSearch("科幻", 1, 20);
        research.documents(1, 20);
        var before = catalog.current();
        assertSame(before.aiView(), before.aiView());
        assertSame(before.researchView(), before.researchView());
        summary.set("下一代片库内容。");
        catalog.invalidate();
        var after = catalog.current();
        assertNotSame(before, after);
        assertNull(ReflectionTestUtils.getField(after, "aiView"));
        assertNull(ReflectionTestUtils.getField(after, "researchView"));
        assertNull(ReflectionTestUtils.getField(ai, "cached"));
        assertNull(ReflectionTestUtils.getField(research, "cached"));
    }

    @Test
    void malformedArrayInputKeepsEmptyResearchArraysAndRawKeywordMatching() {
        directors.set("not-json");
        catalog.invalidate();
        var snapshot = catalog.current();
        assertEquals(List.of(), snapshot.films().get(0).directors());
        assertTrue(snapshot.documents().get(0).path("directors").isArray());
        assertTrue(snapshot.documents().get(0).path("directors").isEmpty());
        assertEquals(List.of(), snapshot.researchFilms().get(0).directors());
        assertEquals(List.of("fixture"), catalog.findMatchingIds("not-json"));
        assertEquals(1, snapshot.researchText().recall("太空", ignored -> true, 10).size());
    }

    @Test
    void productionConsumersKeepTheirExistingIndexesUntilSharedSnapshotIsEnabled() {
        var context = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(ObjectMapper.class, () -> mapper)
                .withUserConfiguration(CatalogSnapshotService.class, CatalogAiService.class,
                        CatalogResearchService.class, CatalogSearchIndexService.class);
        context.run(application -> {
            assertTrue(application.getBeansOfType(CatalogSnapshotService.class).isEmpty());
            for (Class<?> consumer : List.of(CatalogAiService.class, CatalogResearchService.class, CatalogSearchIndexService.class)) {
                assertNull(ReflectionTestUtils.getField(application.getBean(consumer), "sharedCatalog"));
            }
        });
        context.withPropertyValues("app.catalog.shared-snapshot.enabled=true").run(application -> {
            var shared = application.getBean(CatalogSnapshotService.class);
            for (Class<?> consumer : List.of(CatalogAiService.class, CatalogResearchService.class, CatalogSearchIndexService.class)) {
                assertSame(shared, ReflectionTestUtils.getField(application.getBean(consumer), "sharedCatalog"));
            }
        });
    }
}
