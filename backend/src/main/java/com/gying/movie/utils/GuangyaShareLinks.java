package com.gying.movie.utils;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

public final class GuangyaShareLinks {

    private static final Pattern SHARE_PATH = Pattern.compile("/s/[A-Za-z0-9_-]+/?");

    private GuangyaShareLinks() {
    }

    public static boolean valid(String value) {
        if (value == null || value.isBlank() || containsControlCharacters(value)) {
            return false;
        }
        String normalized = value.trim();
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c")) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(normalized);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        return "https".equalsIgnoreCase(uri.getScheme())
                && "www.guangyapan.com".equalsIgnoreCase(uri.getHost())
                && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getRawPath() != null
                && SHARE_PATH.matcher(uri.getRawPath()).matches()
                && !containsControlCharacters(uri.getQuery())
                && !containsControlCharacters(uri.getFragment());
    }

    private static boolean containsControlCharacters(String value) {
        return value != null && value.codePoints().anyMatch(Character::isISOControl);
    }
}
