package com.gying.movie.service;

import com.fasterxml.jackson.databind.JsonNode;

public interface IQqBotService {
    record SearchReply(String text, java.time.Instant expiresAt) {
        public SearchReply(String text) { this(text, null); }
    }

    default SearchReply search(String keyword, String userKey) {
        return new SearchReply(buildSearchReply(keyword, userKey));
    }

    default boolean hasContinuation(String text, String userKey) { return false; }

    boolean handleOneBotEvent(JsonNode event);

    String buildSearchReply(String keyword);

    /** Send an unsolicited message to a configured QQ group. */
    default void sendGroupMessage(Long groupId, String message) {
        throw new UnsupportedOperationException("QQ group push is not supported");
    }

    default String buildSearchReply(String keyword, String userKey) {
        return buildSearchReply(keyword);
    }
}
