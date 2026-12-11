package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

class MonitoringServiceResourcePageTest {
    private static final class CapturingJdbc extends JdbcTemplate {
        final List<String> sql = new ArrayList<>();
        final List<List<Object>> args = new ArrayList<>();
        long pageTotal = 3;
        @Override public Map<String, Object> queryForMap(String query, Object... values) {
            sql.add(query); args.add(Arrays.asList(values));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("total", 6L); row.put("normal", 2L); row.put("invalid", 1L);
            row.put("suspectedInvalid", 1L); row.put("unknown", 2L);
            return row;
        }
        @Override public <T> T queryForObject(String query, Class<T> type, Object... values) {
            sql.add(query); args.add(Arrays.asList(values));
            return type.cast(pageTotal);
        }
        @Override public List<Map<String, Object>> queryForList(String query, Object... values) {
            sql.add(query); args.add(Arrays.asList(values));
            return List.of(Map.of("id", 9L, "movie_id", "tv/VPL8", "movie_title", "单身即地狱第四季",
                    "movie_category", "tv", "gying_movie_key", "tv/VPL8", "link_status", "INVALID"));
        }
    }

    private final CapturingJdbc jdbc = new CapturingJdbc();
    private final MonitoringService service = new MonitoringService(jdbc, mock(StringRedisTemplate.class));

    @Test void summaryUsesTheSameBaseFilterButNotSelectedStatusAndPageIsBounded() {
        jdbc.pageTotal = 28;
        Map<String, Object> result = service.resourceHealthPage("QUARK", "单身", "INVALID", 2, 25);
        assertEquals(6L, ((Number) ((Map<?, ?>) result.get("summary")).get("total")).longValue());
        assertEquals(28L, ((Number) result.get("total")).longValue());
        assertEquals(2, result.get("page"));
        assertEquals(25, result.get("size"));
        assertEquals(2L, result.get("pages"));
        assertEquals("INVALID", result.get("linkStatus"));
        assertEquals(3, jdbc.sql.size());
        assertTrue(jdbc.sql.get(0).contains("resource_link rl LEFT JOIN movie_metadata mm"));
        assertTrue(jdbc.sql.get(0).contains("rl.provider=?"));
        assertTrue(jdbc.sql.get(0).contains("mm.title_cn LIKE ?"));
        assertTrue(jdbc.sql.get(0).endsWith("rl.status='ACTIVE' AND rl.deleted_at IS NULL AND rl.provider=? AND (rl.movie_id LIKE ? ESCAPE '!' OR rl.name LIKE ? ESCAPE '!' OR rl.url LIKE ? ESCAPE '!' OR rl.provider LIKE ? ESCAPE '!' OR mm.title_cn LIKE ? ESCAPE '!' OR mm.title_en LIKE ? ESCAPE '!')"));
        assertTrue(jdbc.sql.get(1).contains("UPPER(COALESCE(NULLIF(TRIM(rl.link_status),''),'UNKNOWN'))='INVALID'"));
        assertTrue(jdbc.sql.get(2).contains("ORDER BY rl.created_at DESC,rl.id DESC LIMIT ? OFFSET ?"));
        assertEquals("tv/VPL8", ((Map<?, ?>) ((List<?>) result.get("records")).get(0)).get("gyingMovieKey"));
        assertEquals("单身即地狱第四季", ((Map<?, ?>) ((List<?>) result.get("records")).get(0)).get("movieTitle"));
    }

    @Test void unknownBucketIncludesNullBlankAndUnrecognizedValues() {
        Map<String, Object> result = service.resourceHealthPage(null, null, "UNKNOWN", 1, 20);
        assertEquals("UNKNOWN", result.get("linkStatus"));
        assertTrue(jdbc.sql.get(1).contains("NOT IN ('NORMAL','INVALID','SUSPECTED_INVALID')"));
    }

    @Test void rejectsUnknownStatusAndOversizeSearchBeforeSql() {
        assertThrows(ResponseStatusException.class, () -> service.resourceHealthPage(null, null, "BROKEN", 1, 20));
        assertThrows(ResponseStatusException.class, () -> service.resourceHealthPage(null, "x".repeat(101), "all", 1, 20));
        assertTrue(jdbc.sql.isEmpty());
    }

    @Test void allProviderMeansNoProviderPredicateAndEmptyResultHasZeroPages() {
        jdbc.pageTotal = 0;
        Map<String, Object> result = service.resourceHealthPage("all", null, "all", 9, 20);
        assertEquals(0L, result.get("total"));
        assertEquals(0L, result.get("pages"));
        assertEquals(1, result.get("page"));
        assertTrue(jdbc.sql.get(0).endsWith("rl.status='ACTIVE' AND rl.deleted_at IS NULL"));
        assertTrue(jdbc.sql.get(1).endsWith("rl.status='ACTIVE' AND rl.deleted_at IS NULL"));
        assertEquals(2, jdbc.sql.size(), "An empty result must skip the page query");
    }

    @Test void clampsPageAndSizeAndEscapesSearchWildcards() {
        jdbc.pageTotal = 3;
        Map<String, Object> result = service.resourceHealthPage("QUARK", "  %_!  ", "all", Integer.MAX_VALUE, 999);
        assertEquals(100, result.get("size"));
        assertEquals(1, result.get("page"));
        assertEquals("QUARK", jdbc.args.get(0).get(0));
        assertEquals(7, jdbc.args.get(0).size());
        assertTrue(jdbc.args.get(0).subList(1, 7).stream().allMatch("%!%!_!!%"::equals));
        assertFalse(jdbc.sql.get(0).contains("%_!"));
    }
}
