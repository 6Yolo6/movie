package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.gying.movie.entity.SocialPostLog;
import com.gying.movie.entity.SocialPublishTarget;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

// All forums share one account. Only a new receipt can schedule the next slot.
record TiebaBatchProgress(long targetId, String forum, String schedule, int quota, int completed,
                          LocalDateTime startedAt, LocalDateTime since, long receiptId) {
    static final String KEY = "social.tieba.daily.continuation";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

    static TiebaBatchProgress load(JdbcTemplate jdbc) {
        var rows = jdbc.queryForList("SELECT config_value FROM sys_config WHERE config_key=?", String.class, KEY);
        if (rows.isEmpty() || rows.get(0).isBlank()) return null;
        try {
            return JSON.readValue(rows.get(0), TiebaBatchProgress.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid Tieba batch progress");
        }
    }

    boolean matches(SocialPublishTarget target, LocalDateTime now) {
        return target != null && target.getId() == targetId && "TIEBA".equals(target.getPlatform())
                && "default".equals(target.getAccountKey()) && Boolean.TRUE.equals(target.getEnabled())
                && Boolean.TRUE.equals(target.getAutoPostEnabled()) && Objects.equals(forum, target.getTargetRef())
                && Objects.equals(schedule, target.getScheduleTime()) && Objects.equals(quota, target.getPostsPerRun())
                && quota <= 3 && completed > 0 && completed < quota && since != null && startedAt != null
                && now.toLocalDate().equals(startedAt.toLocalDate()) && startedAt.equals(target.getLastAutoRunAt())
                && startedAt.equals(target.getUpdatedAt());
    }

    boolean verified(SocialPostLog receipt) {
        return receipt != null && Objects.equals(receipt.getId(), receiptId) && Objects.equals(receipt.getTargetId(), targetId)
                && "TIEBA".equals(receipt.getPlatform()) && "POSTED".equals(receipt.getStatus())
                && receipt.getExternalUrl() != null && !receipt.getExternalUrl().isBlank()
                && receipt.getPostedAt() != null && !receipt.getPostedAt().isBefore(startedAt)
                && startedAt.toLocalDate().equals(receipt.getPostedAt().toLocalDate());
    }

    private String encode() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot save Tieba batch progress", invalid);
        }
    }

    void save(JdbcTemplate jdbc) {
        String value = encode();
        jdbc.update("""
                INSERT INTO sys_config(config_key,config_value,description) VALUES (?,?,'贴吧定时批次下一条')
                ON DUPLICATE KEY UPDATE config_value=IF(config_value='',?,config_value)
                """, KEY, value, value);
    }

    // Consume the exact continuation before any new publishing request. A lost response cannot replay it.
    boolean take(JdbcTemplate jdbc) {
        return jdbc.update("UPDATE sys_config SET config_value='' WHERE config_key=? AND BINARY config_value=BINARY ?",
                KEY, encode()) == 1;
    }
}
