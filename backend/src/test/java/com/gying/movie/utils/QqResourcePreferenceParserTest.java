package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class QqResourcePreferenceParserTest {

    @Test
    void recognizesGuangyaProviderAliasesAndCommands() {
        QqResourcePreferenceParser.ResourcePreference expected =
                new QqResourcePreferenceParser.ResourcePreference("GUANGYA", 5);
        for (String command : List.of(
                "光鸭", "光鸭云盘", "光鸭网盘", "guangya", "GUANGYA",
                "网盘 光鸭 3条", "云盘 guangya", "光鸭资源", "光鸭网盘链接")) {
            assertEquals(expected, QqResourcePreferenceParser.parse(command, 5, 10), command);
        }
        assertEquals("光鸭", QqResourcePreferenceParser.label("GUANGYA"));
        assertTrue(QqResourcePreferenceParser.hasExplicitCount("光鸭 3条"));
        assertNull(QqResourcePreferenceParser.parse("光鸭历险记", 5, 10));
        assertNull(QqResourcePreferenceParser.parse("光鸭2号", 5, 10));
    }

    @Test
    void addsGuangyaToSourceFiltersWhileKeepingExistingProviders() {
        Set<String> originalProviders = Set.of(
                "QUARK", "BAIDU", "ALIYUN", "UC", "XUNLEI",
                "115", "123PAN", "PIKPAK", "TIANYI", "MOBILE");
        Set<String> providers = QqResourcePreferenceParser.supportedProviders();
        assertTrue(providers.containsAll(originalProviders));
        assertTrue(providers.contains("GUANGYA"));
        assertEquals(originalProviders.size() + 1, providers.size());
        Set<String> fallback = QqResourcePreferenceParser.fallbackProviders();
        assertTrue(fallback.contains("GUANGYA"));
        assertTrue(fallback.contains("BAIDU"));
        assertFalse(fallback.contains("QUARK"));
        assertTrue(QqResourcePreferenceParser.supportedProviders().contains("QUARK"));
        assertEquals("夸克", QqResourcePreferenceParser.label("QUARK"));
        assertEquals("百度", QqResourcePreferenceParser.label("BAIDU"));
        assertEquals("全部网盘", QqResourcePreferenceParser.label("ALL"));
    }

    @Test
    void parsesProviderFiltersWithoutTurningCountsIntoBatchSizes() {
        assertEquals(
                new QqResourcePreferenceParser.ResourcePreference("BAIDU", 5),
                QqResourcePreferenceParser.parse("\u7f51\u76d8 \u767e\u5ea6 3\u6761", 5, 10));
        assertEquals(
                new QqResourcePreferenceParser.ResourcePreference("QUARK", 5),
                QqResourcePreferenceParser.parse("\u5938\u514b 2", 5, 10));
        assertEquals(
                new QqResourcePreferenceParser.ResourcePreference("ALL", 5),
                QqResourcePreferenceParser.parse("\u8d44\u6e90 8", 5, 10));
        assertEquals(
                new QqResourcePreferenceParser.ResourcePreference("ALIYUN", 5),
                QqResourcePreferenceParser.parse("\u963f\u91cc\u4e91\u76d8 20", 5, 10));
        assertTrue(QqResourcePreferenceParser.hasExplicitCount("\u5938\u514b 10"));
        assertTrue(QqResourcePreferenceParser.hasExplicitCount("\u8d44\u6e90 4"));
        assertFalse(QqResourcePreferenceParser.hasExplicitCount("\u5938\u514b"));
        assertNull(QqResourcePreferenceParser.parse("\u5bc6\u5ba4\u5927\u9003\u8131\u7b2c\u4e03\u5b63", 5, 10));
    }
}
