package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.QqBotProperties;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

@Component
public class QqOfficialBotClient {

    private final RestTemplate restTemplate;
    private final RestTemplate alerts;
    private final ObjectMapper objectMapper;
    private final QqBotProperties properties;

    private String accessToken;
    private long accessTokenExpiresAt;

    public QqOfficialBotClient(RestTemplateBuilder restTemplateBuilder, ObjectMapper objectMapper,
            QqBotProperties properties) {
        this.restTemplate = restTemplateBuilder.build();
        this.alerts = restTemplateBuilder.connectTimeout(java.time.Duration.ofSeconds(5))
                .readTimeout(java.time.Duration.ofSeconds(10)).build();
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public void sendGroupMessage(Long groupId, String message) {
        requireConfigured();
        String groupOpenid = resolveGroupOpenid(groupId);
        if (!hasText(groupOpenid)) {
            throw new IllegalStateException("QQBot group openid is not configured for group " + groupId);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", message);
        payload.put("msg_type", 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "QQBot " + getAccessToken(restTemplate));

        String url = trimTrailingSlash(properties.getQqbot().getApiBaseUrl())
                + "/v2/groups/" + groupOpenid + "/messages";
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(url, new HttpEntity<>(payload, headers),
                    String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("QQBot send group message failed: " + response.getStatusCode());
            }
            validateResponse(response.getBody());
        } catch (RestClientException e) {
            if (e instanceof org.springframework.web.client.HttpStatusCodeException httpError) {
                String body = httpError.getResponseBodyAsString();
                String detail = body == null || body.isBlank() ? httpError.getStatusCode().toString() : body;
                throw new IllegalStateException("QQBot send group message request failed: " + detail, e);
            }
            throw new IllegalStateException("QQBot send group message request failed", e);
        }
    }

    /** A group digest must never retry an ambiguous POST on another transport. */
    public boolean groupReady(Long groupId) {
        if (!properties.isEnabled() || !"qqbot".equalsIgnoreCase(properties.getReplyProvider())
                || groupId == null || groupId <= 0 || !hasText(properties.getAllowedGroups())) return false;
        if (java.util.Arrays.stream(properties.getAllowedGroups().split("[,;]"))
                .map(String::trim).noneMatch(groupId.toString()::equals)) return false;
        try {
            requireConfigured();
            String openid = resolveGroupOpenid(groupId);
            if (openid == null || !openid.matches("[A-Za-z0-9_-]{8,128}")) return false;
            var mappings = java.util.Arrays.stream(properties.getQqbot().getGroupOpenids().split("[,;]"))
                    .map(value -> value.split(":", 2)).filter(pair -> pair.length == 2);
            return mappings.filter(pair -> pair[0].trim().equals(groupId.toString())
                    || pair[1].trim().equals(openid)).count() == 1;
        } catch (IllegalStateException missing) {
            return false;
        }
    }

    public boolean sendGroupDigest(Long groupId, String content) {
        if (!groupReady(groupId) || !hasText(content) || content.length() > 1800) return false;
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Authorization", "QQBot " + getAccessToken(alerts));
            String url = trimTrailingSlash(properties.getQqbot().getApiBaseUrl())
                    + "/v2/groups/" + resolveGroupOpenid(groupId) + "/messages";
            var response = alerts.postForEntity(url,
                    new HttpEntity<>(Map.of("content", content, "msg_type", 0), headers), String.class);
            return response.getStatusCode().is2xxSuccessful() && confirmedDigest(response.getBody());
        } catch (Exception unconfirmed) {
            return false;
        }
    }

    boolean confirmedDigest(String raw) {
        try {
            JsonNode body = objectMapper.readTree(raw);
            return body != null && body.path("id").isTextual() && !body.path("id").asText().isBlank()
                    && (!body.has("code") || "0".equals(body.path("code").asText()))
                    && (!body.has("err_code") || "0".equals(body.path("err_code").asText()));
        } catch (Exception malformed) {
            return false;
        }
    }

    /** Send an unsolicited one-to-one message to a QQBot user openid. */
    public void sendC2CMessage(String userOpenid, String message) {
        requireConfigured();
        if (!hasText(userOpenid) || !userOpenid.matches("[A-Za-z0-9_-]{8,128}")) {
            throw new IllegalArgumentException("QQBot user openid is invalid");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", message);
        payload.put("msg_type", 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "QQBot " + getAccessToken(alerts));
        String url = trimTrailingSlash(properties.getQqbot().getApiBaseUrl())
                + "/v2/users/" + userOpenid + "/messages";
        try {
            ResponseEntity<String> response = alerts.postForEntity(url, new HttpEntity<>(payload, headers),
                    String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("QQBot send private message failed: " + response.getStatusCode());
            }
            JsonNode body = objectMapper.readTree(response.getBody());
            if (body == null || !hasText(body.path("id").asText("")) || body.path("code").asInt() != 0
                    || body.path("err_code").asInt() != 0) throw new IllegalStateException();
        } catch (Exception ignored) {
            throw new IllegalStateException("QQBot private message delivery not confirmed");
        }
    }

    private synchronized String getAccessToken(RestTemplate transport) {
        long now = Instant.now().toEpochMilli();
        if (hasText(accessToken) && now < accessTokenExpiresAt - 300_000L) {
            return accessToken;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("appId", properties.getQqbot().getAppId().trim());
        payload.put("clientSecret", properties.getQqbot().getClientSecret().trim());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            ResponseEntity<String> response = transport.postForEntity(properties.getQqbot().getTokenUrl(),
                    new HttpEntity<>(payload, headers), String.class);
            JsonNode body = objectMapper.readTree(response.getBody());
            String token = body.path("access_token").asText("");
            if (!hasText(token)) {
                throw new IllegalStateException("QQBot access_token missing");
            }
            long expiresInSeconds = body.path("expires_in").asLong(7200L);
            accessToken = token;
            accessTokenExpiresAt = now + expiresInSeconds * 1000L;
            return accessToken;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("QQBot access_token request failed", e);
        }
    }

    private void validateResponse(String rawBody) {
        if (!hasText(rawBody)) {
            return;
        }
        try {
            JsonNode body = objectMapper.readTree(rawBody);
            if (body.has("code") && body.path("code").asInt(0) != 0) {
                throw new IllegalStateException(body.path("message").asText("QQBot send group message failed"));
            }
            if (body.has("err_code") && body.path("err_code").asInt(0) != 0) {
                throw new IllegalStateException(body.path("message").asText("QQBot send group message failed"));
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception ignored) {
        }
    }

    private String resolveGroupOpenid(Long groupId) {
        if (groupId == null || !hasText(properties.getQqbot().getGroupOpenids())) {
            return null;
        }
        String groupIdText = String.valueOf(groupId);
        for (String item : properties.getQqbot().getGroupOpenids().split("[,;]")) {
            String value = item.trim();
            if (value.isEmpty()) {
                continue;
            }
            int separator = value.indexOf(':');
            if (separator <= 0 || separator >= value.length() - 1) {
                continue;
            }
            if (groupIdText.equals(value.substring(0, separator).trim())) {
                return value.substring(separator + 1).trim();
            }
        }
        return null;
    }

    private void requireConfigured() {
        QqBotProperties.Qqbot qqbot = properties.getQqbot();
        if (!hasText(qqbot.getAppId()) || !hasText(qqbot.getClientSecret())) {
            throw new IllegalStateException("QQBot app id or client secret is not configured");
        }
        if (!hasText(qqbot.getApiBaseUrl()) || !hasText(qqbot.getTokenUrl())) {
            throw new IllegalStateException("QQBot API base URL or token URL is not configured");
        }
    }

    private String trimTrailingSlash(String value) {
        return value == null ? "" : value.replaceAll("/+$", "");
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
