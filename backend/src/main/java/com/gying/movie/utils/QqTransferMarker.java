package com.gying.movie.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;

public final class QqTransferMarker {
    public static final String ORIGIN = "QQ_BOT";
    public static final String QUARK_ACCOUNT_ID = "quark_account_id";
    public static final String QUARK_EXECUTION_STATE = "quark_execution_state";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private QqTransferMarker() {
    }

    public static String payload(String targetPath) {
        try {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("origin", ORIGIN);
            value.put("targetPath", targetPath);
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Failed to create QQ temporary transfer marker", error);
        }
    }

    public static String quarkPayload(String targetPath) {
        try {
            var value = MAPPER.readTree(payload(targetPath));
            ((com.fasterxml.jackson.databind.node.ObjectNode) value).put(QUARK_EXECUTION_STATE, "VERIFICATION");
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Failed to create QQ Quark execution marker");
        }
    }

    public static boolean isTemporary(String payload) {
        return ORIGIN.equalsIgnoreCase(text(payload, "origin"));
    }

    public static String targetPath(String payload) {
        return text(payload, "targetPath");
    }

    /** Only an explicit integer one grants the short-lived QQ policy exception. */
    public static boolean hasOneMinuteRetention(String payload) {
        if (!isTemporary(payload)) return false;
        try {
            JsonNode value = MAPPER.readTree(payload).path("cleanupRetentionMinutes");
            return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == 1;
        } catch (Exception invalid) {
            return false;
        }
    }

    /** A missing owner is a legacy primary-account task; an invalid owner must never fall back to primary. */
    public static String quarkAccountId(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(payload);
            if (!root.has(QUARK_ACCOUNT_ID)) {
                JsonNode state = root.path(QUARK_EXECUTION_STATE);
                if (root.has(QUARK_EXECUTION_STATE) && (!state.isTextual() || !"VERIFICATION".equals(state.asText()))) {
                    throw new IllegalStateException("QQ Quark execution owner is missing for a started transfer");
                }
                return null;
            }
            JsonNode owner = root.path(QUARK_ACCOUNT_ID);
            if (!owner.isTextual() || !owner.asText().matches("[a-f0-9]{64}")) {
                throw new IllegalStateException("QQ Quark account owner marker is invalid");
            }
            return owner.asText();
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("QQ Quark account owner marker cannot be read");
        }
    }

    public static String quarkExecutionState(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(payload);
            if (!root.has(QUARK_EXECUTION_STATE)) return null;
            JsonNode state = root.path(QUARK_EXECUTION_STATE);
            if (!state.isTextual() || !java.util.Set.of("VERIFICATION", "TRANSFER_STARTED", "TRANSFER_COMPLETE").contains(state.asText())) {
                throw new IllegalStateException("QQ Quark execution state marker is invalid");
            }
            return state.asText();
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("QQ Quark execution state marker cannot be read");
        }
    }

    public static String quarkExecutionAccountId(String payload) {
        String owner = quarkAccountId(payload);
        if (owner == null && quarkExecutionState(payload) != null) {
            throw new IllegalStateException("QQ Quark execution owner is not confirmed");
        }
        return owner;
    }

    private static String text(String payload, String field) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(payload);
            String value = root.path(field).asText(null);
            return value == null || value.isBlank() ? null : value.trim();
        } catch (Exception ignored) {
            return null;
        }
    }
}
