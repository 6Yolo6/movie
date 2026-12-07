package com.gying.movie.utils;

import com.ibm.icu.text.BreakIterator;
import com.ibm.icu.text.Transliterator;
import com.ibm.icu.util.ULocale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Function;
import java.util.function.Supplier;

/** Small bounded pools for heavy ICU4J engines to avoid pinning per-thread copies across Tomcat workers. */
public final class IcuPool {
    private static final int POOL_SIZE = 4;
    private static final ArrayBlockingQueue<Transliterator> SIMPLIFY = new ArrayBlockingQueue<>(POOL_SIZE);
    private static final ArrayBlockingQueue<Transliterator> PINYIN = new ArrayBlockingQueue<>(POOL_SIZE);
    private static final ArrayBlockingQueue<BreakIterator> CHINESE_WORDS = new ArrayBlockingQueue<>(POOL_SIZE);

    private IcuPool() { }

    public static String toSimplified(String input) {
        if (input == null || input.isEmpty()) return input == null ? "" : input;
        return borrow(SIMPLIFY, () -> Transliterator.getInstance("Traditional-Simplified"),
                engine -> engine.transliterate(input));
    }

    public static String toPinyin(String input) {
        if (input == null || input.isEmpty()) return input == null ? "" : input;
        return borrow(PINYIN, () -> Transliterator.getInstance("Han-Latin; NFD; [:Nonspacing Mark:] Remove; NFC"),
                engine -> engine.transliterate(input));
    }

    public static <R> R withChineseWordBreaker(Function<BreakIterator, R> action) {
        return borrow(CHINESE_WORDS, () -> BreakIterator.getWordInstance(ULocale.CHINESE), action);
    }

    private static <T, R> R borrow(ArrayBlockingQueue<T> pool, Supplier<T> factory, Function<T, R> action) {
        T item = pool.poll();
        if (item == null) {
            item = factory.get();
        }
        try {
            return action.apply(item);
        } finally {
            pool.offer(item);
        }
    }
}
