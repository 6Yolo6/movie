package com.gying.movie.service.impl;

import com.gying.movie.client.QqOfficialBotClient;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.utils.QqResourcePreferenceParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Opt-in group digest. A verified publication is distinct from a sync of an existing link. */
@Service
public class QqGyingPushService {
    private static final Logger log = LoggerFactory.getLogger(QqGyingPushService.class);
    static final String ENABLED = "qq.bot.gying_push.enabled";
    static final String GROUPS = "qq.bot.daily_recommendation.group_ids";
    private static final String CURSOR = "qq.bot.gying_push.cursor.";
    private static final int MAX_LENGTH = 1800;
    static final String SQL = """
            WITH recent AS (
                SELECT movie_id, resource_link_id, provider, MAX(id) AS event_id
                FROM resource_operation_log
                WHERE operation_type='GYING_PUBLISH' AND status='SUCCESS'
                  AND created_at >= NOW() - INTERVAL 24 HOUR AND created_at <= NOW() AND id > ?
                GROUP BY movie_id, resource_link_id, provider
            ), eligible AS (
                SELECT rl.movie_id, rl.id, rl.provider, rl.url,
                       COALESCE(NULLIF(TRIM(m.title_cn), ''), NULLIF(TRIM(m.title_en), ''), m.id) AS title,
                       m.year AS release_year
            """ + SocialPublishingService.VERIFIED_RESOURCES + """
            )
            SELECT r.event_id, e.movie_id, e.title, e.release_year, e.provider, e.url
            FROM recent r JOIN eligible e ON r.movie_id=e.movie_id AND r.resource_link_id=e.id
                AND r.provider=e.provider
            ORDER BY r.event_id LIMIT 10
            """;

    private final JdbcTemplate jdbc;
    private final ISysConfigService config;
    private final QqOfficialBotClient qq;

    public QqGyingPushService(JdbcTemplate jdbc, ISysConfigService config, QqOfficialBotClient qq) {
        this.jdbc = jdbc;
        this.config = config;
        this.qq = qq;
    }

    public record Preview(boolean enabled, boolean ready, List<GroupPreview> groups) {}
    public record GroupPreview(String lastStatus, String text) {}
    record Event(long id, String movie, String title, String year, String provider, String url) {}
    record Batch(long through, String text, String preview) {}
    private record Cursor(String raw, long through, String status) {}

    private List<Long> groups() {
        var ids = new LinkedHashSet<Long>();
        for (String part : config.getConfigValue(GROUPS, "").split("[,;，]")) {
            if (part.isBlank()) continue;
            try {
                long id = Long.parseLong(part.trim());
                if (id <= 0) return List.of();
                ids.add(id);
            } catch (NumberFormatException invalid) {
                return List.of();
            }
        }
        return List.copyOf(ids);
    }

    private boolean enabled() {
        return Boolean.parseBoolean(config.getConfigValue(ENABLED, "false"));
    }

    private boolean ready(List<Long> ids) {
        return !ids.isEmpty() && ids.stream().allMatch(qq::groupReady);
    }

    public Preview preview() {
        List<Long> ids = groups();
        var items = new ArrayList<GroupPreview>();
        for (Long id : ids) {
            Cursor cursor = cursor(id);
            items.add(new GroupPreview(cursor.status(), batch(cursor.through()).preview()));
        }
        return new Preview(enabled(), ready(ids), items);
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public synchronized void runDue() {
        if (!enabled()) return;
        List<Long> ids = groups();
        if (!ready(ids)) return;
        for (Long id : ids) {
            try {
                Cursor cursor = cursor(id);
                Batch batch = batch(cursor.through());
                if (batch.text().isEmpty() || !enabled() || !groups().equals(ids) || !qq.groupReady(id)) continue;
                String key = CURSOR + id;
                // Advance before any external call. If the process dies, do not replay an unknown delivery.
                String claim = batch.through() + ":UNKNOWN";
                if (!claim(key, cursor.raw(), claim)) continue;
                if (qq.sendGroupDigest(id, batch.text())) {
                    jdbc.update("UPDATE sys_config SET config_value=? WHERE config_key=? AND config_value=?",
                            batch.through() + ":ACCEPTED", key, claim);
                } else {
                    log.warn("QQ GYING group delivery unconfirmed, no automatic replay");
                }
            } catch (RuntimeException failure) {
                log.warn("QQ GYING group processing failed ({})", failure.getClass().getSimpleName());
            }
        }
    }

    private Cursor cursor(Long id) {
        var rows = jdbc.queryForList("SELECT config_value FROM sys_config WHERE config_key=?", String.class, CURSOR + id);
        if (rows.isEmpty()) return new Cursor(null, 0L, "NONE");
        String raw = rows.get(0);
        if (!raw.matches("[1-9][0-9]*:(ACCEPTED|UNKNOWN)")) throw new IllegalStateException("Invalid QQ push cursor");
        String[] parts = raw.split(":");
        return new Cursor(raw, Long.parseLong(parts[0]), parts[1]);
    }

    private boolean claim(String key, String previous, String claim) {
        if (previous != null) {
            return jdbc.update("UPDATE sys_config SET config_value=? WHERE config_key=? AND config_value=?",
                    claim, key, previous) == 1;
        }
        try {
            return jdbc.update("INSERT INTO sys_config(config_key,config_value,description) VALUES (?,?,?)",
                    key, claim, "GYING 群推送最近一次尝试") == 1;
        } catch (DuplicateKeyException raced) {
            return false;
        }
    }

    private Batch batch(long after) {
        return render(jdbc.query(SQL, (rs, index) -> new Event(rs.getLong("event_id"),
                rs.getString("movie_id"), rs.getString("title"), rs.getString("release_year"),
                rs.getString("provider"), rs.getString("url")), after));
    }

    static Batch render(List<Event> rows) {
        Map<String, List<Event>> movies = new LinkedHashMap<>();
        Batch result = new Batch(0L, "", "");
        for (Event row : rows) {
            var resources = movies.computeIfAbsent(row.movie(), unused -> new ArrayList<>());
            if (resources.stream().noneMatch(e -> e.url().equals(row.url()))) resources.add(row);
            String message = format(movies, false);
            if (message.length() > MAX_LENGTH) break; // Never split a resource URL across messages.
            result = new Batch(row.id(), message, format(movies, true));
        }
        return result;
    }

    private static String format(Map<String, List<Event>> movies, boolean mask) {
        var text = new StringBuilder("【GYING 最近更新】");
        for (var resources : movies.values()) {
            Event first = resources.get(0);
            String title = first.title().replaceAll("[\\p{Cntrl}<>@]+", " ").strip();
            text.append("\n\n").append(title, 0, title.offsetByCodePoints(0, Math.min(80, title.codePointCount(0, title.length()))));
            if (first.year() != null && first.year().matches("[0-9]{4}")) text.append("（").append(first.year()).append("）");
            for (Event resource : resources) {
                text.append("\n").append(QqResourcePreferenceParser.label(resource.provider()))
                        .append(" ").append(mask ? "[分享链接]" : resource.url());
            }
        }
        return text.toString();
    }
}
