package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gying.movie.service.impl.MaterialSearchService;
import java.util.List;
import org.junit.jupiter.api.Test;

class QqSearchIntentTest {
    @Test
    void acceptsBareTitlesIncludingNumericTitles() {
        assertTrue(QqSearchIntent.searchable("星际穿越"));
        assertTrue(QqSearchIntent.searchable("《庆余年》"));
        assertTrue(QqSearchIntent.searchable("1917"));
        assertTrue(QqSearchIntent.searchable("《10》"));
        assertFalse(QqSearchIntent.searchable("你好"));
        assertFalse(QqSearchIntent.searchable("有没有资源"));
    }

    @Test
    void recognizesMaterialCommandsAndKeepsContinuationActionsOutOfBareTitleSearches() {
        for (String value : List.of("考公 行测", "考研 数学", "电子书 红楼梦", "资料 Python")) {
            assertTrue(MaterialSearchService.isCommand(value));
        }
        for (String value : List.of("1", "上页", "下一页", "夸克", "百度")) {
            assertFalse(QqSearchIntent.searchable(value));
        }
        assertFalse(QqSearchIntent.question("谢谢"));
        assertFalse(QqSearchIntent.question("你好"));
    }

    @Test
    void rejectsOperationsAndChatFromBareTitlePath() {
        assertFalse(QqSearchIntent.searchable("全部转存"));
        assertFalse(QqSearchIntent.searchable("https://example.com"));
        assertFalse(QqSearchIntent.searchable("怎么用"));
    }
}
