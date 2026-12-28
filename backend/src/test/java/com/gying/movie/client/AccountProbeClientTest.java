package com.gying.movie.client;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

class AccountProbeClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final RestTemplateBuilder builder = new RestTemplateBuilder();

    private MockRestServiceServer mockHttp(Object client, String field) {
        return MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(client, field)).build();
    }

    @Test void officialPrivateAlertsRequireAcknowledgementAndSuppressRawFailures() {
        var props = new QqBotProperties();
        props.getQqbot().setAppId("fixture");
        props.getQqbot().setClientSecret("fixture");
        props.getQqbot().setApiBaseUrl("https://example.invalid");
        props.getQqbot().setTokenUrl("https://example.invalid/session");
        var client = new QqOfficialBotClient(builder, mapper, props);
        var server = mockHttp(client, "alerts");
        server.expect(requestTo("https://example.invalid/session")).andRespond(withSuccess(
                "{\"access_token\":\"fixture\"}", MediaType.APPLICATION_JSON));
        String endpoint = "https://example.invalid/v2/users/test-recipient/messages";
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andExpect(jsonPath("$.msg_type").value(0))
                .andExpect(jsonPath("$.content").value("test")).andRespond(withSuccess("{\"id\":\"ok\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(endpoint)).andRespond(withSuccess("{\"message\":\"private\"}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.sendC2CMessage("../invalid", "test")).isInstanceOf(IllegalArgumentException.class);
        client.sendC2CMessage("test-recipient", "test");
        assertThatThrownBy(() -> client.sendC2CMessage("test-recipient", "test"))
                .isInstanceOf(IllegalStateException.class).hasMessage("QQBot private message delivery not confirmed").hasNoCause();
        server.verify();
    }

    @Test void optionalLegacyTransportRejectsUnconfirmedReceipt() {
        var client = new NapCatClient(builder, mapper, new QqBotProperties());
        var server = mockHttp(client, "alerts");
        server.expect(requestTo("http://localhost:3000/send_private_msg")).andExpect(jsonPath("$.user_id").value(7))
                .andRespond(withSuccess("{\"status\":\"ok\",\"retcode\":0}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://localhost:3000/send_private_msg")).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        client.sendPrivateMessage(7L, "test");
        assertThatThrownBy(() -> client.sendPrivateMessage(7L, "test")).isInstanceOf(IllegalStateException.class);
        server.verify();
    }

    @Test void xunleiUsesOnlyOneReadAndDoesNotInitializeOrRefreshAuth(@TempDir Path dir) {
        var props = new ResourceHubProperties();
        var state = dir.resolve("session.json");
        props.getXunlei().setTokenStatePath(state.toString());
        props.getXunlei().setAuthorization("fixture");
        props.getXunlei().setBaseUrl("https://example.invalid");
        var client = new XunleiClient(builder, mapper, props);
        var server = mockHttp(client, "restTemplate");
        server.expect(requestTo("https://example.invalid/files?parent_id=0&usage=DISPLAY&limit=1"))
                .andExpect(method(HttpMethod.GET)).andRespond(withSuccess("{\"files\":[]}", MediaType.APPLICATION_JSON));
        client.verifyAccount();
        server.verify();
        assertThat(state).doesNotExist();
    }
}
