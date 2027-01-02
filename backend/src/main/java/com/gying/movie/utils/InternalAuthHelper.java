package com.gying.movie.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class InternalAuthHelper {

    @Value("${app.internal-token:}")
    private String internalToken;

    @Value("${social-publisher.token:${SOCIAL_PUBLISHER_TOKEN:${APP_INTERNAL_TOKEN:}}}")
    private String publisherToken;

    public void requireInternal(String token) {
        requireToken(internalToken, token);
    }

    public void requireSocialPublisher(String token) {
        requireToken(publisherToken, token);
    }

    private void requireToken(String expected, String token) {
        if (expected == null || expected.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Internal service token is not configured");
        }
        if (token == null || token.isBlank() || !constantTimeEquals(expected, token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid internal service token");
        }
    }

    public boolean isConfigured() {
        return internalToken != null && !internalToken.isBlank();
    }

    private boolean constantTimeEquals(String expected, String actual) {
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, actualBytes);
    }
}
