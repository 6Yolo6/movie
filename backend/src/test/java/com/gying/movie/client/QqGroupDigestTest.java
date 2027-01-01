package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.QqBotProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;

class QqGroupDigestTest {
    private final QqBotProperties properties = new QqBotProperties();
    private final QqOfficialBotClient client = new QqOfficialBotClient(new RestTemplateBuilder(), new ObjectMapper(), properties);

    @Test void requiresARealReceiptNotJustHttpSuccess() {
        assertTrue(client.confirmedDigest("{\"id\":\"message\",\"code\":0}"));
        for (String body : new String[]{"", "{}", "html", "{\"id\":\"\"}", "{\"code\":40034105}",
                "{\"id\":\"error\",\"err_code\":1}", "{\"id\":\"error\",\"code\":\"invalid\"}"}) {
            assertFalse(client.confirmedDigest(body));
        }
    }

    @Test void requiresAllowlistedGroupAndUnambiguousOfficialMapping() {
        properties.setEnabled(true);
        properties.setAllowedGroups("11,12");
        properties.getQqbot().setAppId("fixture");
        properties.getQqbot().setClientSecret("fixture");
        properties.getQqbot().setGroupOpenids("11:fixture-one;13:fixture-three");
        assertFalse(client.groupReady(11L));
        properties.setReplyProvider("qqbot");
        assertTrue(client.groupReady(11L));
        assertFalse(client.groupReady(12L));
        assertFalse(client.groupReady(13L));
        properties.getQqbot().setGroupOpenids("11:fixture-one;12:fixture-one");
        assertFalse(client.groupReady(11L));
    }
}
