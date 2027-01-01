package com.gying.movie.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.gying.movie.client.QqOfficialBotClient;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.service.impl.QqGyingPushService.Event;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class QqGyingPushServiceTest {
    @Test void foldsDuplicatesAndKeepsEachWholeLinkInOneMessage() {
        var a = new Event(1, "one", "甲片", "2026", "BAIDU", "https://example.org/one");
        var b = new Event(2, "one", "甲片", "2026", "QUARK", "https://example.org/two");
        var c = new Event(3, "two", "乙片", "", "QUARK", "https://example.org/three");
        var d = new Event(4, "three", "丙片", "", "QUARK", "https://example.org/" + "x".repeat(1700));
        var digest = QqGyingPushService.render(List.of(a, a, b, c, d));
        assertThat(digest.text()).containsOnlyOnce("甲片").containsOnlyOnce(a.url()).contains(b.url(), c.url())
                .doesNotContain("丙片", "xxxx");
        assertEquals(3L, digest.through());
        assertThat(digest.preview()).contains("甲片", "乙片").doesNotContain("https");
        assertEquals(4L, QqGyingPushService.render(List.of(d)).through());
    }

    @Test void disabledOrMissingGroupsNeverSendOrClaim() {
        var db = mock(JdbcTemplate.class);
        var config = mock(ISysConfigService.class);
        var qq = mock(QqOfficialBotClient.class);
        var push = new QqGyingPushService(db, config, qq);
        push.runDue();
        when(config.getConfigValue(QqGyingPushService.ENABLED, "false")).thenReturn("true");
        when(config.getConfigValue(QqGyingPushService.GROUPS, "")).thenReturn("", "1,invalid");
        push.runDue();
        push.runDue();
        verifyNoInteractions(qq, db);
    }
}
