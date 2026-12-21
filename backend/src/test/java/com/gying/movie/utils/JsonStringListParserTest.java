package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonStringListParserTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    @Test
    void matchesJacksonAcrossSimpleEscapedAndWhitespaceInputs() throws Exception {
        List<String> samples = List.of(
                "[]",
                " [ ] ",
                "[\"科幻\"]",
                "[\"剧情\",\"科幻\",\"动作\"]",
                " [ \"美国\" , \"中国大陆\" , \"\" ] ",
                "[\"Sci-Fi \\\"Classic\\\"\",\"Line\\\\Break\"]",
                "[\"\\u79d1\\u5e7b\",\"\\u52a8\\u4f5c\"]");
        for (String sample : samples) {
            List<String> expected = MAPPER.readValue(sample, STRING_LIST);
            assertEquals(expected, JsonStringListParser.parseLenient(sample, MAPPER, false), sample);
            assertEquals(expected, JsonStringListParser.parseLenient(sample, MAPPER, true), sample);
            assertEquals(expected, JsonStringListParser.parseStrict(sample, MAPPER, true), sample);
        }
    }

    @Test
    void lenientAndStrictHandleNullAndMalformedJsonDistinctly() throws Exception {
        assertEquals(List.of(), JsonStringListParser.parseLenient(null, MAPPER, true));
        assertEquals(List.of(), JsonStringListParser.parseLenient("", MAPPER, true));
        assertEquals(List.of(), JsonStringListParser.parseLenient("not-json", MAPPER, true));
        assertEquals(List.of(), JsonStringListParser.parseLenient("[\"unclosed]", MAPPER, true));

        assertNull(JsonStringListParser.parseStrict(null, MAPPER, true));
        assertThrows(IOException.class, () -> JsonStringListParser.parseStrict("not-json", MAPPER, true));
        assertThrows(IOException.class, () -> JsonStringListParser.parseStrict("[\"a\",]", MAPPER, true));
    }

    @Test
    void canonicalizeDeduplicatesRepeatedVocabularyInstances() {
        List<String> first = JsonStringListParser.parseLenient("[\"科幻\",\"动作\"]", MAPPER, true);
        List<String> second = JsonStringListParser.parseLenient("[\"科幻\",\"动作\"]", MAPPER, true);
        assertSame(first.get(0), second.get(0));
        assertSame(first.get(1), second.get(1));
    }

    @Test
    void parseToArrayNodeMatchesJacksonReadTree() throws Exception {
        List<String> samples = List.of(
                "[]",
                "[\"剧情\",\"科幻\"]",
                "[\"Sci-Fi \\\"Classic\\\"\",\"Line\\\\Break\"]",
                "[\"\\u79d1\\u5e7b\"]");
        for (String sample : samples) {
            assertEquals(MAPPER.readTree(sample), JsonStringListParser.parseToArrayNode(sample, MAPPER, true), sample);
        }
        assertEquals(MAPPER.createArrayNode(), JsonStringListParser.parseToArrayNode(null, MAPPER, true));
        assertEquals(MAPPER.createArrayNode(), JsonStringListParser.parseToArrayNode("not-json", MAPPER, true));
        assertEquals(MAPPER.createArrayNode(), JsonStringListParser.parseToArrayNode("{\"a\":1}", MAPPER, true));
    }

    @Test
    void fastParseReturnsExactOrderUnmodifiableListsAcrossSizes() {
        List<String> empty = JsonStringListParser.parseLenient("[]", MAPPER, true);
        List<String> one = JsonStringListParser.parseLenient("[\"科幻\"]", MAPPER, true);
        List<String> two = JsonStringListParser.parseLenient("[\"科幻\",\"动作\"]", MAPPER, true);
        List<String> three = JsonStringListParser.parseLenient("[\"剧情\",\"科幻\",\"动作\"]", MAPPER, true);
        List<String> four = JsonStringListParser.parseLenient("[\"a\",\"b\",\"c\",\"d\"]", MAPPER, false);

        assertEquals(List.of(), empty);
        assertEquals(List.of("科幻"), one);
        assertEquals(List.of("科幻", "动作"), two);
        assertEquals(List.of("剧情", "科幻", "动作"), three);
        assertEquals(List.of("a", "b", "c", "d"), four);

        for (List<String> list : List.of(empty, one, two, three, four)) {
            assertThrows(UnsupportedOperationException.class, () -> list.add("x"));
        }
        assertThrows(UnsupportedOperationException.class, () -> one.set(0, "x"));
        assertThrows(UnsupportedOperationException.class, () -> two.set(1, "x"));
        assertThrows(UnsupportedOperationException.class, () -> three.set(2, "x"));
    }
}
