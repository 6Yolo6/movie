package com.gying.movie.client;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class QuarkQqShareClientTest {
    private static final String OWNER = "a".repeat(64);
    private static final String COOKIE = "__uid=fixture-owner; session=fixture-owner-session";
    private static final String PRIMARY_COOKIE = "__uid=fixture-primary; session=fixture-primary-session";
    private static final String PATH = "/GYing QQ Temp/quark-73";
    private static final String FOLDER = "owner-folder";
    private static final String IMAGE = "{\"fid\":\"owner-image\",\"file_name\":\"救星小窝基地.jpg\",\"dir\":false}";
    private static final String VIDEO = "{\"fid\":\"owner-video\",\"file_name\":\"S04E01.mkv\",\"dir\":false}";
    private final RestTemplate rest = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
    private QuarkAutoSaveClient autoSave;
    private QuarkShareClient client;

    @BeforeEach void setup() {
        var properties = new ResourceHubProperties();
        properties.getQuark().setSharePollAttempts(1);
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        autoSave = mock(QuarkAutoSaveClient.class);
        when(autoSave.getAccountCookie(OWNER)).thenReturn(COOKIE);
        when(autoSave.getPrimaryCookie()).thenReturn(PRIMARY_COOKIE);
        client = new QuarkShareClient(builder, new ObjectMapper(), properties, autoSave);
    }

    private void path() {
        server.expect(requestTo(containsString("/1/clouddrive/file/info/path_list?")))
                .andExpect(method(HttpMethod.POST)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"file_path\":[\"" + PATH + "\"],\"namespace\":\"0\"}", true))
                .andRespond(withSuccess("{\"code\":0,\"data\":[{\"fid\":\"" + FOLDER
                        + "\",\"file_name\":\"fixture collection\"}]}", MediaType.APPLICATION_JSON));
    }

    private void list(String parent, String contents) {
        server.expect(requestTo(containsString("/1/clouddrive/file/sort?")))
                .andExpect(method(HttpMethod.GET)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(queryParam("pdir_fid", parent))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"list\":[" + contents + "]}}", MediaType.APPLICATION_JSON));
    }

    private void task(String id, String response) {
        server.expect(requestTo(containsString("/1/clouddrive/task?")))
                .andExpect(method(HttpMethod.GET)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(queryParam("task_id", id))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    private void verifiedOwner() {
        server.verify();
        verify(autoSave).getAccountCookie(OWNER);
        verify(autoSave, never()).getPrimaryCookie();
    }

    @Test void materialShareRequiresTheExactFileInventoryAndUsesTemporaryExpiry() {
        server.expect(requestTo(containsString("/1/clouddrive/file/info/path_list?")))
                .andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andRespond(withSuccess("{\"code\":0,\"data\":[{\"fid\":\"folder\",\"file_path\":\"" + PATH + "\"}]}", MediaType.APPLICATION_JSON));
        list("folder", "{\"fid\":\"pdf\",\"file_name\":\"Python.pdf\",\"dir\":false,\"size\":100}");
        server.expect(requestTo(containsString("/1/clouddrive/share?"))).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"fid_list\":[\"folder\"],\"expired_type\":2}"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"task_id\":\"share-task\"}}", MediaType.APPLICATION_JSON));
        var actual = client.inspectMaterials(PATH, OWNER, java.util.List.of(new MaterialFiles.Entry("Python.pdf", false, 100)));
        assertEquals("pdf", actual.fileIds().get("Python.pdf"));
        assertEquals("share-task", client.startMaterialShare(OWNER, actual, "Python"));
        server.verify();
    }

    @Test void allFolderReadsStayWithTheRecordedOwnerThroughNestedSeasons() {
        path();
        list(FOLDER, "{\"fid\":\"owner-season\",\"file_name\":\"第4季\",\"dir\":true}");
        list("owner-season", VIDEO);

        var checked = client.checkFolderContent(PATH, OWNER);

        assertEquals(FOLDER, checked.fid());
        assertTrue(checked.hasContent());
        assertEquals(1, checked.itemCount());
        verifiedOwner();
    }

    @Test void transferImageIsReadCopiedAndConfirmedUsingTheOwnerCookie() {
        list(FOLDER, "");
        list("0", IMAGE);
        server.expect(requestTo(containsString("/1/clouddrive/file/copy?")))
                .andExpect(method(HttpMethod.POST)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"action_type\":1,\"filelist\":[\"owner-image\"],\"to_pdir_fid\":\""
                        + FOLDER + "\",\"exclude_fids\":[]}", true))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"task_id\":\"owner-copy-task\"}}", MediaType.APPLICATION_JSON));
        task("owner-copy-task", "{\"code\":0,\"data\":{\"status\":2}}");
        list(FOLDER, IMAGE);

        client.ensureTransferImage(FOLDER, OWNER);

        verifiedOwner();
    }

    @Test void shareResolveCreatePollAndSubmissionAllUseTheOwnerCookie() {
        path();
        server.expect(requestTo(containsString("/1/clouddrive/share?")))
                .andExpect(method(HttpMethod.POST)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"fid_list\":[\"" + FOLDER + "\"],\"title\":\"fixture collection\"}", false))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"task_id\":\"owner-share-task\"}}", MediaType.APPLICATION_JSON));
        task("owner-share-task", "{\"code\":0,\"data\":{\"share_id\":\"owner-share\"}}");
        server.expect(requestTo(containsString("/1/clouddrive/share/password?")))
                .andExpect(method(HttpMethod.POST)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"share_id\":\"owner-share\"}", true))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"share_url\":\"https://pan.quark.cn/s/owner-fixture\"}}", MediaType.APPLICATION_JSON));

        var share = client.createShareForPath(PATH, "fixture collection", OWNER);

        assertEquals("https://pan.quark.cn/s/owner-fixture", share.getShareUrl());
        assertEquals(FOLDER, share.getFid());
        verifiedOwner();
    }

    @Test void cleanupMovesOnlyTheRecordedOwnerFolderToThatAccountsRecycleBin() {
        path();
        server.expect(requestTo(containsString("/1/clouddrive/file/delete?")))
                .andExpect(method(HttpMethod.POST)).andExpect(header(HttpHeaders.COOKIE, COOKIE))
                .andExpect(content().json("{\"action_type\":2,\"filelist\":[\"" + FOLDER + "\"],\"exclude_fids\":[]}", true))
                .andRespond(withSuccess("{\"code\":0,\"data\":{}}", MediaType.APPLICATION_JSON));

        client.trashPath(PATH, OWNER);

        verifiedOwner();
        verify(autoSave, never()).deletePath(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "malformed"})
    void cleanupWithNoUsableOwnerStopsBeforeReadingAnyAccount(String reason) {
        String owner = "missing".equals(reason) ? null : "not-an-owner-id";

        assertThrows(IllegalStateException.class, () -> client.trashPath(PATH, owner));

        verifyNoInteractions(autoSave);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "image", "share", "cleanup"})
    void anUnavailableOwnerCannotFallBackToThePrimaryForAnyQqOperation(String operation) {
        when(autoSave.getAccountCookie(OWNER)).thenThrow(new IllegalStateException("fixture owner unavailable"));

        assertThrows(IllegalStateException.class, () -> {
            switch (operation) {
                case "read" -> client.checkFolderContent(PATH, OWNER);
                case "image" -> client.ensureTransferImage(FOLDER, OWNER);
                case "share" -> client.createShareForPath(PATH, "fixture collection", OWNER);
                case "cleanup" -> client.trashPath(PATH, OWNER);
                default -> fail("Unexpected fixture operation");
            }
        });

        verifiedOwner();
    }
}
