package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.GuangyaProperties;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuangyaWebClientTest {
    @TempDir Path temporary;
    final ObjectMapper mapper = new ObjectMapper();
    GuangyaProperties properties; GuangyaSessionVault vault;
    @BeforeEach void prepare() {
        properties = new GuangyaProperties(); properties.setExpectedAccountId("mock-account");
        properties.setSessionStatePath(temporary.resolve("private/session.enc").toString());
        properties.setSessionKeyPath(temporary.resolve("private/session.key").toString());
        vault = new GuangyaSessionVault(properties, mapper);
        vault.save(session("mock-access", Instant.now().getEpochSecond() + 3600));
    }
    GuangyaSessionVault.Session session(String token, long expires) {
        return new GuangyaSessionVault.Session("mock-account", "mock-client", "mock-device", token,
                "mock-refresh", expires, Instant.now().getEpochSecond(), Map.of("x-client-id", "mock-client"));
    }
    GuangyaWebClient.WebResponse response(int status, String text) { return new GuangyaWebClient.WebResponse(status, text.getBytes(StandardCharsets.UTF_8)); }
    JsonNode json(String text) throws Exception { return mapper.readTree(text); }
    GuangyaWebClient client(GuangyaWebClient.Transport transport) { return new GuangyaWebClient(properties, vault, mapper, transport); }
    GuangyaWebClient parser() { return client(request -> { throw new AssertionError("Pure parser test must not use HTTP"); }); }
    GuangyaWebClient.WebResponse account(HttpRequest request) {
        assertEquals("account.guangyapan.com", request.uri().getHost());
        return response(200, "{\"sub\":\"mock-account\"}");
    }
    @Test void missingCodeRequiresOperationSchemaAndOfficialEmptyDirectorySentinel() throws Exception {
        var c = parser();
        assertTrue(c.parseBusiness("/userres/v1/file/get_file_list",200,json("{\"msg\":\"success\",\"data\":{}}")).path("list").isArray());
        assertEquals(1, c.parseBusiness("/userres/v1/file/get_file_list",200,json("{\"data\":{\"list\":[{\"fileId\":\"mock-file\"}]}}")).path("list").size());
        for (String text : List.of("{}", "{\"data\":{\"unexpected\":true}}", "{\"msg\":\"failure\",\"data\":{}}"))
            assertThrows(GuangyaWebClient.ActionException.class, () -> c.parseBusiness("/userres/v1/file/get_file_list",200,json(text)));
    }
    @Test void booleanCodeStateAndNestedErrorsNeverBecomeSuccess() throws Exception {
        var c=parser();
        for (String text : List.of("{\"code\":true,\"data\":{\"status\":2}}", "{\"data\":{\"status\":true}}",
                "{\"data\":{\"status\":2,\"error\":\"mock-token-should-not-be-printed\"}}", "{\"data\":{\"status\":2,\"detail\":{\"error_code\":9}}}")) {
            var e=assertThrows(GuangyaWebClient.ActionException.class, () -> c.parseBusiness("/userres/v1/get_task_status",200,json(text)));
            assertFalse(e.getMessage().contains("mock-token")); assertNull(e.getCause());
        }
    }
    @Test void explicitEmptyTaskIdIsPendingButMissingTaskIdIsUnknown() throws Exception {
        var c=parser(); assertEquals("",c.parseBusiness("/userres/v1/restore_share",200,json("{\"data\":{\"taskId\":\"\"}}")).path("taskId").asText());
        var e=assertThrows(GuangyaWebClient.ActionException.class, () -> c.parseBusiness("/userres/v1/restore_share",200,json("{\"msg\":\"success\",\"data\":{}}")));
        assertTrue(e.unknown());
    }
    @Test void explicitBusinessRejectionHasBoundedDiagnosticAndNoUpstreamText() throws Exception {
        var e=assertThrows(GuangyaWebClient.ActionException.class, () -> parser().parseBusiness("/userres/v1/restore_share",200,
                json("{\"code\":204,\"msg\":\"mock-sensitive-token-and-url\"}")));
        assertEquals(204,e.code()); assertFalse(e.unknown()); assertFalse(e.retryable()); assertNull(e.getCause());
        assertFalse(e.getMessage().contains("sensitive"));
    }
    @Test void cancelAcknowledgementMayOmitDataButIsNotAStateConfirmation() throws Exception {
        assertTrue(parser().parseBusiness("/userres/v1/delete_share",200,json("{\"msg\":\"success\"}")).isObject());
        assertThrows(GuangyaWebClient.ActionException.class,()->parser().parseBusiness("/userres/v1/delete_share",200,json("{\"msg\":\"unknown\"}")));
    }
    @Test void sourceUrlUsesExactOfficialHostAndNormalShareHashOnly() {
        assertEquals("mock-id",GuangyaWebClient.shareId("https://www.guangyapan.com/s/mock-id#/share"));
        assertEquals("https://www.guangyapan.com/s/mock-id",GuangyaWebClient.canonicalSourceUrl("https://www.guangyapan.com/s/mock-id#/share"));
        for(String url:List.of("https://www.guangyapan.com.evil.test/s/mock-id", "https://www.guangyapan.com@evil.test/s/mock-id", "http://www.guangyapan.com/s/mock-id", "https://www.guangyapan.com/s/a%2fb", "https://www.guangyapan.com/s/mock-id#unexpected"))
            assertThrows(GuangyaWebClient.ActionException.class,()->GuangyaWebClient.shareId(url));
    }
    @Test void endpointNotOnContractCannotMakeNetworkRequest() {
        var c=parser();assertThrows(GuangyaWebClient.ActionException.class,()->c.call("https://evil.test/",c.object()));
        assertThrows(GuangyaWebClient.ActionException.class,()->c.anonymousCall("/userres/v1/file/delete_file",c.object()));
    }
    @Test void shareCursorContinuesWhenHasMoreIsAbsent() throws Exception {
        AtomicInteger calls=new AtomicInteger();List<HttpRequest> requests=new ArrayList<>();
        var c=client(request->{requests.add(request);int page=calls.getAndIncrement();return response(200,page==0
                ?"{\"data\":{\"total\":2,\"cursor\":\"mock-cursor\",\"list\":[{\"fileId\":\"mock-dir\",\"resType\":2,\"dirType\":1}]}}"
                :"{\"data\":{\"total\":2,\"cursor\":\"\",\"list\":[{\"fileId\":\"mock-video\",\"resType\":1,\"dirType\":1,\"fileSize\":100}]}}");});
        var rows=c.listShareChildren("mock-share-token","");assertEquals(2,rows.size());assertEquals(2,rows.get(0).path("resType").asInt());
        assertEquals(2,calls.get());assertTrue(requests.stream().allMatch(r->r.headers().firstValue("Authorization").isEmpty()));
    }
    JsonNode requestBody(HttpRequest request) throws IOException {
        var bytes=new java.io.ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription value) { value.request(Long.MAX_VALUE); }
            public void onNext(java.nio.ByteBuffer value) { byte[] piece=new byte[value.remaining()];value.get(piece);bytes.writeBytes(piece); }
            public void onError(Throwable value) { throw new AssertionError("Dummy request body could not be read"); }
            public void onComplete() { }
        });
        return mapper.readTree(bytes.toByteArray());
    }
    @Test void numericShareCursorKeepsItsJsonTypeAcrossPages() throws Exception {
        AtomicInteger calls=new AtomicInteger();List<JsonNode> bodies=new ArrayList<>();
        var c=client(request->{bodies.add(requestBody(request));return response(200,calls.getAndIncrement()==0
                ?"{\"data\":{\"total\":2,\"cursor\":7,\"list\":[{\"fileId\":\"mock-first\"}]}}"
                :"{\"data\":{\"total\":2,\"cursor\":0,\"list\":[{\"fileId\":\"mock-second\"}]}}");});
        assertEquals(2,c.listShareChildren("mock-share-token","").size());assertEquals(2,calls.get());
        assertTrue(bodies.get(1).path("cursor").isIntegralNumber());assertEquals(7,bodies.get(1).path("cursor").asInt());
    }
    @Test void cursorRejectsNegativeBooleanAndFractionalTypes() {
        for(String cursor:List.of("-1","true","1.5")) {
            var c=client(request->response(200,"{\"data\":{\"total\":2,\"cursor\":"+cursor+",\"list\":[{\"fileId\":\"mock-first\"}]}}"));
            var error=assertThrows(GuangyaWebClient.ActionException.class,()->c.listShareChildren("mock-share-token",""));
            assertEquals("SHARE_CURSOR_SCHEMA",error.stage());
        }
    }

    @Test void cursorMissingWithUnseenTotalFailsClosed() {
        var c=client(request->response(200,"{\"data\":{\"total\":2,\"list\":[{\"fileId\":\"mock-only\"}]}}"));
        assertThrows(GuangyaWebClient.ActionException.class,()->c.listShareChildren("mock-share-token",""));
    }
    @Test void incompleteSharePageCannotBeHiddenByFalseHasMoreOrMissingCursor() {
        var ended=client(request->response(200,"{\"data\":{\"total\":2,\"hasMore\":false,\"list\":[{\"fileId\":\"mock-only\"}]}}"));
        assertThrows(GuangyaWebClient.ActionException.class,()->ended.listShareChildren("mock-share-token",""));
        var data=mapper.createObjectNode();var rows=mapper.createArrayNode();for(int i=0;i<100;i++)rows.add(mapper.createObjectNode().put("fileId","mock-file-"+i));
        data.set("list",rows);var root=mapper.createObjectNode();root.set("data",data);
        var full=client(request->response(200,root.toString()));
        assertThrows(GuangyaWebClient.ActionException.class,()->full.listShareChildren("mock-share-token",""));
    }

    @Test void repeatedCursorOrFileIdDoesNotLookLikeCompletePagination() {
        AtomicInteger calls=new AtomicInteger();
        var c=client(request->response(200,"{\"data\":{\"hasMore\":true,\"cursor\":\"mock-same\",\"list\":[{\"fileId\":\"mock-"+calls.incrementAndGet()+"\"}]}}"));
        assertThrows(GuangyaWebClient.ActionException.class,()->c.listShareChildren("mock-share-token",""));assertEquals(2,calls.get());
        var duplicate=client(request->response(200,"{\"data\":{\"hasMore\":true,\"cursor\":\"mock-next\",\"list\":[{\"fileId\":\"mock-repeat\"}]}}"));
        assertThrows(GuangyaWebClient.ActionException.class,()->duplicate.listShareChildren("mock-share-token",""));
    }
    @Test void ownShareRowsUseRecordIdDistinctFromPublicShareId() {
        var c=client(request->response(200,"{\"data\":{\"total\":1,\"list\":[{\"id\":\"mock-record\",\"shareId\":\"mock-public-share\"}]}}"));
        assertEquals("mock-record",c.listOwnShares().get(0).path("id").asText());
    }
    @Test void createdShareRecordIdIsResolvedToSeparatePublicIdAndCanonicalUrl() {
        var c=client(request->response(200,"{\"data\":{\"total\":1,\"list\":[{\"id\":\"mock-record\",\"shareId\":\"mock-public\",\"title\":\"Mock title\",\"shareUrl\":\"https://www.guangyapan.com/s/mock-public\"}]}}"));
        var row=c.canonicalCreatedShare("mock-record","Mock title");
        assertEquals("mock-record",row.path("id").asText()); assertEquals("mock-public",row.path("shareId").asText());
        assertEquals("https://www.guangyapan.com/s/mock-public",row.path("shareUrl").asText());
        assertEquals("mock-public",c.canonicalCreatedShare("mock-public","Mock title").path("shareId").asText());
        assertTrue(assertThrows(GuangyaWebClient.ActionException.class,()->c.canonicalCreatedShare("mock-record","Another title")).unknown());
    }

    @Test void writeNetworkFailureIsUnknownAndMutationIsSubmittedOnlyOnce() {
        AtomicInteger mutation=new AtomicInteger();
        var c=client(request->{if(request.uri().getHost().equals("account.guangyapan.com"))return account(request);
            mutation.incrementAndGet();throw new IOException("mock-token-and-private-url");});
        var e=assertThrows(GuangyaWebClient.ActionException.class,()->c.call("/userres/v1/restore_share",c.object()));
        assertTrue(e.unknown());assertEquals(1,mutation.get());assertNull(e.getCause());assertFalse(e.getMessage().contains("private"));
    }
    @Test void writeRedirectIsUnknownAndIsNeverFollowed() {
        AtomicInteger mutations=new AtomicInteger();
        var c=client(request->{if(request.uri().getHost().equals("account.guangyapan.com"))return account(request);mutations.incrementAndGet();
            return response(302,"{}");});
        assertTrue(assertThrows(GuangyaWebClient.ActionException.class,()->c.call("/userres/v1/file/delete_file",c.object())).unknown());
        assertEquals(1,mutations.get());
    }
    @Test void rejected401CanRefreshOnceAndRetryExactMutation() {
        AtomicInteger refresh=new AtomicInteger(),mutation=new AtomicInteger();List<HttpRequest> mutations=new ArrayList<>();
        var c=client(request->{String path=request.uri().getPath();
            if(path.equals("/v1/user/me"))return account(request);
            if(path.equals("/v1/auth/token")){refresh.incrementAndGet();return response(200,"{\"access_token\":\"mock-updated\",\"refresh_token\":\"mock-refresh-updated\",\"expires_in\":3600}");}
            mutations.add(request);return mutation.incrementAndGet()==1?response(401,"invalid-json-rejected"):response(200,"{\"data\":{\"taskId\":\"mock-task\"}}");});
        assertEquals("mock-task",c.call("/userres/v1/restore_share",c.object().put("parentId","mock-parent")).path("taskId").asText());
        assertEquals(1,refresh.get());assertEquals(2,mutation.get());assertEquals("mock-updated",vault.read().accessToken());
        assertEquals("Bearer mock-access",mutations.get(0).headers().firstValue("Authorization").orElseThrow());
        assertEquals("Bearer mock-updated",mutations.get(1).headers().firstValue("Authorization").orElseThrow());
        assertTrue(mutations.stream().allMatch(r->r.headers().firstValue("did").orElseThrow().equals("mock-device")));
    }
    @Test void wrongAccountIdentityNeverSubmitsCloudMutation() {
        AtomicInteger mutation=new AtomicInteger();var c=client(request->{if(request.uri().getPath().equals("/v1/user/me"))return response(200,"{\"sub\":\"another-account\"}");
            mutation.incrementAndGet();return response(200,"{\"data\":{\"taskId\":\"mock-task\"}}");});
        assertTrue(assertThrows(GuangyaWebClient.ActionException.class,()->c.call("/userres/v1/restore_share",c.object())).authUnavailable());assertEquals(0,mutation.get());
    }
    @Test void expiredConcurrentReadsSerializeOneEncryptedRefresh() throws Exception {
        vault.save(session("mock-expired",Instant.now().getEpochSecond()-30));
        AtomicInteger refresh=new AtomicInteger(),reads=new AtomicInteger();List<HttpRequest> requests=new CopyOnWriteArrayList<>();
        var c=client(request->{requests.add(request);if(request.uri().getPath().equals("/v1/auth/token")){
            refresh.incrementAndGet();return response(200,"{\"access_token\":\"mock-fresh\",\"expires_in\":3600}");}
            reads.incrementAndGet();return response(200,"{\"msg\":\"success\",\"data\":{}}");});
        var executor=Executors.newFixedThreadPool(6);
        try {List<java.util.concurrent.Future<JsonNode>> jobs=new ArrayList<>();for(int i=0;i<6;i++)jobs.add(executor.submit(()->c.call("/userres/v1/file/get_file_list",c.object())));
            for(var job:jobs)assertTrue(job.get().path("list").isArray());}
        finally {executor.shutdownNow();}
        assertEquals(1,refresh.get());assertEquals(6,reads.get());assertEquals("mock-fresh",vault.read().accessToken());
        assertTrue(requests.stream().filter(r->r.uri().getHost().equals("api.guangyapan.com")).allMatch(r->r.headers().firstValue("Authorization").orElseThrow().equals("Bearer mock-fresh")));
    }
    @Test void operationBudgetStopsBeforeNextPageAndClearRestoresNormalRequests() {
        var holder=new java.util.concurrent.atomic.AtomicReference<GuangyaWebClient>();AtomicInteger calls=new AtomicInteger();
        var c=client(request->{int step=calls.incrementAndGet();
            if(step==1) {assertTrue(request.timeout().orElseThrow().toMillis()<=2000);holder.get().setOperationDeadline(System.currentTimeMillis()-1);
                return response(200,"{\"data\":{\"total\":2,\"cursor\":7,\"list\":[{\"fileId\":\"mock-first\"}]}}");}
            return response(200,"{\"data\":{\"total\":1,\"list\":[{\"fileId\":\"mock-complete\"}]}}");});
        holder.set(c);c.setOperationDeadline(System.currentTimeMillis()+2000);
        var error=assertThrows(GuangyaWebClient.ActionException.class,()->c.listShareChildren("mock-share-token",""));
        assertFalse(error.unknown());assertEquals("GET_SHARE_PAGE_FILES_LIST_DEADLINE",error.stage());assertEquals(1,calls.get());
        c.clearOperationDeadline();assertEquals(1,c.listShareChildren("mock-share-token","").size());assertEquals(2,calls.get());
    }
    @Test void expiredBudgetDoesNotSubmitCloudMutation() {
        AtomicInteger mutations=new AtomicInteger();var c=client(request->{if(request.uri().getPath().equals("/v1/user/me"))return account(request);
            mutations.incrementAndGet();return response(200,"{\"data\":{\"taskId\":\"mock-task\"}}");});
        c.verifyAccount();c.setOperationDeadline(System.currentTimeMillis()-1);
        var error=assertThrows(GuangyaWebClient.ActionException.class,()->c.call("/userres/v1/restore_share",c.object()));
        assertFalse(error.unknown());assertEquals("RESTORE_SHARE_DEADLINE",error.stage());assertEquals(0,mutations.get());c.clearOperationDeadline();
    }
    @Test void oversizedBodyStreamIsCancelledBeforeRetention() {
        var body=new GuangyaWebClient.LimitedBodySubscriber(4);AtomicInteger cancelled=new AtomicInteger();
        body.onSubscribe(new java.util.concurrent.Flow.Subscription(){public void request(long amount){}public void cancel(){cancelled.incrementAndGet();}});
        body.onNext(List.of(java.nio.ByteBuffer.wrap(new byte[3])));body.onNext(List.of(java.nio.ByteBuffer.wrap(new byte[2])));
        assertEquals(1,cancelled.get());assertThrows(java.util.concurrent.CompletionException.class,()->body.getBody().toCompletableFuture().join());
    }
    @Test void completeBodyTimeoutCancelsPendingHttpResponse() throws Exception {
        var http=org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        var pending=new java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<byte[]>>();
        org.mockito.Mockito.when(http.sendAsync(org.mockito.ArgumentMatchers.any(HttpRequest.class),org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<byte[]>>any())).thenReturn(pending);
        var request=HttpRequest.newBuilder(java.net.URI.create("https://api.guangyapan.com/userres/v1/file/get_file_list"))
                .timeout(java.time.Duration.ofMillis(10)).GET().build();
        assertThrows(IOException.class,()->new GuangyaWebClient.JdkTransport(http).exchange(request));assertTrue(pending.isCancelled());
    }

    @Test void pausingNewAdmissionKeepsValidatedClientAvailableForCleanup() {
        properties.setEnabled(false);assertTrue(client(request->response(200,"{}")).isReady());assertTrue(properties.isCleanupEnabled());
    }
}
