package com.gying.movie.utils;

import java.util.regex.Pattern;

/** Validates and normalizes cloud-drive share extraction passcodes. */
public final class ShareCodeUtils {
    private static final Pattern VALID_SHARE_CODE = Pattern.compile("^[A-Za-z0-9]{4,8}$");

    private ShareCodeUtils() {
    }

    /** Accepts only 4-8 ASCII alphanumeric passcodes; rejects emojis, labels, and garbage text. */
    public static String sanitize(String code) {
        if (code == null) {
            return null;
        }
        String trimmed = code.trim();
        return VALID_SHARE_CODE.matcher(trimmed).matches() ? trimmed : null;
    }
}
