package com.gying.movie.service.impl;

import com.gying.movie.utils.IcuPool;
import com.ibm.icu.text.BreakIterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogTextIndexTokenizerTest {
    @Test
    void preservesNullEmptyStopWordsAndConceptExpansion() {
        for (String input : Arrays.asList(null, "", " \t\n", "的 和 the movie film", "time travel", "太空宇航员")) {
            assertEquals(referenceTokens(input), CatalogTextIndex.tokens(input));
        }
        assertTrue(CatalogTextIndex.tokens(null).isEmpty());
        assertTrue(CatalogTextIndex.tokens("太空").contains("concept:1"));
    }

    @Test
    void preservesSupplementaryAndUnpairedSurrogateHandling() {
        for (String input : List.of("𐐀𞥐", "𠮷 太空 😀", "\uD800", "\uDC00", "\uD800x\uDC00", "\uDC00\uD800")) {
            assertEquals(referenceTokens(input), CatalogTextIndex.tokens(input));
        }
    }

    @Test
    void preservesNormalizationAndTheSixThousandCharacterBoundary() {
        for (String input : List.of("ＡＢＣ１２３", "e\u0301", "a".repeat(5999) + "𐐀",
                "x".repeat(6000) + "太空", "e\u0301".repeat(4000))) {
            assertEquals(referenceTokens(input), CatalogTextIndex.tokens(input));
        }
    }

    @Test
    void matchesStreamReferenceAcrossAllUnicodeCodePointBlocks() {
        for (int start = 0; start <= Character.MAX_CODE_POINT; start += 512) {
            StringBuilder input = new StringBuilder(1024);
            for (int codePoint = start; codePoint <= Character.MAX_CODE_POINT && codePoint < start + 512; codePoint++) {
                input.appendCodePoint(codePoint);
            }
            assertEquals(referenceTokens(input.toString()), CatalogTextIndex.tokens(input.toString()), "Unicode block " + start);
        }
    }

    @Test
    void matchesStreamReferenceForDeterministicUtf16Inputs() {
        Random random = new Random(20261212L);
        for (int sample = 0; sample < 2000; sample++) {
            StringBuilder input = new StringBuilder();
            for (int offset = 0, length = random.nextInt(128); offset < length; offset++) input.append((char) random.nextInt(65536));
            assertEquals(referenceTokens(input.toString()), CatalogTextIndex.tokens(input.toString()), "UTF-16 sample " + sample);
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> referenceTokens(String input) {
        Set<String> stop = (Set<String>) ReflectionTestUtils.getField(CatalogTextIndex.class, "STOP");
        List<List<String>> concepts = (List<List<String>>) ReflectionTestUtils.getField(CatalogTextIndex.class, "CONCEPTS");
        String text = Normalizer.normalize(Objects.toString(input, ""), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if (text.length() > 6000) text = text.substring(0, 6000);
        String normalized = text;
        List<String> result = IcuPool.withChineseWordBreaker(iterator -> {
            List<String> found = new ArrayList<>();
            iterator.setText(normalized);
            int start = iterator.first();
            for (int end = iterator.next(); end != BreakIterator.DONE; start = end, end = iterator.next()) {
                String token = normalized.substring(start, end).trim();
                if (token.codePoints().anyMatch(Character::isLetterOrDigit) && !stop.contains(token)) found.add(token);
            }
            return found;
        });
        for (int index = 0; index < concepts.size(); index++) {
            boolean matched = false;
            for (String value : concepts.get(index)) if (text.contains(value)) { matched = true; break; }
            if (matched) result.add("concept:" + index);
        }
        return result;
    }
}
