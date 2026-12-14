package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.utils.QqTransferMarker;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

class QuarkQqAccountClientTest {
    private static final String UID = "owner-one";
    private static final String COOKIE = "__uid=owner-one; session=fixture-one";
    private static final String OTHER_COOKIE = "__uid=owner-two; session=fixture-two";
    private static final String TARGET = "/GYing QQ Temp/quark-73";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Fixture(QuarkAutoSaveClient client, RestTemplate service, RestTemplate official) { }

    private Fixture fixture(List<String> cookies) throws Exception {
        var properties = new ResourceHubProperties();
        properties.getQuark().setToken("fixture-token");
        var service = mock(RestTemplate.class);
        var official = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(service);
        when(service.getForEntity(contains("/data?"), eq(byte[].class))).thenReturn(config(cookies));
        when(service.getForEntity(contains("/get_execution_capabilities?"), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok("{\"success\":true,\"data\":{\"qq_account_routing\":true,\"qq_account_routing_version\":1}}"
                        .getBytes(StandardCharsets.UTF_8)));
        var client = new QuarkAutoSaveClient(builder, MAPPER, properties);
        ReflectionTestUtils.setField(client, "accountVerificationTemplate", official);
        return new Fixture(client, service, official);
    }

    private ResponseEntity<byte[]> config(List<String> cookies) throws Exception {
        return ResponseEntity.ok(MAPPER.writeValueAsBytes(Map.of("success", true, "data", Map.of("cookie", cookies))));
    }

    private String owner() throws Exception {
        return owner(UID);
    }

    private String owner(String identity) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getBytes(StandardCharsets.UTF_8)));
    }

    private Map<String, Object> payload(String owner) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("origin", QqTransferMarker.ORIGIN);
        result.put(QqTransferMarker.QUARK_ACCOUNT_ID, owner);
        result.put("targetPath", TARGET);
        result.put("savepath", TARGET);
        result.put("taskname", "单身即地狱 五季合集");
        result.put("shareurl", "https://pan.quark.cn/s/fixture");
        result.put("update_subdir", ".*");
        return result;
    }

    @Test void stableUidOwnerSurvivesCookieRefreshAndConfiguredAccountReordering() throws Exception {
        var fixture = fixture(List.of(COOKIE, OTHER_COOKIE));
        String refreshed = "session=refreshed-fixture; __uid=owner-one; another=value";
        when(fixture.service().getForEntity(contains("/data?"), eq(byte[].class)))
                .thenReturn(config(List.of(COOKIE, OTHER_COOKIE)), config(List.of(OTHER_COOKIE, refreshed)));

        var before = fixture.client().getConfiguredAccountIds();
        var after = fixture.client().getConfiguredAccountIds();

        assertEquals(owner(), before.get(0));
        assertEquals(owner(), after.get(1));
        assertEquals(java.util.Set.copyOf(before), java.util.Set.copyOf(after));
        assertEquals(refreshed, fixture.client().getAccountCookie(owner()));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"opaque+uid", "opaque/uid==", "opaque%2Buid", "opaque.uid", "opaque!#$&'()*-:<>?@[]^_`{|}~"})
    void opaqueCookieIdentitySupportsLegalCharactersAndSurvivesRefresh(String identity) throws Exception {
        String cookie = "__uid=" + identity + "; session=synthetic-first";
        String refreshed = "session=synthetic-refreshed; __uid = " + identity + " ; another=value";
        var fixture = fixture(List.of(cookie, OTHER_COOKIE));
        when(fixture.service().getForEntity(contains("/data?"), eq(byte[].class)))
                .thenReturn(config(List.of(cookie, OTHER_COOKIE)), config(List.of(OTHER_COOKIE, refreshed)));

        assertEquals(owner(identity), fixture.client().getConfiguredAccountIds().get(0));
        assertEquals(owner(identity), fixture.client().getConfiguredAccountIds().get(1));
        assertEquals(refreshed, fixture.client().getAccountCookie(owner(identity)));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
        verifyNoInteractions(fixture.official());
    }

    @Test void opaqueIdentityIsNotUrlDecodedAndAcceptsItsExactLengthBound() throws Exception {
        String longestIdentity = "a".repeat(256);
        var fixture = fixture(List.of("__uid=opaque+uid", "__uid=opaque%2Buid", "__uid=" + longestIdentity));

        assertEquals(List.of(owner("opaque+uid"), owner("opaque%2Buid"), owner(longestIdentity)),
                fixture.client().getConfiguredAccountIds());
        verifyNoInteractions(fixture.official());
    }

    @ParameterizedTest
    @ValueSource(strings = {"__uid=", "__uid=opaque uid", "__uid=\"opaque\"", "__uid=opaque,uid",
            "__uid=opaque\\uid", "__uid=opaque\u007fuid", "__uid=opaque\nuid", "__uid=opaque\u0080uid",
            "__uid=owner-one; __uid=", "__uid=owner-one; __uid=\"other\"",
            "__uid=owner-one; __uid=other uid", "__uid=owner-one; session=\r\nsynthetic"})
    void invalidOrMalformedDuplicateIdentityCannotSelectAnAccount(String invalidCookie) throws Exception {
        var fixture = fixture(List.of(invalidCookie, OTHER_COOKIE));

        assertThrows(IllegalStateException.class, fixture.client()::getConfiguredAccountIds);
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
        verifyNoInteractions(fixture.official());
    }

    @Test void oversizedIdentityOrCookieStopsBeforeAnyAccountOperation() throws Exception {
        for (String cookie : List.of("__uid=" + "a".repeat(257),
                "__uid=owner-one; session=" + "a".repeat(16384))) {
            var fixture = fixture(List.of(cookie));

            assertThrows(IllegalStateException.class, fixture.client()::getConfiguredAccountIds);
            verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
            verifyNoInteractions(fixture.official());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "session=fixture-no-uid",
            "__uid=owner-one; session=fixture; __uid=owner-one",
            "Your pan.quark.cn Cookie"
    })
    void missingOrDuplicatedStableIdentityStopsBeforeExecution(String invalidCookie) throws Exception {
        var fixture = fixture(List.of(invalidCookie));

        var failure = assertThrows(IllegalStateException.class, fixture.client()::getConfiguredAccountIds);

        assertFalse(failure instanceof QuarkAutoSaveClient.AccountAuthenticationException);
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
        verifyNoInteractions(fixture.official());
    }

    @Test void duplicatedUidAcrossConfiguredAccountsCannotSelectEitherCookie() throws Exception {
        var fixture = fixture(List.of(COOKIE, "__uid=owner-one; session=different-fixture"));

        assertThrows(IllegalStateException.class, () -> fixture.client().getAccountCookie(owner()));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
        verifyNoInteractions(fixture.official());
    }

    @Test void qqRunSendsTheRecordedOwnerAndTemporaryScopeExactlyOnce() throws Exception {
        var fixture = fixture(List.of(COOKIE, OTHER_COOKIE));
        when(fixture.service().postForEntity(contains("/run_script_now?"), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("fixture execution complete"));
        Map<String, Object> task = payload(owner());

        assertEquals("fixture execution complete", fixture.client().runTaskNow(task));

        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(fixture.service(), times(1)).postForEntity(contains("/run_script_now?"), request.capture(), eq(String.class));
        Map<?, ?> body = (Map<?, ?>) request.getValue().getBody();
        assertEquals("QQ_TEMPORARY", body.get("execution_scope"));
        assertEquals(owner(), body.get(QqTransferMarker.QUARK_ACCOUNT_ID));
        assertEquals(List.of(task), body.get("tasklist"));
        assertFalse(MAPPER.writeValueAsString(body).contains(COOKIE));
        assertFalse(MAPPER.writeValueAsString(body).contains(OTHER_COOKIE));
        verify(fixture.service(), never()).postForEntity(contains("/add_task?"), any(HttpEntity.class), eq(String.class));
    }

    @Test void filteredTaskCannotFallBackToLegacyExecutionOrAnOldHelper() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        var task = payload(owner());
        task.put("qq_file_plan", Map.of("0", "a".repeat(64) + ":10"));
        assertThrows(IllegalStateException.class, () -> fixture.client().runTaskNow(task));
        task.remove(QqTransferMarker.QUARK_ACCOUNT_ID);
        assertThrows(IllegalStateException.class, () -> fixture.client().runTaskNow(task));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @Test void sendsThePlanOnlyToTheBoundHelperThatSupportsIt() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        var task = payload(owner());
        task.put("qq_file_plan", Map.of("0", "a".repeat(64) + ":10"));
        when(fixture.service().getForEntity(contains("/get_execution_capabilities?"), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok(MAPPER.writeValueAsBytes(Map.of("success", true, "data", Map.of(
                        "qq_account_routing", true, "qq_account_routing_version", 1, "qq_file_plan", true)))));
        when(fixture.service().postForEntity(contains("/run_script_now?"), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("fixture execution complete"));
        assertEquals("fixture execution complete", fixture.client().runTaskNow(task));
        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(fixture.service()).postForEntity(contains("/run_script_now?"), request.capture(), eq(String.class));
        assertEquals(List.of(task), ((Map<?, ?>) request.getValue().getBody()).get("tasklist"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"success\":true,\"data\":{\"qq_account_routing\":false}}",
            "{\"success\":true,\"data\":{\"qq_account_routing\":true,\"qq_account_routing_version\":2}}"})
    void missingOrIncompatibleOwnerRoutingCapabilityPreventsAnyPost(String capability) throws Exception {
        var fixture = fixture(List.of(COOKIE));
        when(fixture.service().getForEntity(contains("/get_execution_capabilities?"), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok(capability.getBytes(StandardCharsets.UTF_8)));

        assertThrows(IllegalStateException.class, () -> fixture.client().runTaskNow(payload(owner()), owner()));

        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
        verifyNoInteractions(fixture.official());
    }

    @Test void mismatchedOwnerOrTargetCannotSubmitAnAccountRoutedTask() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        var wrongOwner = payload("a".repeat(64));
        var wrongTarget = payload(owner());
        wrongTarget.put("savepath", "/GYing QQ Temp/quark-74");

        assertThrows(IllegalStateException.class, () -> fixture.client().runTaskNow(wrongOwner, owner()));
        assertThrows(IllegalStateException.class, () -> fixture.client().runTaskNow(wrongTarget, owner()));

        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @Test void officialAccountVerificationUsesTheRecordedOwnerCookie() throws Exception {
        var fixture = fixture(List.of(OTHER_COOKIE, COOKIE));
        when(fixture.official().exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"code\":0,\"data\":{\"list\":[]}}"));

        fixture.client().verifyAccount(owner());

        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(fixture.official()).exchange(startsWith("https://drive-pc.quark.cn/1/clouddrive/file/sort?"),
                eq(HttpMethod.GET), request.capture(), eq(String.class));
        assertEquals(COOKIE, request.getValue().getHeaders().getFirst(HttpHeaders.COOKIE));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {31004, 50051})
    void onlyExplicitOfficialAuthenticationCodesPermitAnAuthenticationFailure(int code) throws Exception {
        var fixture = fixture(List.of(COOKIE));
        when(fixture.official().exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"code\":" + code + ",\"message\":\"fixture\"}"));

        assertThrows(QuarkAutoSaveClient.AccountAuthenticationException.class,
                () -> fixture.client().verifyAccount(owner()));
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @Test void officialHttp401IsAnAuthenticationFailure() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        when(fixture.official().exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "fixture", new HttpHeaders(),
                        new byte[0], StandardCharsets.UTF_8));

        assertThrows(QuarkAutoSaveClient.AccountAuthenticationException.class,
                () -> fixture.client().verifyAccount(owner()));
    }

    @Test void officialHttp403NeverBecomesAnAuthenticationFailureOrTriggersExecution() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        when(fixture.official().exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "fixture", new HttpHeaders(),
                        new byte[0], StandardCharsets.UTF_8));

        var failure = assertThrows(IllegalStateException.class, () -> fixture.client().verifyAccount(owner()));

        assertFalse(failure instanceof QuarkAutoSaveClient.AccountAuthenticationException);
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }

    @Test void verificationNetworkFailureCannotAuthorizeAnAccountFallback() throws Exception {
        var fixture = fixture(List.of(COOKIE));
        when(fixture.official().exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("fixture network failure"));

        var failure = assertThrows(IllegalStateException.class, () -> fixture.client().verifyAccount(owner()));

        assertFalse(failure instanceof QuarkAutoSaveClient.AccountAuthenticationException);
        verify(fixture.service(), never()).postForEntity(anyString(), any(HttpEntity.class), eq(String.class));
    }
}
