package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class TransferFailureReviewRepositoryTest {
    @Test
    void rejectsAnInjectedRecordKindBeforeAnySqlRead() {
        var jdbc = new RecordingJdbc();
        var repository = new TransferFailureReviewRepository(jdbc);
        assertThrows(IllegalArgumentException.class,
                () -> repository.failuresAfter("QUARK_TASK; DROP TABLE resource_link", 0, 10));
        assertEquals(0, jdbc.reads);
    }

    @Test
    void pageCursorAndBatchLimitRemainBoundParameters() {
        var jdbc = new RecordingJdbc();
        var repository = new TransferFailureReviewRepository(jdbc);
        repository.failuresAfter("QUARK_TASK", 987654321L, Integer.MAX_VALUE);
        assertEquals(1, jdbc.reads);
        assertEquals(987654321L, jdbc.args[0]);
        assertEquals(500, jdbc.args[1]);
        assertTrue(jdbc.sql.endsWith("ORDER BY t.id LIMIT ?"));
        assertTrue(!jdbc.sql.contains("987654321"));
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        private int reads;
        private String sql;
        private Object[] args;
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            reads++; this.sql = sql; this.args = args; return List.of();
        }
    }
}
