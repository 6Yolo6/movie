package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class QuarkProgramDirectorySelectionTest {
    private static final String URL = "https://pan.quark.cn/s/program-fixture";
    private static final String CN = "后会友期";
    private static final String ALIAS = "I Miss You";
    private static final int YEAR = 2026;
    private static final String SOURCE = "[综艺] 后会友期 (2026) 更新20261211期";
    private static final String EPISODE = "2026-12-11_第9期_4K.mp4";
    private static final String ERROR = "Quark source program video scope could not be verified";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Fixture(QuarkAutoSaveClient client, QuarkMovieDirectoryAiClient ai,
            RestTemplate rest, Map<String, String> tree, Map<String, String> changedOnReread,
            List<String> reads) { }

    private Fixture fixture(Map<String, String> input) {
        var tree = new HashMap<>(input);
        var changedOnReread = new HashMap<String, String>();
        var reads = new ArrayList<String>();
        var readCounts = new HashMap<String, Integer>();
        var properties = new ResourceHubProperties();
        properties.getQuark().setToken("fixture-token");
        var rest = mock(RestTemplate.class);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        when(rest.postForEntity(contains("/get_share_detail"), any(HttpEntity.class), eq(String.class)))
                .thenAnswer(call -> {
                    HttpEntity<?> request = call.getArgument(1);
                    String url = String.valueOf(((Map<?, ?>) request.getBody()).get("shareurl"));
                    String key = url.contains("#/list/share/") ? url.substring(url.lastIndexOf('/') + 1) : "root";
                    reads.add(key);
                    assertTrue(tree.containsKey(key), "Outside fixture scope: " + key);
                    int count = readCounts.merge(key, 1, Integer::sum);
                    String entries = count > 1 && changedOnReread.containsKey(key)
                            ? changedOnReread.get(key) : tree.get(key);
                    return ResponseEntity.ok("{\"success\":true,\"data\":{\"list\":" + entries + "}}");
                });
        var ai = mock(QuarkMovieDirectoryAiClient.class);
        return new Fixture(new QuarkAutoSaveClient(builder, MAPPER, properties, ai), ai,
                rest, tree, changedOnReread, reads);
    }

    private static String directory(String fid, String name) {
        return MAPPER.createObjectNode().put("fid", fid).put("file_name", name).put("dir", true).toString();
    }

    private static String file(String fid, String name, long size) {
        return MAPPER.createObjectNode().put("fid", fid).put("file_name", name)
                .put("dir", false).put("size", size).toString();
    }

    private static String video(String name) {
        return file("v-" + Integer.toUnsignedString(name.hashCode()), name, 1000);
    }

    private static String list(String... entries) { return "[" + String.join(",", entries) + "]"; }
    private static String list(List<String> entries) { return "[" + String.join(",", entries) + "]"; }

    private QuarkAutoSaveClient.MovieShareSelection resolve(Fixture f, String shareUrl,
            String sourceTitle, Integer year) {
        return f.client().resolveProgramShareUrl(shareUrl, sourceTitle, CN, CN, null, ALIAS, year);
    }

    private void acceptsScope(Fixture f, String sourceTitle) {
        acceptsScope(f, URL, sourceTitle, f.tree().keySet());
    }

    private void acceptsScope(Fixture f, String shareUrl, String sourceTitle, Set<String> observedDirectories) {
        var selected = resolve(f, shareUrl, sourceTitle, YEAR);
        assertEquals(shareUrl, selected.shareUrl());
        assertTrue(selected.recursive());
        assertEquals(observedDirectories, new HashSet<>(f.reads()));
        assertEquals(observedDirectories.size() * 2, f.reads().size());
        for (String key : observedDirectories) assertEquals(2, Collections.frequency(f.reads(), key), key);
        verifyNoInteractions(f.ai());
    }

    private void rejectedWithoutAi(Fixture f) { rejectedWithoutAi(f, SOURCE, YEAR); }

    private void rejectedWithoutAi(Fixture f, String sourceTitle, Integer year) {
        var failure = assertThrows(IllegalStateException.class, () -> resolve(f, URL, sourceTitle, year));
        assertEquals(ERROR, failure.getMessage());
        verifyNoInteractions(f.ai());
    }

    @Test void acceptsResource11753WithObfuscatedProgramLabelAndDatedPeriodsAtTheOriginalScope() {
        var f = fixture(Map.of(
                "root", list(directory("program", "H【后!@会!#友!&其月】")),
                "program", list(video("2026.12.11_沉浸版第9期（下）_4K.mp4"),
                        video("2026.10.22_第1期_4K.mp4"), file("readme", "readme.md", 10))));
        acceptsScope(f, "[综艺] 后会友期 (2026) 更新20261211期");
    }

    @Test void acceptsResource11748WithNumericDirectoryAndExtraAndAdvanceEditions() {
        var f = fixture(Map.of(
                "root", list(directory("program", "1203")),
                "program", list(video("2026-12-11加更版.mp4"), video("2026-12-11抢鲜版.mp4"),
                        video("2026-12-10第9期上.mp4"), video("2026-12-10第9期下.mp4"))));
        acceptsScope(f, "后会友期（2026）芒臻4K更1211期");
    }

    @Test void acceptsResource11755WithInvisibleFormattingMixedLabelAndChineseDescriptions() {
        var f = fixture(Map.of(
                "root", list(directory("program", "H后会YQ")),
                "program", list(video("2026-12-11.加更版：旧友聊旅行.mkv"),
                        video("2026-11-19.第06期（下）：朋友坦言成长烦恼.mkv"))));
        acceptsScope(f, "后会友期\u200e(2026)4KSDR高码率AAC中字【8.6GB/集】更2026.12.11期，嘉宾");
    }

    @Test void acceptsAKnownEnglishAliasAsTheProgramSourceAndVideoIdentity() {
        var f = fixture(Map.of("root", list(video("I.Miss.You.2026-12-11.第9期.1080p.mp4"))));
        acceptsScope(f, "[综艺] I Miss You (2026) 更新20261211期");
    }

    @Test void keepsFullyVerifiedVideoAndSubtitleDirectoriesInTheOriginalRecursiveScope() {
        var f = fixture(Map.of(
                "root", list(directory("program", CN)),
                "program", list(video(EPISODE), directory("subtitles", "字幕")),
                "subtitles", list(file("subtitle", "后会友期.2026-12-11.第9期.ass", 20),
                        file("readme", "readme.md", 10))));
        acceptsScope(f, SOURCE);
    }

    @Test void preservesAnExplicitSourceFragmentAndVerifiesOnlyItsOwnSubtree() {
        var f = fixture(Map.of(
                "root", list(directory("foreign", "Other Show")),
                "program", list(video(EPISODE), directory("subtitles", "字幕")),
                "subtitles", list(file("subtitle", "第9期.srt", 20))));
        String scoped = URL + "#/list/share/program";
        acceptsScope(f, scoped, SOURCE, Set.of("program", "subtitles"));
        assertFalse(f.reads().contains("root"));
    }

    @ParameterizedTest(name = "foreign directory: {0}")
    @ValueSource(strings = {"Other Show", "R日落十分AN1"})
    void rejectsForeignDirectoryIdentitiesDespiteValidDateAndPeriodVideos(String name) {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("foreign", name)),
                "foreign", list(video(EPISODE)))));
    }

    @ParameterizedTest(name = "foreign video: {0}")
    @ValueSource(strings = {
            "2026-12-11.Other.Show.第1期.mp4",
            "2026-12-11.第1期.Other.Show.mp4",
            "2026-12-11.第1期.Other.Show.中字.mp4",
            "2026-12-11.第1期：Other.Show.中字.mp4"
    })
    void rejectsForeignVideoTextBeforeOrAfterThePeriodEvenWithChineseSubtitleWords(String name) {
        rejectedWithoutAi(fixture(Map.of("root", list(directory("program", CN)),
                "program", list(video(EPISODE), video(name)))));
    }

    private static Stream<Arguments> unverifiedNestedScopes() {
        return Stream.of(
                Arguments.of("unknown empty directory", "Unknown", list()),
                Arguments.of("foreign video inside subtitle directory", "字幕",
                        list(video("2026-12-11.Other.Show.第1期.mp4"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unverifiedNestedScopes")
    void rejectsUnverifiedSubdirectoriesInsteadOfNarrowingToDirectVideos(String description,
            String directoryName, String entries) {
        rejectedWithoutAi(fixture(Map.of(
                "root", list(video(EPISODE), directory("unverified", directoryName)),
                "unverified", entries)));
    }

    @Test void rejectsConflictingSourceOrDirectoryYears() {
        var source = fixture(Map.of("root", list(video(EPISODE))));
        rejectedWithoutAi(source, "[综艺] 后会友期 (2006) 更新20061211期", YEAR);
        verifyNoInteractions(source.rest());
        rejectedWithoutAi(fixture(Map.of("root", list(directory("program", "后会友期 (2006)")),
                "program", list(video(EPISODE)))));
    }

    @ParameterizedTest(name = "invalid or conflicting date: {0}")
    @ValueSource(strings = {
            "2025-12-11_第9期.mp4", "2026-02-30_第1期.mp4", "20260230_第1期.mp4"
    })
    void rejectsWrongYearAndImpossibleCalendarDates(String name) {
        rejectedWithoutAi(fixture(Map.of("root", list(video(name)))));
    }

    @ParameterizedTest(name = "unidentified dated video: {0}")
    @ValueSource(strings = {"2026-12-11_朋友聊天.mp4", "2026-12-11_Other.Show.mp4"})
    void aDateAloneCannotProveArbitraryRemainingVideoText(String name) {
        rejectedWithoutAi(fixture(Map.of("root", list(video(name)))));
    }

    @Test void rejectsAPdfOnlyScopeEvenWhenItsNameContainsTheProgramDateAndPeriod() {
        rejectedWithoutAi(fixture(Map.of("root",
                list(file("document", "后会友期.2026-12-11.第9期.pdf", 100)))));
    }

    private static Stream<Arguments> invalidSourceMetadata() {
        return Stream.of(
                Arguments.of("unidentified source", "[综艺] 未知节目 (2026)", YEAR),
                Arguments.of("target name inside another source", "Other Show 后会友期 (2026)", YEAR),
                Arguments.of("missing target year", SOURCE, null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSourceMetadata")
    void rejectsUnidentifiedSourceOrMissingYearBeforeReadingDirectories(String description,
            String sourceTitle, Integer year) {
        var f = fixture(Map.of("root", list(video(EPISODE))));
        rejectedWithoutAi(f, sourceTitle, year);
        verifyNoInteractions(f.rest());
    }

    @Test void rejectsAChangedNonVideoFileSizeDuringInventoryRevalidation() {
        var f = fixture(Map.of("root", list(video(EPISODE), file("readme", "readme.md", 10))));
        f.changedOnReread().put("root", list(video(EPISODE), file("readme", "readme.md", 11)));
        rejectedWithoutAi(f);
        assertEquals(2, Collections.frequency(f.reads(), "root"));
    }

    @Test void rejectsAChangedInitiallyEmptySubtitleDirectory() {
        var f = fixture(Map.of("root", list(video(EPISODE), directory("subtitles", "字幕")),
                "subtitles", list()));
        f.changedOnReread().put("subtitles", list(file("new", "new.txt", 10)));
        rejectedWithoutAi(f);
        assertEquals(2, Collections.frequency(f.reads(), "subtitles"));
    }

    @Test void rejectsAChangedParentInventoryEvenWhenAllVideoFilesRemainIdentical() {
        var f = fixture(Map.of("root", list(directory("program", CN)),
                "program", list(video(EPISODE))));
        f.changedOnReread().put("root", list(directory("program", "Other Show")));
        rejectedWithoutAi(f);
        assertEquals(2, Collections.frequency(f.reads(), "root"));
    }

    private static Map<String, String> depthTree(int depth) {
        var tree = new HashMap<String, String>();
        tree.put("root", list(directory("level1", CN)));
        for (int index = 1; index < depth; index++) {
            tree.put("level" + index, list(directory("level" + (index + 1), "4K")));
        }
        tree.put("level" + depth, list(video(EPISODE)));
        return tree;
    }

    @Test void acceptsThreeDirectoryLevelsButRejectsAnIncompleteFourthLevel() {
        acceptsScope(fixture(depthTree(3)), SOURCE);
        var deep = fixture(depthTree(4));
        rejectedWithoutAi(deep);
        assertFalse(deep.reads().contains("level4"));
    }

    @Test void rejectsDirectoryCyclesAndDuplicateDirectoryIdsWithoutRetryingTheSameScope() {
        var cycle = fixture(Map.of("root", list(directory("program", CN)),
                "program", list(video(EPISODE), directory("program", "字幕"))));
        rejectedWithoutAi(cycle);
        assertEquals(1, Collections.frequency(cycle.reads(), "program"));
        var duplicate = fixture(Map.of("root", list(directory("program", CN), directory("program", "4K")),
                "program", list(video(EPISODE))));
        rejectedWithoutAi(duplicate);
        assertEquals(1, Collections.frequency(duplicate.reads(), "program"));
    }

    private static Map<String, String> directoryCountTree(int count) {
        var tree = new HashMap<String, String>();
        var root = new ArrayList<String>();
        root.add(video(EPISODE));
        for (int index = 1; index < count; index++) {
            String fid = "directory" + index;
            root.add(directory(fid, "字幕"));
            tree.put(fid, list());
        }
        tree.put("root", list(root));
        return tree;
    }

    private static String documents(int count, String prefix) {
        var entries = new ArrayList<String>();
        for (int index = 0; index < count; index++) {
            entries.add(file(prefix + index, prefix + index + ".md", 10));
        }
        return list(entries);
    }

    private static Map<String, String> rootItemCountTree(int count) {
        var entries = new ArrayList<String>();
        entries.add(video(EPISODE));
        for (int index = 1; index < count; index++) entries.add(file("note" + index, "note" + index + ".md", 10));
        return Map.of("root", list(entries));
    }

    private static Map<String, String> totalItemCountTree(int count) {
        var tree = new HashMap<String, String>();
        var root = new ArrayList<String>();
        root.add(video(EPISODE));
        int remaining = count - 9;
        for (int index = 0; index < 8; index++) {
            String fid = "batch" + index;
            root.add(directory(fid, "字幕"));
            int entries = Math.min(256, remaining);
            tree.put(fid, documents(entries, "note-" + index + "-"));
            remaining -= entries;
        }
        tree.put("root", list(root));
        return tree;
    }

    private static Stream<Arguments> boundedTrees() {
        return Stream.of(
                Arguments.of("64 directories are fully verified", directoryCountTree(64), true),
                Arguments.of("65 directories are rejected", directoryCountTree(65), false),
                Arguments.of("256 entries in one directory are fully verified", rootItemCountTree(256), true),
                Arguments.of("257 entries in one directory are rejected", rootItemCountTree(257), false),
                Arguments.of("2048 total entries are fully verified", totalItemCountTree(2048), true),
                Arguments.of("2049 total entries are rejected", totalItemCountTree(2049), false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("boundedTrees")
    void enforcesDirectoryPerDirectoryAndTotalInventoryBounds(String description,
            Map<String, String> tree, boolean accepted) {
        var f = fixture(tree);
        if (accepted) acceptsScope(f, SOURCE);
        else rejectedWithoutAi(f);
    }
}
