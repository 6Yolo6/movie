package com.gying.movie.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

public interface IQqBotService {
    record SearchReply(String text, java.time.Instant expiresAt) {
        public SearchReply(String text) { this(text, null); }
    }

    record MagnetLink(String name, String url) {}

    record MagnetSearchReply(String text, List<MagnetLink> links, int current, int pages) {
        public MagnetSearchReply(String text) { this(text, List.of(), 0, 0); }
    }

    MagnetSearchReply searchMagnets(String keyword, String userKey);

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
