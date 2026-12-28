package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BaiduWebClientTest {
    @TempDir Path temp;
    final ObjectMapper mapper = new ObjectMapper();
    ResourceHubProperties properties;
    BaiduSessionVault vault;
    Fake transport;
    BaiduWebClient client;
    @BeforeEach void setup() {
        properties = new ResourceHubProperties();
        properties.getBaidu().setSessionStatePath(temp.resolve("private/session.json").toString());
        properties.getBaidu().setSessionKeyPath(temp.resolve("private/session.key").toString());
        vault = new BaiduSessionVault(properties, mapper);
        vault.save("100", "fixture", List.of(new BaiduSessionVault.Cookie("BDUSS", "fixture-session", ".baidu.com", "/", Instant.now().getEpochSecond()+3600, true),
                new BaiduSessionVault.Cookie("PASSPORT", "private-passport", "passport.baidu.com", "/", -1, true)), false);
        transport = new Fake(); client = new BaiduWebClient(properties, vault, mapper, transport);
        transport.shared.put("root", "["+file("11", "Movie.mkv", "/source/Movie.mkv", 100, false, null)+"]");
        transport.owned.put("/", "["+file("20", "target", "/target", 0, true, null)+"]");
        transport.owned.put("/target", "[]");
    }
    @Test void accountProbeVerifiesSavedIdentityOnceWithoutMutatingRemoteData() {
        client.verifyAccount();
        assertEquals(1, transport.count("GET", "/api/gettemplatevariable"));
        assertEquals(1, transport.count("GET", "/api/user/getinfo"));
        transport.overrides.put("/api/user/getinfo", ok("{\"errno\":0,\"records\":[{\"uk\":101}]}"));
        assertEquals("ACCOUNT_CHANGED", assertThrows(BaiduActionException.class, client::verifyAccount).code());
        assertTrue(transport.requests.stream().allMatch(request -> request.method().equals("GET")));
    }

    @Test void theOfficialTokenLoginErrorStopsBeforeAccountAndSourceRequests() {
        transport.overrides.put("/api/gettemplatevariable", ok("{\"errno\":-6}"));
        transport.overrides.put("/api/user/getinfo", new BaiduWebClient.WebResponse(
                400, Map.of(), "{\"errno\":2}".getBytes(StandardCharsets.UTF_8)));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target"));

        assertEquals("LOGIN_REQUIRED", error.code());
        assertTrue(error.actionRequired());
        assertFalse(error.uncertain());
        assertEquals(1, transport.count("GET", "/api/gettemplatevariable"));
        assertEquals(0, transport.count("GET", "/api/user/getinfo"));
        assertEquals(0, transport.count("GET", "/s/1source"));
        assertTrue(transport.requests.stream().allMatch(request -> request.method().equals("GET")));
    }

    @Test void accountHttpFailurePreservesItsStatusStageAndIntegerErrnoWithoutTheBody() {
        transport.overrides.put("/api/user/getinfo", new BaiduWebClient.WebResponse(
                400, Map.of(), "{\"errno\":2,\"message\":\"fixture private account detail\"}".getBytes(StandardCharsets.UTF_8)));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target"));

        assertEquals("BAIDU_HTTP_400_ACCOUNT_INFO_ERRNO_2", error.code());
        assertTrue(BaiduWebClient.isSafeDiagnosticCode(error.code()));
        assertFalse(error.uncertain());
        assertFalse(error.getMessage().contains("fixture private"));
        assertEquals(0, transport.count("GET", "/s/1source"));
        assertTrue(transport.requests.stream().allMatch(request -> request.method().equals("GET")));
    }

    @Test void anAccountApiErrorCannotBeReportedAsAnExpiredSourceShare() {
        transport.overrides.put("/api/user/getinfo", ok("{\"errno\":2}"));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target"));

        assertEquals("BAIDU_API_2_ACCOUNT_INFO", error.code());
        assertTrue(BaiduWebClient.isSafeDiagnosticCode(error.code()));
        assertTrue(error.actionRequired());
        assertEquals(0, transport.count("GET", "/s/1source"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"-12,NEG_12", "-20,NEG_20", "-21,NEG_21", "112,112", "115,115"})
    void shareVerificationFailureRetainsOnlyItsStageAndErrno(int errno, String code) {
        transport.overrides.put("/share/verify", ok("{\"errno\":" + errno + ",\"message\":\"private detail\"}"));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source", "abcd", "/target"));

        assertEquals("BAIDU_API_" + code + "_SOURCE_VERIFICATION", error.code());
        assertTrue(BaiduWebClient.isSafeDiagnosticCode(error.code()));
        assertTrue(error.actionRequired());
        assertFalse(error.retryable());
        assertFalse(error.uncertain());
        assertEquals(1, transport.count("POST", "/share/verify"));
        assertEquals(0, transport.count("GET", "/share/list"));
        assertEquals(0, transport.count("POST", "/share/transfer"));
    }

    @Test void shareDirectoryRejectionAfterSuccessfulVerificationStopsBeforeAnyWrite() {
        transport.needsCode = true;
        transport.overrides.put("/share/list", ok("{\"errno\":-21,\"message\":\"private detail\"}"));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source?pwd=abcd", null, "/target"));

        assertEquals("BAIDU_API_NEG_21_SOURCE_DIRECTORY", error.code());
        assertTrue(BaiduWebClient.isSafeDiagnosticCode(error.code()));
        assertFalse(error.getMessage().contains("private detail"));
        assertTrue(error.actionRequired());
        assertFalse(error.retryable());
        assertFalse(error.uncertain());
        assertTrue(transport.verified);
        assertEquals(1, transport.count("GET", "/api/user/getinfo"));
        assertEquals(1, transport.count("GET", "/share/list"));
        assertEquals(List.of("/share/verify"), transport.requests.stream().filter(r -> r.method().equals("POST"))
                .map(r -> r.uri().getPath()).toList());
    }

    @Test void directoryRejectionAfterOwnShareCreationPreservesUncertaintyAndIsNotASourceError() {
        transport.owner = "100";
        transport.overrides.put("/share/list", ok("{\"errno\":-21}"));

        var error = assertThrows(BaiduActionException.class, () -> client.createOwnShare("/target"));

        assertEquals("BAIDU_API_NEG_21_OWN_SHARE_DETAILS", error.code());
        assertTrue(BaiduWebClient.isSafeDiagnosticCode(error.code()));
        assertTrue(error.actionRequired());
        assertFalse(error.retryable());
        assertTrue(error.uncertain());
        assertEquals(1, transport.count("GET", "/share/list"));
        assertEquals(1, transport.count("POST", "/share/pset"));
    }

    @Test void theSameErrnoAtSubmissionRemainsADefiniteRejection() {
        var plan = client.planTransfer("https://pan.baidu.com/s/1source", null, "/target");
        transport.overrides.put("/share/transfer", ok("{\"errno\":-12}"));
        var error = assertThrows(BaiduActionException.class, () -> client.transfer(plan));
        assertEquals("BAIDU_API_NEG_12_TRANSFER_SUBMISSION", error.code());
        assertTrue(error.actionRequired());
        assertFalse(error.retryable());
        assertFalse(error.uncertain());
        assertEquals(1, transport.count("POST", "/share/transfer"));
    }

    @Test void aSourceReadHttpErrorKeepsTheFailureStageAndIsNeverAnUncertainWrite() {
        transport.overrides.put("/share/list", new BaiduWebClient.WebResponse(
                503, Map.of(), "{\"errno\":-2}".getBytes(StandardCharsets.UTF_8)));

        var error = assertThrows(BaiduActionException.class,
                () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target"));

        assertEquals("BAIDU_HTTP_503_SOURCE_DIRECTORY_ERRNO_NEG_2", error.code());
        assertTrue(error.retryable());
        assertFalse(error.uncertain());
        assertTrue(transport.requests.stream().allMatch(request -> request.method().equals("GET")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"400,false,false", "401,true,true", "429,false,false", "503,false,true"})
    void transferHttpDiagnosticRetainsTheExistingWriteUncertainty(int status, boolean actionRequired, boolean uncertain) {
        var plan = client.planTransfer("https://pan.baidu.com/s/1source", null, "/target");
        transport.overrides.put("/share/transfer", new BaiduWebClient.WebResponse(
                status, Map.of(), "{\"errno\":31067}".getBytes(StandardCharsets.UTF_8)));

        var error = assertThrows(BaiduActionException.class, () -> client.transfer(plan));

        assertEquals("BAIDU_HTTP_" + status + "_TRANSFER_SUBMISSION_ERRNO_31067", error.code());
        assertEquals(actionRequired, error.actionRequired());
        assertEquals(uncertain, error.uncertain());
        assertEquals(1, transport.count("POST", "/share/transfer"));
        assertEquals(0, transport.count("POST", "/share/pset"));
    }

    @Test void normalizesOnlyExactHostsAndRejectsAmbiguousUrls() {
        assertEquals("https://pan.baidu.com/s/1abcd?pwd=a1B2", BaiduWebClient.normalizedShareUrl("http://yun.baidu.com/share/init?surl=abcd&pwd=a1B2", null));
        for (String url : List.of("https://pan.baidu.com.evil/s/1abc", "https://user@pan.baidu.com/s/1abc", "https://pan.baidu.com:443/s/1abc", "https://pan.baidu.com/s/1abc#x", "https://pan.baidu.com/s/1abc?pwd=abcd&pwd=efgh", "https://pan.baidu.com/s/1abc?pwd=toolong")) assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizedShareUrl(url, null));
        assertEquals(BaiduWebClient.normalizedShareUrl("https://pan.baidu.com/s/1abc", "abcd"), BaiduWebClient.normalizeShareUrl("https://pan.baidu.com/s/1abc", "abcd"));
    }
    @Test void discoveredLinksRecoverBrowserFragmentsAndUseOnlyAValidEmbeddedCode() {
        String expected = "https://pan.baidu.com/s/1abc?pwd=a1B2";
        for (String suffix : List.of("#", "#tag")) {
            assertEquals(expected, BaiduWebClient.normalizeDiscoveredShareUrl(expected + suffix, "提取码："));
        }
        assertEquals(expected, BaiduWebClient.normalizeDiscoveredShareUrl(expected, "a1B2备注"));
        assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizeDiscoveredShareUrl("https://pan.baidu.com/s/1abc", "提取码："));
        assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizeShareUrl(expected + "#", "a1B2"));
    }

    @Test void discoveredFormattingDoesNotRelaxHostAuthorityOrAmbiguousQueryGuards() {
        for (String url : List.of("https://pan.baidu.com.evil/s/1abc#", "https://user@pan.baidu.com/s/1abc#",
                "https://pan.baidu.com:443/s/1abc#", "https://pan.baidu.com/s/1abc?pwd=abcd&pwd=efgh#",
                "https://pan.baidu.com/s/1abc?pwd=bad#", "https://pan.baidu.com/s/1abc#\n",
                "https://pan.baidu.com/s/1abc#" + "x".repeat(1000))) {
            assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizeDiscoveredShareUrl(url, null));
        }
    }

    @Test void planIsReadOnlyAndCredentialsAreNotPersisted() throws Exception {
        var plan=client.planTransfer("https://pan.baidu.com/s/1source", null, "/target");
        assertEquals(List.of("11"), plan.sourceRootFsids());
        assertEquals(List.of(new BaiduWebClient.ExpectedFile("Movie.mkv",100,false)), plan.expectedFiles());
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
        String saved=mapper.writeValueAsString(plan);
        assertFalse(saved.contains("fixture-session")); assertFalse(saved.contains("fixture-token"));
        assertTrue(transport.requests.stream().allMatch(r -> !r.headers().firstValue("Cookie").orElse("").contains("PASSPORT")));
    }
    @Test void wholeRootPolicySkipsMixedDisabledAndUnknownSubtrees() {
        transport.shared.put("root", "["+file("11","Video","/Video",0,true,null)+","+file("12","OnlySeed.torrent","/OnlySeed.torrent",120,false,null)+"]");
        transport.shared.put("/Video", "["+file("13","movie.mkv","/Video/movie.mkv",100,false,null)+","+file("14","readme.exe","/Video/readme.exe",1,false,null)+"]");
        var plan=client.planTransfer("https://pan.baidu.com/s/1source",null,"/target",false,true);
        assertEquals(List.of("12"),plan.sourceRootFsids());
        assertFalse(BaiduWebClient.hasVideoFiles(plan)); assertTrue(BaiduWebClient.hasTorrentFiles(plan));
        assertTrue(BaiduWebClient.matchesFilePolicy(plan,false,true)); assertFalse(BaiduWebClient.matchesFilePolicy(plan,true,false));
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void recursivelyPreservesExpectedHierarchy() {
        transport.shared.put("root", "["+file("11","Season","/Season",0,true,null)+"]");
        transport.shared.put("/Season", "["+file("12","one.mkv","/Season/one.mkv",50,false,null)+"]");
        var plan=client.planTransfer("https://pan.baidu.com/s/1source",null,"/target");
        assertEquals(List.of(new BaiduWebClient.ExpectedFile("Season",0,true),new BaiduWebClient.ExpectedFile("Season/one.mkv",50,false)),plan.expectedFiles());
    }
    @Test void sharedDirectoryLiteralFlagsPreserveTheExactHierarchy() {
        transport.shared.put("root", "[{\"fs_id\":11,\"server_filename\":\"Season\",\"path\":\"/Season\",\"size\":\"0\",\"isdir\":\"1\"}]");
        transport.shared.put("/Season", "[{\"fs_id\":12,\"server_filename\":\"one.mkv\",\"path\":\"/Season/one.mkv\",\"size\":100,\"isdir\":\"0\"}]");
        var plan = client.planTransfer("https://pan.baidu.com/s/1source", null, "/target");
        assertEquals(List.of(new BaiduWebClient.ExpectedFile("Season", 0, true),
                new BaiduWebClient.ExpectedFile("Season/one.mkv", 100, false)), plan.expectedFiles());
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void sharedDirectoryFlagsRejectNonCanonicalStringsAndIntegerOverflow() {
        for (String flag : List.of("2", "-1", "4294967296", "4294967297", "\"00\"", "\"01\"", "\"+1\"",
                "\"-0\"", "\" 1\"", "\"1 \"", "\"1.0\"", "\"1e0\"", "\"１\"", "true", "null", "1.0", "1e0")) {
            transport.shared.put("root", "[{\"fs_id\":11,\"server_filename\":\"Movie.mkv\",\"path\":\"/Movie.mkv\",\"size\":100,\"isdir\":" + flag + "}]");
            assertEquals("SOURCE_INVALID", assertThrows(BaiduActionException.class,
                    () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target")).code());
        }
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void ownedDirectoryFlagsRemainStrictJsonIntegers() {
        for (String flag : List.of("\"0\"", "\"1\"", "4294967296", "4294967297")) {
            transport.owned.put("/target", "[{\"fs_id\":30,\"server_filename\":\"Movie.mkv\",\"path\":\"/target/Movie.mkv\",\"size\":100,\"isdir\":" + flag + "}]");
            assertEquals("DESTINATION_INVALID", assertThrows(BaiduActionException.class,
                    () -> client.verifyDestination(plan())).code());
        }
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void sharedFileSizeRemainsABoundedJsonInteger() {
        transport.shared.put("root", "[{\"fs_id\":11,\"server_filename\":\"Movie.mkv\",\"path\":\"/Movie.mkv\",\"size\":9223372036854775807,\"isdir\":\"0\"}]");
        assertEquals(Long.MAX_VALUE, client.planTransfer("https://pan.baidu.com/s/1source", null, "/target").expectedFiles().get(0).size());
        for (String size : List.of("\"100\"", "100.0", "1e2", "-1", "true", "null", "9223372036854775808")) {
            transport.shared.put("root", "[{\"fs_id\":11,\"server_filename\":\"Movie.mkv\",\"path\":\"/Movie.mkv\",\"size\":" + size + ",\"isdir\":\"0\"}]");
            assertEquals("SOURCE_INVALID", assertThrows(BaiduActionException.class,
                    () -> client.planTransfer("https://pan.baidu.com/s/1source", null, "/target")).code());
        }
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void pathTraversalAndWrongOwnedParentAreRejected() {
        transport.shared.put("root","["+file("11","..","/..",100,false,null)+"]");
        assertEquals("PATH_INVALID",assertThrows(BaiduActionException.class,()->client.planTransfer("https://pan.baidu.com/s/1source",null,"/target")).code());
        transport.owned.put("/target","["+file("11","Movie.mkv","/other/Movie.mkv",100,false,null)+"]");
        assertEquals("DESTINATION_INVALID",assertThrows(BaiduActionException.class,()->client.verifyDestination(plan())).code());
    }
    @Test void paginationDuplicatesCannotMasqueradeAsCompleteSource() {
        String repeated="["+String.join(",",Collections.nCopies(100,file("11","Movie.mkv","/Movie.mkv",100,false,null)))+"]";
        transport.shared.put("root",repeated);
        assertEquals("PAGINATION_INCOMPLETE",assertThrows(BaiduActionException.class,()->client.planTransfer("https://pan.baidu.com/s/1source",null,"/target")).code());
    }
    @Test void exactVerificationRejectsPartialExtraAndWrongSize() {
        assertFalse(client.verifyDestination(plan()));
        transport.owned.put("/target","["+file("30","Movie.mkv","/target/Movie.mkv",99,false,null)+"]"); assertFalse(client.verifyDestination(plan()));
        transport.owned.put("/target","["+file("30","Movie.mkv","/target/Movie.mkv",100,false,null)+","+file("31","extra.mkv","/target/extra.mkv",1,false,null)+"]"); assertFalse(client.verifyDestination(plan()));
        transport.owned.put("/target","["+file("30","Movie.mkv","/target/Movie.mkv",100,false,null)+"]"); assertTrue(client.verifyDestination(plan()));
    }
    @Test void sourceChangedBeforeTransferNeverPosts() {
        transport.shared.put("root","["+file("11","Movie.mkv","/source/Movie.mkv",101,false,null)+"]");
        assertEquals("SOURCE_CHANGED",assertThrows(BaiduActionException.class,()->client.transfer(plan())).code());
        assertEquals(0,transport.count("POST","/share/transfer")); assertEquals(0,transport.count("POST","/api/create"));
    }
    @Test void materialPlanSelectsOnlyMatchingDocumentsAndRestrictsTemporarySharing() {
        String target = "/GYing QQ Temp/materials/baidu-7";
        String name = "Python 入门.pdf";
        transport.shared.put("root", "[" + file("12", name, "/" + name, 100, false, null) + ","
                + file("13", "Python.mp4", "/Python.mp4", 100, false, null) + ","
                + file("14", "Java.pdf", "/Java.pdf", 100, false, null) + "]");
        var plan = client.planMaterials("https://pan.baidu.com/s/1source", target,
                new MaterialFiles("资料", "Python", "", System.currentTimeMillis() + 45_000));
        assertEquals(List.of("12"), plan.sourceRootFsids());
        transport.owned.put("/GYing QQ Temp/materials", "[" + file("20", "baidu-7", target, 0, true, null) + "]");
        transport.owned.put(target, "[" + file("21", name, target + "/" + name, 100, false, null) + "]");
        var evidence = client.inspectMaterialTransfer(plan);
        assertTrue(BaiduWebClient.matchesDestinationEvidence(plan, evidence));
        assertTrue(client.createMaterialShare(evidence).startsWith("https://pan.baidu.com/s/1owned?pwd="));
        var post = transport.requests.stream().filter(r -> r.uri().getPath().equals("/share/pset")).findFirst().orElseThrow();
        assertEquals("1", query(body(post)).get("period"));
        transport.owned.put(target, "[" + file("22", name, target + "/" + name, 100, false, null) + "]");
        assertThrows(BaiduActionException.class, () -> client.createMaterialShare(evidence));
        assertEquals(1, transport.count("POST", "/share/pset"));
    }

    @Test void moviePlanSelectsOnlyTheNestedFilmAndTransferRevalidatesThatScope() {
        movieCollection();
        var movie = new com.gying.movie.entity.MovieMetadata(); movie.setCategory("mv"); movie.setTitleCn("银翼杀手2049"); movie.setYear(2017);
        var plan = client.planMovieTransfer("https://pan.baidu.com/s/1source", null, "/target", false, movie, "银翼杀手系列合集");
        assertEquals(List.of("12"), plan.sourceRootFsids());
        assertEquals(List.of(new BaiduWebClient.ExpectedFile("银翼杀手2049.2017", 0, true),
                new BaiduWebClient.ExpectedFile("银翼杀手2049.2017/银翼杀手2049.2017.mkv", 100, false)), plan.expectedFiles());
        assertTrue(transport.requests.stream().allMatch(request -> request.method().equals("GET")));
        client.transfer(plan);
        assertEquals(1, transport.count("POST", "/share/transfer"));
        var post = transport.requests.stream().filter(request -> request.uri().getPath().equals("/share/transfer")).findFirst().orElseThrow();
        assertFalse(post.uri().toString().contains("11"));
    }
    @Test void moviePlanChangedInventoryAndWrongMovieNeverSubmit() {
        movieCollection();
        var movie = new com.gying.movie.entity.MovieMetadata(); movie.setCategory("mv"); movie.setTitleCn("银翼杀手2049"); movie.setYear(2017);
        var plan = client.planMovieTransfer("https://pan.baidu.com/s/1source", null, "/target", false, movie, null);
        transport.shared.put("/合集/银翼杀手2049.2017", "[" + file("14", "银翼杀手2049.2017.mkv", "/合集/银翼杀手2049.2017/银翼杀手2049.2017.mkv", 101, false, null) + "]");
        assertEquals("SOURCE_CHANGED", assertThrows(BaiduActionException.class, () -> client.transfer(plan)).code());
        movie.setTitleCn("不存在的影片");
        assertThrows(IllegalStateException.class, () -> client.planMovieTransfer("https://pan.baidu.com/s/1source", null, "/target", false, movie, null));
        assertEquals(0, transport.count("POST", "/share/transfer"));
        assertEquals(0, transport.count("POST", "/api/create"));
    }
    private void movieCollection() {
        transport.shared.put("root", "[" + file("11", "合集", "/合集", 0, true, null) + "]");
        transport.shared.put("/合集", "[" + file("12", "银翼杀手2049.2017", "/合集/银翼杀手2049.2017", 0, true, null) + ","
                + file("13", "银翼杀手2099.2025", "/合集/银翼杀手2099.2025", 0, true, null) + "]");
        transport.shared.put("/合集/银翼杀手2049.2017", "[" + file("14", "银翼杀手2049.2017.mkv", "/合集/银翼杀手2049.2017/银翼杀手2049.2017.mkv", 100, false, null) + "]");
        transport.shared.put("/合集/银翼杀手2099.2025", "[" + file("15", "S01E01.mkv", "/合集/银翼杀手2099.2025/S01E01.mkv", 100, false, null) + "]");
    }
    @Test void ambiguousTransferIsMarkedUncertainAndDefiniteRejectionIsNot() {
        transport.failurePath="/share/transfer";
        var error=assertThrows(BaiduActionException.class,()->client.transfer(plan())); assertTrue(error.uncertain()); assertEquals("NETWORK_UNAVAILABLE",error.code());
        transport.failurePath=null; transport.transfer="{\"errno\":12}";
        error=assertThrows(BaiduActionException.class,()->client.transfer(plan())); assertFalse(error.uncertain()); assertTrue(error.actionRequired());
    }
    @Test void foreignRedirectNeverReceivesSessionCookies() {
        transport.redirect="https://evil.example/steal";
        assertEquals("UNSAFE_UPSTREAM",assertThrows(BaiduActionException.class,()->client.planTransfer("https://pan.baidu.com/s/1source",null,"/target")).code());
        assertTrue(transport.requests.stream().allMatch(r -> r.uri().getHost().equals("pan.baidu.com")));
    }
    @Test void incompleteShareRecordsPreventNewShareCreation() {
        transport.records="{\"errno\":0,\"list\":null}";
        assertThrows(BaiduActionException.class,()->client.createOwnShare("/target")); assertEquals(0,transport.count("POST","/share/pset"));
        transport.records="{\"errno\":0,\"list\":[]}"; transport.failurePath="/share/record";
        assertThrows(BaiduActionException.class,()->client.createOwnShare("/target")); assertEquals(0,transport.count("POST","/share/pset"));
    }
    @Test void ownShareOwnerIsVerifiedAndPostValidationIsUncertain() {
        transport.owner="200"; assertFalse(client.validateOwnShare("https://pan.baidu.com/s/1owned"));
        transport.owner="100"; transport.failAfterShare=true;
        var error=assertThrows(BaiduActionException.class,()->client.createOwnShare("/target")); assertTrue(error.uncertain()); assertEquals(1,transport.count("POST","/share/pset"));
    }
    @Test void existingMetadataMustMatchDigestNameAndSizeBeforeReuse() throws Exception {
        byte[] bytes="d4:infod6:lengthi1e4:name1:xee".getBytes(StandardCharsets.UTF_8);
        String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(bytes));
        transport.owned.put("/target","["+file("30","seed.torrent","/target/seed.torrent",bytes.length,false,digest)+"]");
        assertEquals("30",client.p2pUpload("/target","seed.torrent",bytes)); assertEquals(0,transport.count("POST","/api/precreate"));
        transport.owned.put("/target","["+file("30","seed.torrent","/target/seed.torrent",bytes.length,false,"00000000000000000000000000000000")+"]");
        assertEquals("DESTINATION_CONFLICT",assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","seed.torrent",bytes)).code());
        assertEquals(0,transport.count("POST","/api/precreate"));
    }
    @Test void tinyUploadUsesFixedPcsHostAndNeverOfflineDownloadOrOverwrite() throws Exception {
        byte[] bytes=("测试资源\n仅磁力与种子，不含视频。\nmagnet:?xt=urn:btih:"+"a".repeat(40)+"\n").getBytes(StandardCharsets.UTF_8);
        transport.uploadBytes=bytes; transport.uploadName="magnet.txt";
        assertEquals("30",client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals(1,transport.count("POST","/rest/2.0/pcs/superfile2"));
        assertTrue(transport.requests.stream().allMatch(r -> Set.of("pan.baidu.com","pcs.baidu.com").contains(r.uri().getHost())));
        assertTrue(transport.requests.stream().noneMatch(r -> r.uri().toString().contains("cloud_dl")));
        assertEquals("2",query(transport.createBody).get("rtype"));
        var pre=transport.requests.stream().filter(r->r.uri().getPath().equals("/api/precreate")).findFirst().orElseThrow();
        assertEquals("2",query(body(pre)).get("rtype"));
    }
    @Test void readOnlyUploadRecoveryRequiresExactContentAndNeverSubmits() throws Exception {
        byte[] bytes=magnetBytes();
        assertNull(client.p2pFindUploadedFile("/target","magnet.txt",bytes));
        String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(bytes));
        transport.owned.put("/target","["+file("30","magnet.txt","/target/magnet.txt",bytes.length,false,digest)+"]");
        assertEquals("30",client.p2pFindUploadedFile("/target","magnet.txt",bytes));
        transport.owned.put("/target","["+file("30","magnet.txt","/target/magnet.txt",bytes.length,false,"0".repeat(32))+"]");
        assertEquals("DESTINATION_CONFLICT",assertThrows(BaiduActionException.class,()->client.p2pFindUploadedFile("/target","magnet.txt",bytes)).code());
        assertTrue(transport.requests.stream().allMatch(r->r.method().equals("GET")));
    }
    @Test void webMd5AcceptsKnownEncodingAndAllSixteenMarkerValues() {
        // Fixed vectors from the independently verified Baidu web encoding, never from a production response.
        String[][] vectors = {
            {"09000000000000000000000000000000", "012345678gabcdef0123456789abcdef"},
            {"08000000000000000000000000000000", "012345678habcdef0123456789abcdef"},
            {"0b000000000000000000000000000000", "012345678iabcdef0123456789abcdef"},
            {"0a000000000000000000000000000000", "012345678jabcdef0123456789abcdef"},
            {"0d000000000000000000000000000000", "012345678kabcdef0123456789abcdef"},
            {"0c000000000000000000000000000000", "012345678labcdef0123456789abcdef"},
            {"0f000000000000000000000000000000", "012345678mabcdef0123456789abcdef"},
            {"0e000000000000000000000000000000", "012345678nabcdef0123456789abcdef"},
            {"01000000000000000000000000000000", "012345678oabcdef0123456789abcdef"},
            {"00000000000000000000000000000000", "012345678pabcdef0123456789abcdef"},
            {"03000000000000000000000000000000", "012345678qabcdef0123456789abcdef"},
            {"02000000000000000000000000000000", "012345678rabcdef0123456789abcdef"},
            {"05000000000000000000000000000000", "012345678sabcdef0123456789abcdef"},
            {"04000000000000000000000000000000", "012345678tabcdef0123456789abcdef"},
            {"07000000000000000000000000000000", "012345678uabcdef0123456789abcdef"},
            {"06000000000000000000000000000000", "012345678vabcdef0123456789abcdef"}
        };
        for (String[] vector : vectors) {
            assertEquals(vector[0], BaiduWebClient.normalizeWebMd5(vector[1]));
            assertEquals(vector[0], BaiduWebClient.normalizeWebMd5(vector[1].toUpperCase(Locale.ROOT)));
        }
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", BaiduWebClient.normalizeWebMd5("D41D8CD98F00B204E9800998ECF8427E"));
        assertNull(BaiduWebClient.normalizeWebMd5(null));
        for (String invalid : List.of("", "0".repeat(31), "0".repeat(33), "012345678wabcdef0123456789abcdef",
                "01234567g9abcdef0123456789abcdef", "012345678gabcdef0123456789abcdez",
                " 012345678gabcdef0123456789abcdef", "012345678gabcdef0123456789abcdef ", "012345678Kabcdef0123456789abcdef")) {
            assertNull(BaiduWebClient.normalizeWebMd5(invalid));
        }
    }
    @Test void encodedMd5CompletesUploadAndSubsequentRecoveryAndReuseNeverPost() {
        byte[] bytes = magnetBytes();
        transport.uploadBytes = bytes; transport.uploadName = "magnet.txt";
        transport.ownedUploadMd5 = "0f16aef0dp887b74dd26c61ef87f995e";
        assertEquals("30", client.p2pUpload("/target", "magnet.txt", bytes));
        assertEquals(1, transport.count("POST", "/api/precreate"));
        assertEquals(1, transport.count("POST", "/rest/2.0/pcs/superfile2"));
        assertEquals(1, transport.count("POST", "/api/create"));
        transport.requests.clear();
        assertEquals("30", client.p2pFindUploadedFile("/target", "magnet.txt", bytes));
        assertEquals("30", client.p2pUpload("/target", "magnet.txt", bytes));
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void readOnlyRecoveryAcceptsPlainAndEncodedDigestButRejectsUnknownOrWrongContent() {
        byte[] bytes = magnetBytes();
        for (String digest : List.of("5023B69B0E35EB9771D454B1DC058379", "0f16aef0dp887b74dd26c61ef87f995e",
                "0F16AEF0DP887B74DD26C61EF87F995E")) {
            transport.owned.put("/target", "[" + file("30", "magnet.txt", "/target/magnet.txt", bytes.length, false, digest) + "]");
            assertEquals("30", client.p2pFindUploadedFile("/target", "magnet.txt", bytes));
        }
        for (String digest : Arrays.asList(null, "", "0".repeat(31), "0".repeat(33), "0".repeat(32),
                "012345678pabcdef0123456789abcdef", "0f16aef0dw887b74dd26c61ef87f995e",
                "gf16aef0dp887b74dd26c61ef87f995e", "0f16aef0dK887b74dd26c61ef87f995e")) {
            transport.owned.put("/target", "[" + file("30", "magnet.txt", "/target/magnet.txt", bytes.length, false, digest) + "]");
            assertEquals("DESTINATION_CONFLICT", assertThrows(BaiduActionException.class,
                    () -> client.p2pFindUploadedFile("/target", "magnet.txt", bytes)).code());
            assertEquals("DESTINATION_CONFLICT", assertThrows(BaiduActionException.class,
                    () -> client.p2pUpload("/target", "magnet.txt", bytes)).code());
        }
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void postCommitWrongEncodedDigestStaysUncertainWithoutRetryOrShare() {
        byte[] bytes = magnetBytes();
        transport.uploadBytes = bytes; transport.uploadName = "magnet.txt";
        transport.ownedUploadMd5 = "012345678pabcdef0123456789abcdef";
        var error = assertThrows(BaiduActionException.class, () -> client.p2pUpload("/target", "magnet.txt", bytes));
        assertEquals("UPLOAD_VERIFY_DESTINATION_CONFLICT", error.code()); assertTrue(error.uncertain());
        assertEquals(1, transport.count("POST", "/api/precreate"));
        assertEquals(1, transport.count("POST", "/rest/2.0/pcs/superfile2"));
        assertEquals(1, transport.count("POST", "/api/create"));
        transport.requests.clear();
        assertThrows(BaiduActionException.class, () -> client.p2pFindUploadedFile("/target", "magnet.txt", bytes));
        assertThrows(BaiduActionException.class, () -> client.p2pUpload("/target", "magnet.txt", bytes));
        assertTrue(transport.requests.stream().allMatch(r -> r.method().equals("GET")));
    }
    @Test void rapidUploadEncodedDigestIsVerifiedWithoutBlockOrCommit() {
        byte[] bytes = magnetBytes();
        transport.precreateResponse = "{\"errno\":0,\"return_type\":2}";
        transport.precreateOwnedContents = "[" + file("30", "magnet.txt", "/target/magnet.txt", bytes.length, false,
                "0f16aef0dp887b74dd26c61ef87f995e") + "]";
        assertEquals("30", client.p2pUpload("/target", "magnet.txt", bytes));
        assertEquals(1, transport.count("POST", "/api/precreate"));
        assertEquals(0, transport.count("POST", "/rest/2.0/pcs/superfile2"));
        assertEquals(0, transport.count("POST", "/api/create"));
        assertEquals(0, transport.count("POST", "/share/pset"));
    }
    @Test void pcsZeroErrorCodeIsSuccessAndNonzeroCodePreventsCommit() throws Exception {
        byte[] bytes=magnetBytes(); transport.uploadBytes=bytes; transport.uploadName="magnet.txt";
        String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(bytes));
        transport.uploadResponse=ok("{\"error_code\":0,\"md5\":\""+digest+"\"}");
        assertEquals("30",client.p2pUpload("/target","magnet.txt",bytes));
        transport.owned.put("/target","[]"); transport.requests.clear();
        transport.uploadResponse=ok("{\"error_code\":31024,\"error_msg\":\"fixture-session must never be persisted\"}");
        var error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_BLOCK_API_31024",error.code()); assertFalse(error.uncertain());
        assertFalse(error.getMessage().contains("fixture-session"));
        assertEquals(0,transport.count("POST","/api/create"));
    }
    @Test void uploadFailuresRetainStageAndHttpStatusWithoutRemoteText() {
        byte[] bytes=magnetBytes(); transport.uploadBytes=bytes; transport.uploadName="magnet.txt";
        transport.uploadResponse=new BaiduWebClient.WebResponse(403,Map.of("location",List.of("https://evil.example/private")),"private upstream body".getBytes(StandardCharsets.UTF_8));
        var error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_BLOCK_HTTP_403",error.code()); assertTrue(error.actionRequired()); assertTrue(error.uncertain());
        assertEquals(0,transport.count("POST","/api/create"));
        assertTrue(transport.requests.stream().allMatch(r->Set.of("pan.baidu.com","pcs.baidu.com").contains(r.uri().getHost())));
        transport.uploadResponse=ok("{broken private upstream response"); transport.requests.clear();
        error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_BLOCK_RESPONSE_INVALID",error.code()); assertTrue(error.uncertain());
        assertEquals(1,transport.count("POST","/rest/2.0/pcs/superfile2")); assertEquals(0,transport.count("POST","/api/create"));
        assertFalse(error.getMessage().contains("private"));
    }
    @Test void precreateAndCommitFailuresAreSeparatelyDiagnosable() {
        byte[] bytes=magnetBytes(); transport.uploadBytes=bytes; transport.uploadName="magnet.txt";
        transport.precreateResponse="{\"errno\":-6}";
        var error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_PRECREATE_API_NEG_6",error.code()); assertTrue(error.actionRequired()); assertFalse(error.uncertain());
        assertEquals(0,transport.count("POST","/rest/2.0/pcs/superfile2"));
        transport.precreateResponse="{\"errno\":0,\"uploadid\":\"up1\",\"block_list\":[0],\"return_type\":1}";
        transport.commitResponse="{\"errno\":12}";
        error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_COMMIT_API_12",error.code()); assertTrue(error.actionRequired()); assertFalse(error.uncertain());
        transport.commitResponse=null; transport.failurePath="/api/create";
        error=assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","magnet.txt",bytes));
        assertEquals("UPLOAD_COMMIT_NETWORK_UNAVAILABLE",error.code()); assertTrue(error.uncertain());
    }
    @Test void precreateReturnTypeFailuresRemainUncertainWithoutBlockOrCommit() {
        assertInvalidPrecreate("{\"errno\":0}", "RETURN_TYPE_MISSING");
        for (String value : List.of("null", "\"1\"", "\"2\"", "true", "1.0", "1e0", "[]", "{}"))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":" + value + "}", "RETURN_TYPE_TYPE_INVALID");
        for (String value : List.of("4294967297", "4294967298", "-4294967295", "9223372036854775808"))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":" + value + "}", "RETURN_TYPE_RANGE_INVALID");
        for (String value : List.of("0", "3", "-1", "2147483647"))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":" + value + "}", "RETURN_TYPE_VALUE_INVALID");
    }
    @Test void precreateUploadIdFailuresExposeOnlyFixedLocalCodes() {
        assertInvalidPrecreate("{\"errno\":0,\"return_type\":1}", "UPLOAD_ID_MISSING");
        for (String value : List.of("null", "1", "true", "[]", "{}"))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":1,\"uploadid\":" + value + "}", "UPLOAD_ID_TYPE_INVALID");
        for (String value : List.of("", "u".repeat(1025), " " + "u".repeat(1024) + " "))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":1,\"uploadid\":\"" + value + "\"}", "UPLOAD_ID_LENGTH_INVALID");
        for (String value : List.of(" ", " up1 ", "up1\\r\\n", "private up1", "编号", "private\\nvalue"))
            assertInvalidPrecreate("{\"errno\":0,\"return_type\":1,\"uploadid\":\"" + value + "\"}", "UPLOAD_ID_CHARACTERS_INVALID");
    }
    @Test void opaqueUploadIdsStaySingleEncodedValuesThroughBlockAndCommit() throws Exception {
        byte[] bytes = magnetBytes(); transport.uploadBytes = bytes; transport.uploadName = "magnet.txt";
        StringBuilder allPrintable = new StringBuilder();
        for (char c = 33; c <= 126; c++) allPrintable.append(c);
        for (String uploadId : List.of("fixture+/==", "fixture&extra=value?#%2F", allPrintable.toString())) {
            transport.owned.put("/target", "[]"); transport.requests.clear();
            transport.precreateResponse = mapper.writeValueAsString(Map.of("errno", 0, "return_type", 1,
                    "uploadid", uploadId, "block_list", List.of(0)));
            assertEquals("30", client.p2pUpload("/target", "magnet.txt", bytes));
            var block = transport.requests.stream().filter(r -> r.uri().getPath().equals("/rest/2.0/pcs/superfile2")).findFirst().orElseThrow();
            assertEquals("https", block.uri().getScheme()); assertEquals("pcs.baidu.com", block.uri().getHost());
            assertEquals("/rest/2.0/pcs/superfile2", block.uri().getRawPath());
            assertEquals(-1, block.uri().getPort()); assertNull(block.uri().getUserInfo()); assertNull(block.uri().getFragment());
            var blockValues = query(block.uri().getRawQuery());
            assertEquals(Set.of("method", "app_id", "type", "path", "partseq", "partoffset", "uploadid"), blockValues.keySet());
            assertEquals(uploadId, blockValues.get("uploadid")); assertEquals("/target/magnet.txt", blockValues.get("path"));
            assertEquals("upload", blockValues.get("method"));
            var commit = transport.requests.stream().filter(r -> r.uri().getPath().equals("/api/create")).findFirst().orElseThrow();
            assertEquals("https", commit.uri().getScheme()); assertEquals("pan.baidu.com", commit.uri().getHost());
            assertEquals("/api/create", commit.uri().getRawPath()); assertNull(commit.uri().getFragment());
            var commitValues = query(body(commit));
            assertEquals(Set.of("uploadid", "path", "size", "isdir", "rtype", "block_list", "target_path"), commitValues.keySet());
            assertEquals(uploadId, commitValues.get("uploadid")); assertEquals("/target/magnet.txt", commitValues.get("path"));
            String encoded = java.net.URLEncoder.encode(uploadId, StandardCharsets.UTF_8);
            assertTrue(block.uri().getRawQuery().contains("uploadid=" + encoded));
            assertTrue(body(commit).contains("uploadid=" + encoded));
            assertEquals(1, transport.count("POST", "/api/precreate"));
            assertEquals(1, transport.count("POST", "/rest/2.0/pcs/superfile2"));
            assertEquals(1, transport.count("POST", "/api/create"));
        }
    }
    @Test void opaqueUploadIdControlsWhitespaceAndNonAsciiStopBeforeBlockOrCommit() throws Exception {
        var rejected = new ArrayList<String>();
        for (char c = 0; c <= 32; c++) rejected.add("private" + c + "value");
        for (String suffix : List.of("\u007f", "\u0085", "\u00a0", "\u200b", "\ufeff", "编号")) rejected.add("private" + suffix);
        for (String uploadId : rejected) {
            assertInvalidPrecreate(mapper.writeValueAsString(Map.of("errno", 0, "return_type", 1,
                    "uploadid", uploadId, "block_list", List.of(0))), "UPLOAD_ID_CHARACTERS_INVALID");
        }
    }
    @Test void precreateBlockListFailuresRejectNoncanonicalIndexesAndOverflow() {
        String prefix = "{\"errno\":0,\"return_type\":1,\"uploadid\":\"up1\"";
        assertInvalidPrecreate(prefix + "}", "BLOCK_LIST_MISSING");
        for (String value : List.of("null", "\"[]\"", "0", "{}"))
            assertInvalidPrecreate(prefix + ",\"block_list\":" + value + "}", "BLOCK_LIST_TYPE_INVALID");
        for (String value : List.of("[0,0]", "[0,1]", "[0,0,0]"))
            assertInvalidPrecreate(prefix + ",\"block_list\":" + value + "}", "BLOCK_LIST_SIZE_INVALID");
        for (String value : List.of("null", "\"0\"", "true", "0.0", "0e0", "[]", "{}"))
            assertInvalidPrecreate(prefix + ",\"block_list\":[" + value + "]}", "BLOCK_INDEX_TYPE_INVALID");
        for (String value : List.of("4294967296", "-4294967296", "9223372036854775808"))
            assertInvalidPrecreate(prefix + ",\"block_list\":[" + value + "]}", "BLOCK_INDEX_RANGE_INVALID");
        for (String value : List.of("1", "-1", "2147483647"))
            assertInvalidPrecreate(prefix + ",\"block_list\":[" + value + "]}", "BLOCK_INDEX_VALUE_INVALID");
    }
    @Test void precreateParsingFailuresDoNotPersistPrivateResponseText() {
        assertInvalidPrecreateRaw(null, "RESPONSE_MISSING");
        assertInvalidPrecreateRaw(new BaiduWebClient.WebResponse(200, Map.of(), null), "BODY_MISSING");
        assertInvalidPrecreateRaw(new BaiduWebClient.WebResponse(200, Map.of(), new byte[4 * 1024 * 1024 + 1]), "BODY_TOO_LARGE");
        transport.precreateBodyTooLarge = true;
        assertInvalidPrecreateAttempt("BODY_TOO_LARGE");
        transport.precreateBodyTooLarge = false;
        assertInvalidPrecreate("{broken private upstream response", "JSON_INVALID");
        for (String value : List.of("", "null", "[]", "\"private-cookie\""))
            assertInvalidPrecreate(value, "ROOT_INVALID");
        assertInvalidPrecreate("{}", "ERRNO_MISSING");
        for (String field : List.of("errno", "error_code")) {
            String prefix = field.equals("errno") ? "{" : "{\"errno\":0,";
            for (String value : List.of("null", "\"0\"", "true", "0.0", "[]", "{}"))
                assertInvalidPrecreate(prefix + "\"" + field + "\":" + value + "}", field.toUpperCase(Locale.ROOT) + "_TYPE_INVALID");
            for (String value : List.of("4294967296", "-4294967296", "9223372036854775808"))
                assertInvalidPrecreate(prefix + "\"" + field + "\":" + value + "}", field.toUpperCase(Locale.ROOT) + "_RANGE_INVALID");
        }
    }
    @Test void validTypeOneCanReuseKnownBlocksWithoutSendingTheBlockAgain() {
        byte[] bytes = magnetBytes(); transport.uploadBytes = bytes; transport.uploadName = "magnet.txt";
        for (String uploadId : List.of("u", "up-1_2", "u".repeat(200), "u".repeat(201), "u".repeat(1024))) {
            transport.owned.put("/target", "[]"); transport.requests.clear();
            transport.precreateResponse = "{\"errno\":0,\"return_type\":1,\"uploadid\":\"" + uploadId + "\",\"block_list\":[]}";
            assertEquals("30", client.p2pUpload("/target", "magnet.txt", bytes));
            assertEquals(1, transport.count("POST", "/api/precreate"));
            assertEquals(0, transport.count("POST", "/rest/2.0/pcs/superfile2"));
            assertEquals(1, transport.count("POST", "/api/create"));
            assertEquals(uploadId, query(transport.createBody).get("uploadid"));
        }
    }
    private void assertInvalidPrecreate(String response, String detail) {
        transport.precreateResponse = response; transport.precreateRawResponse = null; transport.nullPrecreateResponse = false;
        assertInvalidPrecreateAttempt(detail);
    }
    private void assertInvalidPrecreateRaw(BaiduWebClient.WebResponse response, String detail) {
        transport.precreateRawResponse = response; transport.nullPrecreateResponse = response == null;
        assertInvalidPrecreateAttempt(detail);
    }
    private void assertInvalidPrecreateAttempt(String detail) {
        byte[] bytes = magnetBytes(); transport.uploadBytes = bytes; transport.uploadName = "magnet.txt";
        transport.requests.clear();
        var error = assertThrows(BaiduActionException.class, () -> client.p2pUpload("/target", "magnet.txt", bytes));
        assertEquals("UPLOAD_PRECREATE_" + detail, error.code());
        assertTrue(error.uncertain()); assertFalse(error.retryable()); assertFalse(error.actionRequired());
        assertFalse(error.getMessage().contains("private")); assertFalse(error.getMessage().contains("fixture-session"));
        assertFalse(error.getMessage().contains("/target")); assertFalse(error.getMessage().contains("magnet:?"));
        assertEquals(1, transport.count("POST", "/api/precreate"));
        assertEquals(0, transport.count("POST", "/rest/2.0/pcs/superfile2"));
        assertEquals(0, transport.count("POST", "/api/create"));
    }
    private static byte[] magnetBytes() { return ("magnet:?xt=urn:btih:"+"a".repeat(40)+"\n").getBytes(StandardCharsets.UTF_8); }
    @Test void uploadBoundsAndContentRejectBeforeAnyNetwork() {
        int before=transport.requests.size();
        assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","bad.mp4",new byte[3]));
        assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","bad.txt","not a magnet".getBytes(StandardCharsets.UTF_8)));
        assertThrows(BaiduActionException.class,()->client.p2pUpload("/target","bad.torrent",new byte[2*1024*1024+1]));
        assertEquals(before,transport.requests.size());
    }
    @Test void malformedPersistedPlanFailsPolicyWithoutNetwork() {
        var malformed=new BaiduWebClient.TransferPlan("https://pan.baidu.com/s/1source",null,"/target","1","200",List.of("11"),List.of(new BaiduWebClient.ExpectedFile("missing/one.mkv",100,false)));
        assertFalse(BaiduWebClient.matchesFilePolicy(malformed,true,true));
        assertFalse(BaiduWebClient.matchesFilePolicy(new BaiduWebClient.TransferPlan("https://pan.baidu.com/s/1source",null,"/target","1","200",List.of("11"),List.of(new BaiduWebClient.ExpectedFile("giant.torrent",3*1024*1024,false))),true,true));
    }
    @Test void passwordVerificationIsTransientAndDoesNotEnterVaultOrPlan() throws Exception {
        transport.needsCode=true;
        var p=client.planTransfer("https://pan.baidu.com/s/1source", "abcd", "/target");
        assertEquals(1,transport.count("POST","/share/verify"));
        assertEquals(0,transport.count("POST","/share/transfer"));
        assertFalse(mapper.writeValueAsString(p).contains("fixture-secret"));
        assertFalse(vault.read().cookies().stream().anyMatch(cookie->cookie.name().equals("BDCLND")));
    }
    @Test void ownRecordLookupVerifiesOwnerDirectoryAndShareAccessibility() {
        transport.owner="100";
        transport.records="{\"errno\":0,\"list\":[{\"shareId\":1,\"fsIds\":[20],\"typicalPath\":\"/target\",\"status\":0,\"expiredTime\":0,\"uk\":100,\"shortlink\":\"https://pan.baidu.com/s/1owned\"}]}";
        assertEquals("https://pan.baidu.com/s/1owned?pwd=abcd",client.findOwnShare("/target"));
        assertEquals(0,transport.count("POST","/share/pset"));
        transport.owner="200"; assertNull(client.findOwnShare("/target"));
    }
    @Test void ownRecordShortCodeMustMatchItsCanonicalLinkWithOrWithoutPrefix() {
        transport.owner = "100";
        transport.records = ownRecord("https://pan.baidu.com/s/1owned");
        transport.shared.put("root", "[{\"fs_id\":20,\"server_filename\":\"target\",\"path\":\"/target\",\"size\":\"0\",\"isdir\":\"1\"}]");
        for (String shorturl : List.of("owned", "1owned")) {
            transport.ownShareDetails = "{\"errno\":0,\"shorturl\":\"" + shorturl + "\",\"pwd\":\"abcd\"}";
            assertEquals("https://pan.baidu.com/s/1owned?pwd=abcd", client.findOwnShare("/target"));
        }
        assertEquals(0, transport.count("POST", "/share/pset"));
        assertTrue(transport.requests.stream().allMatch(r -> r.uri().getHost().equals("pan.baidu.com")));
        assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizedShareUrl("owned", "abcd"));
        assertThrows(IllegalArgumentException.class, () -> BaiduWebClient.normalizedShareUrl("1owned", "abcd"));
    }
    @Test void ownRecordDetailMismatchOrUnsafeUrlNeverGetsDereferencedOrCreatesShare() {
        transport.owner = "100";
        transport.records = ownRecord("https://pan.baidu.com/s/1owned");
        for (String shorturl : List.of("other", "1other", "Owned", "https://pan.baidu.com/s/1other",
                "https://evil.example/s/1owned", "owned?pwd=abcd", " owned ")) {
            transport.ownShareDetails = "{\"errno\":0,\"shorturl\":\"" + shorturl + "\",\"pwd\":\"abcd\"}";
            assertEquals("SHARE_RECORD_INVALID", assertThrows(BaiduActionException.class,
                    () -> client.findOwnShare("/target")).code());
        }
        assertEquals(0, transport.count("GET", "/s/1owned"));
        assertEquals(0, transport.count("POST", "/share/pset"));
        assertTrue(transport.requests.stream().allMatch(r -> r.uri().getHost().equals("pan.baidu.com")));
    }
    @Test void ownRecordRawShortCodeRequiresFullRecordUrlWhileFullDetailUrlRemainsSupported() {
        transport.owner = "100";
        transport.records = ownRecord(null);
        transport.ownShareDetails = "{\"errno\":0,\"shorturl\":\"owned\",\"pwd\":\"abcd\"}";
        assertEquals("SHARE_RECORD_INVALID", assertThrows(BaiduActionException.class,
                () -> client.findOwnShare("/target")).code());
        transport.ownShareDetails = "{\"errno\":0,\"shorturl\":\"https://pan.baidu.com/s/1owned\",\"pwd\":\"abcd\"}";
        assertEquals("https://pan.baidu.com/s/1owned?pwd=abcd", client.findOwnShare("/target"));
        transport.records = ownRecord("1owned");
        assertEquals("SHARE_RECORD_INVALID", assertThrows(BaiduActionException.class,
                () -> client.findOwnShare("/target")).code());
        assertEquals(0, transport.count("POST", "/share/pset"));
    }
    private static String ownRecord(String url) {
        return "{\"errno\":0,\"list\":[{\"shareId\":1,\"fsIds\":[20],\"typicalPath\":\"/target\",\"status\":0,\"expiredTime\":0,\"uk\":100"
                + (url == null ? "" : ",\"shortlink\":\"" + url + "\"") + "}]}";
    }
    @Test void expiredOwnRecordIsSkippedWithoutDereferencingItsUrl() {
        transport.records="{\"errno\":0,\"list\":[{\"shareId\":1,\"fsIds\":[20],\"typicalPath\":\"/target\",\"status\":0,\"expiredTime\":1,\"shortlink\":\"https://evil.example/x\"}]}";
        assertNull(client.findOwnShare("/target"));assertEquals(0,transport.count("GET","/share/surlinfoinrecord"));
    }
    @Test void metadataShareGuardRejectsVideoUnknownOversizeAndEmptyFolders() {
        for (String contents : List.of("[]", "["+file("40","Movie.mkv","/target/Movie.mkv",100,false,null)+"]", "["+file("40","secret.bin","/target/secret.bin",1,false,null)+"]", "["+file("40","large.txt","/target/large.txt",16385,false,null)+"]", "["+file("40","Empty","/target/Empty",0,true,null)+"]")) {
            transport.owned.put("/target",contents);
            var error=assertThrows(BaiduActionException.class,()->client.verifyMetadataOnlyFolder("/target"));assertEquals("METADATA_FOLDER_INVALID",error.code());
        }
        assertTrue(transport.requests.stream().allMatch(r->r.method().equals("GET")));
    }
    @Test void metadataShareGuardAllowsOnlyBoundedMetadataAcrossCompleteTree() {
        transport.owned.put("/target", "["+file("40","Old","/target/Old",0,true,null)+","+file("41","current.txt","/target/current.txt",100,false,null)+"]");
        transport.owned.put("/target/Old", "["+file("42","seed.torrent","/target/Old/seed.torrent",2*1024*1024,false,null)+"]");
        assertDoesNotThrow(()->client.verifyMetadataOnlyFolder("/target"));
        transport.owned.put("/target/Old", "["+file("42","hidden.mp4","/target/Old/hidden.mp4",1,false,null)+"]");
        assertThrows(BaiduActionException.class,()->client.verifyMetadataOnlyFolder("/target"));
        assertTrue(transport.requests.stream().allMatch(r->r.method().equals("GET")));
    }
    private static BaiduWebClient.TransferPlan plan() { return new BaiduWebClient.TransferPlan("https://pan.baidu.com/s/1source",null,"/target","1","200",List.of("11"),List.of(new BaiduWebClient.ExpectedFile("Movie.mkv",100,false))); }
    private static String file(String id,String name,String path,long size,boolean dir,String md5) {
        return "{\"fs_id\":"+id+",\"server_filename\":\""+name+"\",\"path\":\""+path+"\",\"size\":"+size+",\"isdir\":"+(dir?1:0)+(md5==null?"":",\"md5\":\""+md5+"\"")+"}";
    }
    private static Map<String,String> query(String raw) { var values=new LinkedHashMap<String,String>(); if(raw!=null) for(String pair:raw.split("&")){var p=pair.split("=",2);values.put(URLDecoder.decode(p[0],StandardCharsets.UTF_8),p.length>1?URLDecoder.decode(p[1],StandardCharsets.UTF_8):"");} return values; }
    private static String body(HttpRequest request) {
        var result=new java.io.ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription s){s.request(Long.MAX_VALUE);}
            public void onNext(java.nio.ByteBuffer b){byte[] v=new byte[b.remaining()];b.get(v);result.writeBytes(v);}
            public void onError(Throwable t){throw new AssertionError(t);}
            public void onComplete(){}
        }); return result.toString(StandardCharsets.UTF_8);
    }
    private static BaiduWebClient.WebResponse ok(String value){return new BaiduWebClient.WebResponse(200,Map.of(),value.getBytes(StandardCharsets.UTF_8));}
    private static final class Fake implements BaiduWebClient.Transport {
        final List<HttpRequest> requests=new ArrayList<>();
        final Map<String,BaiduWebClient.WebResponse> overrides = new HashMap<>();
        final Map<String,String> shared=new HashMap<>(),owned=new HashMap<>();
        String failurePath,redirect,owner="200",records="{\"errno\":0,\"list\":[]}",transfer="{\"errno\":0,\"taskid\":\"task1\"}",createBody;
        boolean failAfterShare,shareCreated,needsCode,verified;
        byte[] uploadBytes; String uploadName, ownedUploadMd5, precreateOwnedContents, ownShareDetails;
        String precreateResponse="{\"errno\":0,\"uploadid\":\"up1\",\"block_list\":[0],\"return_type\":1}",commitResponse;
        BaiduWebClient.WebResponse uploadResponse, precreateRawResponse;
        boolean nullPrecreateResponse, precreateBodyTooLarge;
        long count(String method,String path){return requests.stream().filter(r->r.method().equals(method)&&r.uri().getPath().equals(path)).count();}
        public BaiduWebClient.WebResponse exchange(HttpRequest request) throws IOException {
            requests.add(request); String path=request.uri().getPath(); var q=query(request.uri().getRawQuery());
            if(path.equals(failurePath)||failAfterShare&&shareCreated&&path.equals("/api/user/getinfo"))throw new IOException("fixture failure with secret must stay private");
            if (overrides.containsKey(path)) return overrides.get(path);
            return switch(path) {
                case "/api/user/getinfo" -> ok("{\"errno\":0,\"records\":[{\"uk\":100,\"uname\":\"fixture\"}]}");
                case "/api/gettemplatevariable" -> ok("{\"errno\":0,\"result\":{\"bdstoken\":\"fixture-token\"}}");
                case "/s/1source", "/s/1owned" -> redirect==null?needsCode&&!verified?ok("password page"):ok("{\"shareid\":1,\"share_uk\":"+owner+"}"):new BaiduWebClient.WebResponse(302,Map.of("location",List.of(redirect)),new byte[0]);
                case "/share/list" -> ok("{\"errno\":0,\"list\":"+shared.getOrDefault(q.getOrDefault("dir","root"),"[]")+"}");
                case "/api/list" -> ok("{\"errno\":0,\"list\":"+owned.getOrDefault(q.get("dir"),"[]")+"}");
                case "/share/transfer" -> ok(transfer);
                case "/share/record" -> ok(records);
                case "/share/pset" -> {shareCreated=true;yield ok("{\"errno\":0,\"link\":\"https://pan.baidu.com/s/1owned\"}");}
                case "/share/verify" -> {verified=true;yield ok("{\"errno\":0,\"randsk\":\"fixture-secret\"}");}
                case "/share/surlinfoinrecord" -> ownShareDetails==null?ok("{\"errno\":0,\"shorturl\":\"https://pan.baidu.com/s/1owned\",\"pwd\":\"abcd\"}"):ok(ownShareDetails);
                case "/api/precreate" -> {if(precreateBodyTooLarge)throw new BaiduWebClient.ResponseBodyTooLargeException();if(precreateOwnedContents!=null)owned.put("/target",precreateOwnedContents);yield nullPrecreateResponse ? null : precreateRawResponse == null ? ok(precreateResponse) : precreateRawResponse;}
                case "/rest/2.0/pcs/superfile2" -> {if(uploadResponse!=null)yield uploadResponse;try{yield ok("{\"md5\":\""+java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(uploadBytes))+"\"}");}catch(Exception e){throw new AssertionError(e);}}
                case "/api/create" -> {createBody=body(request);if(commitResponse!=null)yield ok(commitResponse);try{owned.put("/target","["+file("30",uploadName,"/target/"+uploadName,uploadBytes.length,false,ownedUploadMd5==null?java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(uploadBytes)):ownedUploadMd5)+"]");}catch(Exception e){throw new AssertionError(e);}yield ok("{\"errno\":0}");}
                default -> throw new AssertionError("Unexpected fixture endpoint "+path);
            };
        }
    }
}
