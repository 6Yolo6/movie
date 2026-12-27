package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QuarkQqFilePlanTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = "https://pan.quark.cn/s/fixture?pwd=demo";
    private static final String SCOPE = ROOT + "#/list/share/scope";
    private static final String SUB = ROOT + "#/list/share/sub";

    private static ObjectNode folder(String fid, String name) {
        return JSON.createObjectNode().put("fid", fid).put("file_name", name).put("dir", true);
    }

    private static ObjectNode file(String fid, String name) {
        return folder(fid, name).put("dir", false).put("size", 123);
    }

    private static ObjectNode listing(JsonNode... items) {
        var data = JSON.createObjectNode();
        data.putArray("list").addAll(List.of(items));
        return data;
    }

    @Test void materialSelectionChecksActualPathsAndDropsOtherFiles() {
        var policy = new MaterialFiles("电子书", "红楼梦", "广告", Long.MAX_VALUE);
        var tree = Map.of(ROOT, listing(folder("scope", "红楼梦"), file("z", "其他书籍.pdf")),
                SCOPE, listing(file("a", "原文.epub"), file("b", "影片.mp4"), file("c", "启动.exe"),
                        file("d", "下载.torrent"), file("e", "广告.txt"), file("f", "课件.docx")));
        var plan = new QuarkQqFilePlan(tree::get, "广告", true, policy).buildMaterials(ROOT);
        assertTrue(plan.selection().get("0").endsWith(":10"));
        assertTrue(plan.selection().get("scope").endsWith(":100000"));
        assertEquals(2, plan.entries().size());
        assertTrue(plan.entries().contains(new MaterialFiles.Entry("红楼梦/原文.epub", false, 123)));
        refuses("FILTERED", () -> new QuarkQqFilePlan(url -> listing(file("x", "红楼梦.mp4")), "", true, policy).buildMaterials(ROOT));
    }

    @Test void requestedExamYearMustMatchTheActualDocument() {
        var policy = new MaterialFiles("考公", "2026 行测", "", Long.MAX_VALUE);
        assertFalse(policy.accept("2026 行测/2025 真题.pdf", 15));
        assertTrue(policy.accept("2026 行测/真题.pdf", 15));
        assertFalse(policy.accept("2026 行测/真题.zip", 15));
    }

    private static void refuses(String reason, Runnable call) {
        assertEquals("QUARK_FILE_PLAN_" + reason, assertThrows(IllegalStateException.class, call::run).getMessage());
    }

    @Test void matchesPythonDriveFixtureWithWhitespaceUnicodeAndSkippedBranches() {
        // Same inputs and reference digest as DriveFixture in tools/tests/test_quark_account_routing.py.
        var root = listing(folder("sub", "4K 内封字幕"), folder("other", "other"), file("image", "poster.jpg"));
        var sub = listing(file("video", " 惊奇女士-S01E02.mp4"), file("skip", "敏感.mp4"), file("caption", "02.srt"));
        var reads = new ArrayList<String>();
        var plan = new QuarkQqFilePlan(url -> {
            reads.add(url);
            return Map.of(SCOPE, root, SUB, sub).get(url);
        }, "other,敏感", false);
        var visible = plan.read(SCOPE);
        assertEquals(2, visible.path("list").size());
        assertEquals(3, root.path("list").size());
        assertEquals(" 惊奇女士-S01E02.mp4", plan.read(SUB).at("/list/0/file_name").asText());
        assertEquals(Map.of(
                "scope", "fbca3324d8284252e0d2055a5ca128aa272ccdad10777a6f655afcadd70eef0f:101",
                "sub", "225014633e20f3027ea02c33bd4811ce2ee6ae1d46fd88e7bc406e351c4aa5b9:101"), plan.build(SCOPE, true));
        assertEquals(List.of(SCOPE, SUB), reads);
        assertFalse(plan.allVideosFiltered());
        refuses("INVALID", () -> plan.read(ROOT));
        refuses("INVALID", () -> plan.build(ROOT + "#/list/share/other", true));
        refuses("INVALID", () -> plan.build(SUB.replace("demo", "changed"), true));
        assertEquals(List.of(SCOPE, SUB), reads);
    }

    @Test void ignoresLaunchersRiskyPathsAndSensitiveFilesUsingBothDictionaries() {
        var data = listing(file("a", "Avatar.mp4"), file("b", "nsfw.mp4"), file("c", "AＶ.mkv"),
                file("d", "短，信.srt"), file("e", "片名.mp4.ＥＸＥ"), file("f", "说明.url"),
                file("g", "../movie.mkv"), file("h", "folder\\movie.mkv"), file("i", "％２ｆescape.mkv"),
                file("j", "正常.torrent"), file("k", "正常.ass"), file("l", "正常.nfo"), folder("m", "色情"),
                folder("n", "．．"), folder("o", "目录／子项"), file("p", "Movie.NSFW.Copy.mp4"),
                file("q", "Movie.AV1.1080p.mkv"));
        var plan = new QuarkQqFilePlan(url -> data, "广告，短信", false);
        assertEquals(4, plan.read(ROOT).path("list").size());
        assertTrue(plan.build(ROOT, true).get("0").endsWith(":10000000001100001"));
        assertTrue(new QuarkQqFilePlan(url -> data, "短信", true).build(ROOT, true).get("0").endsWith(":10000000011100001"));
    }

    @Test void recursionKeepsAttachmentOnlySiblingsAndDropsFullyExcludedFolders() {
        var tree = Map.of(ROOT, listing(folder("a", "剧集"), folder("b", "字幕"), folder("c", "附件")),
                ROOT + "#/list/share/a", listing(file("m", "01.mkv")),
                ROOT + "#/list/share/b", listing(file("s", "01.srt")),
                ROOT + "#/list/share/c", listing(file("x", "下载器.exe")));
        var result = new QuarkQqFilePlan(tree::get, "", false).build(ROOT, true);
        assertEquals(3, result.size());
        assertTrue(result.get("0").endsWith(":110"));
        assertTrue(result.get("a").endsWith(":1"));
        assertTrue(result.get("b").endsWith(":1"));
    }

    @Test void acceptsTheAv1CodecAfterChineseTitlesButStillChecksOtherLabelsAndConfiguration() {
        var data = listing(file("a", "影片.AV1.1080p.mkv"), file("b", "影片.ＡＶ１.ＮＳＦＷ.mkv"),
                file("c", "影片.AV.1080p.mkv"), file("d", "影片.AV12.mkv"));
        var plan = new QuarkQqFilePlan(url -> data, "", false);
        assertTrue(plan.build(ROOT, true).get("0").endsWith(":1000"));
        var configured = new QuarkQqFilePlan(url -> data, "AV1", false);
        refuses("FILTERED", () -> configured.build(ROOT, true));
    }

    @Test void nonrecursiveSelectionLeavesUnverifiedSubfoldersUnread() {
        var plan = new QuarkQqFilePlan(url -> {
            assertEquals(SCOPE, url);
            return listing(folder("a", "旁边的影片"), file("b", "电影.mkv"), file("c", "字幕.srt"));
        }, null, false);
        assertTrue(plan.build(SCOPE, false).get("scope").endsWith(":011"));
    }

    @Test void distinguishesAllVideosBlockedFromNoVideoAndDoesNotReturnAnAttachmentOnlyPlan() {
        var plan = new QuarkQqFilePlan(url -> listing(file("x", "过滤片名.avi"), file("s", "01.ass")), "过滤", false);
        refuses("FILTERED", () -> plan.build(ROOT, true));
        assertTrue(plan.allVideosFiltered());
        var empty = new QuarkQqFilePlan(url -> listing(), "", false);
        assertTrue(empty.read(ROOT).path("list").isEmpty());
        assertFalse(empty.allVideosFiltered());
    }

    @Test void usesProviderAncestryOnAnExplicitFragmentAndRejectsUnknownScopesBeforeReading() {
        var data = listing(file("v", "01.mkv"));
        data.putArray("paths").addObject().put("name", "敏感父目录");
        var plan = new QuarkQqFilePlan(url -> data, "敏感", false);
        refuses("FILTERED", () -> plan.build(SCOPE, true));
        data.remove("paths");
        data.putArray("full_path").addObject().put("file_name", "敏感父目录");
        refuses("FILTERED", () -> plan.build(SCOPE, true));
        var untouched = new QuarkQqFilePlan(url -> fail("Unexpected read"), "", false);
        for (String url : List.of(ROOT + "#/unknown", SCOPE + "/kid", ROOT.replace("pan.quark.cn", "example.com"))) {
            refuses("INVALID", () -> untouched.build(url, true));
        }
    }

    @Test void acceptsReorderingAndTokenRefreshButRefusesChangesEvenInExcludedEntries() {
        var movie = file("v", "movie.mp4");
        var skip = file("x", "skip.exe");
        var data = listing(movie, skip);
        var plan = new QuarkQqFilePlan(url -> data, "", false);
        plan.read(ROOT);
        movie.put("share_fid_token", "refreshed");
        data.putArray("list").add(skip).add(movie);
        assertEquals(1, plan.read(ROOT).path("list").size());
        skip.put("size", 456);
        refuses("CHANGED", () -> plan.read(ROOT));
    }

    @Test void refusesDuplicatesMalformedListsAndExcessiveDepth() {
        var root = listing(folder("scope", "目标"), file("video", "a.mp4"));
        var plan = new QuarkQqFilePlan(Map.of(ROOT, root, SCOPE, listing(file("video", "b.mp4")))::get, "", false);
        refuses("INVALID", () -> plan.build(ROOT, true));
        var duplicateName = new QuarkQqFilePlan(url -> listing(file("v1", "a.mp4"), file("v2", "a.mp4")), "", false);
        refuses("INVALID", () -> duplicateName.build(ROOT, true));
        for (var item : List.of(file("v", "a\nb.mp4"), file("0", "a.mp4"), file("v", "a.mp4").put("dir", 0))) {
            refuses("SOURCE", () -> new QuarkQqFilePlan(url -> listing(item), "", false).build(ROOT, true));
        }
        var deep = new QuarkQqFilePlan(url -> {
            int n = url.equals(ROOT) ? 0 : Integer.parseInt(url.substring(url.lastIndexOf('/') + 1));
            return listing(folder(Integer.toString(n + 1), "下一层"));
        }, "", false);
        refuses("LIMIT", () -> deep.build(ROOT, true));
    }
}
