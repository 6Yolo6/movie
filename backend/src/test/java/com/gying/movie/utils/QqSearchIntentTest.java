package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class QqSearchIntentTest {
    @Test
    void acceptsBareTitlesAndExplicitMaterialCommands() {
        assertTrue(QqSearchIntent.searchable("星际穿越"));
        assertTrue(QqSearchIntent.searchable("《庆余年》"));
        assertFalse(QqSearchIntent.searchable("你好"));
        assertFalse(QqSearchIntent.searchable("有没有资源"));
    }

    @Test
    void rejectsOperationsAndChatFromBareTitlePath() {
        assertFalse(QqSearchIntent.searchable("全部转存"));
        assertFalse(QqSearchIntent.searchable("https://example.com"));
        assertFalse(QqSearchIntent.searchable("怎么用"));
    }
}
