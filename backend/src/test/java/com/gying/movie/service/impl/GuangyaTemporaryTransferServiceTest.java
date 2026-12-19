package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.GuangyaSessionVault;
import com.gying.movie.client.GuangyaWebClient;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GuangyaTemporaryTransferServiceTest {
    static final String CREATE="/userres/v1/file/create_dir",TRANSFER="/userres/v1/restore_share",SHARE="/userres/v1/share_file",CANCEL="/userres/v1/delete_share",TRASH="/userres/v1/file/delete_file";
    final ObjectMapper json=new ObjectMapper();
    final MutableClock clock=new MutableClock();
    GuangyaProperties properties;GuangyaWebClient client;GuangyaTemporaryTaskStore store;IResourceDiscoveryResultService discoveries;IMovieMetadataService movies;
    GuangyaTemporaryTransferService service;GuangyaTemporaryTaskState state;ResourceHubTask task;ResourceDiscoveryResult source;
    boolean created,transferred,shared,cancelled,trashed,unknownCreate,unknownTransfer,unknownShare,unknownCancel,unknownTrash,transferMaterialized=true,extraFile;
    final List<String> events=new ArrayList<>();
    static final class MutableClock extends Clock {
        long now=Instant.parse("2026-12-19T04:00:00Z").toEpochMilli();
        @Override public ZoneId getZone(){return ZoneId.of("Asia/Shanghai");}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return Instant.ofEpochMilli(now);}
    }
    JsonNode file(String id,String name,long size){return json.createObjectNode().put("fileId",id).put("parentId","temp").put("fileName",name).put("resType",1).put("dirType",1).put("fileSize",size);}
    JsonNode directory(int dirType){return json.createObjectNode().put("fileId","temp").put("parentId","").put("fileName",state.getDirectoryName()).put("resType",2).put("dirType",dirType);}
    List<JsonNode> files(){var result=new ArrayList<JsonNode>();result.add(file("owned-video","Film.mkv",20_765_217_539L));result.add(file("owned-sub","Film.sup",58_928_453));if(extraFile)result.add(file("stranger","Other.mkv",100));return result;}
    JsonNode ownShare(){return json.createObjectNode().put("id","record1").put("shareId","publicShare1").put("shareUrl","https://www.guangyapan.com/s/publicShare1").put("code","abcd").put("title",state.getShareTitle());}
    GuangyaWebClient.ActionException action(String path,boolean unknown,int code){
        var real=new GuangyaWebClient(properties,mock(GuangyaSessionVault.class),json,request->{throw new java.io.IOException("offline only");});
        try{real.parseBusiness(path,200,unknown?json.createArrayNode():json.createObjectNode().put("code",code));}
        catch(GuangyaWebClient.ActionException failure){return failure;}throw new AssertionError("Expected native failure");
    }
    @BeforeEach void setup(){
        properties=new GuangyaProperties();properties.setEnabled(true);properties.setPollIntervalMs(1);client=mock(GuangyaWebClient.class);store=mock(GuangyaTemporaryTaskStore.class);
        discoveries=mock(IResourceDiscoveryResultService.class);movies=mock(IMovieMetadataService.class);
        state=new GuangyaTemporaryTaskState();state.setMovieId("movie-test");state.setSourceDiscoveryId(1L);state.setScopeKey(UUID.randomUUID().toString());
        state.setSourceUrl("https://www.guangyapan.com/s/source1");state.setSourceUrlHash(ResourceHubHashUtils.sha256(state.getSourceUrl()+"\n"));state.setSourceShareId("source1");
        state.setRequestHash("mock-request");state.setParentId("");state.setResourceName("Film");state.setDirectoryName("GYing-QQ-Guangya-100-"+state.getScopeKey());state.setShareTitle("Film ["+state.getScopeKey()+"]");
        state.setLeaseOwner("owner");state.setLeaseUntil(clock.now+600_000);
        task=new ResourceHubTask();task.setId(100L);task.setTaskType(GuangyaTemporaryTaskStore.TYPE);task.setMovieId("movie-test");task.setStatus("RUNNING");
        source=new ResourceDiscoveryResult();source.setId(1L);source.setMovieId("movie-test");source.setProvider("GUANGYA");source.setTitle("Film");source.setStatus("DISCOVERED");source.setOriginalUrl(state.getSourceUrl());
        MovieMetadata movie=new MovieMetadata();movie.setId("movie-test");movie.setTitleCn("Film");movie.setTmdbType("movie");movie.setStatus("ACTIVE");
        when(discoveries.getById(1L)).thenReturn(source);when(movies.getById("movie-test")).thenReturn(movie);
        when(client.isReady()).thenReturn(true);when(client.accountId()).thenReturn("mock-account");when(client.deviceId()).thenReturn("mock-device");
        when(store.findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString())).thenReturn(task);
        when(store.get(100L)).thenReturn(task);when(store.read(task)).thenReturn(state);
        when(store.claim(100L)).thenAnswer(i->new GuangyaTemporaryTaskStore.Claimed(task,state,"owner"));
        doAnswer(i->{events.add("saved:"+state.getPhase());task.setStatus("CLEANED".equals(state.getPhase())?"SUCCEEDED":"RUNNING");String payload=json.writeValueAsString(state);assertFalse(payload.contains("source-access"));assertFalse(payload.contains("own-access"));task.setPayload(payload);return null;}).when(store).save(any());
        when(store.runnable()).thenReturn(List.of(task));
        when(client.listOwned(anyString(),anyBoolean())).thenAnswer(i->{String parent=i.getArgument(0);boolean trash=i.getArgument(1);if(parent.isEmpty())return trash?(trashed?List.of(directory(1)):List.of()):(created&&!trashed?List.of(directory(1)):List.of());return parent.equals("temp")&&transferred&&!trashed?files():List.of();});
        when(client.listOwnShares()).thenAnswer(i->shared&&!cancelled?List.of(ownShare()):List.of());
        when(client.anonymousCall(anyString(),any())).thenAnswer(i->{JsonNode body=i.getArgument(1);String id=body.path("shareId").asText();if(id.equals("publicShare1")&&cancelled)throw action("/userres/v1/get_share_access_token",false,201);return json.createObjectNode().put("accessToken",id.equals("source1")?"source-access":"own-access");});
        when(client.listShareChildren(anyString(),anyString())).thenAnswer(i->{String token=i.getArgument(0),parent=i.getArgument(1);if(!parent.isEmpty())return List.of();if(token.equals("source-access"))return List.of(json.createObjectNode().put("fileId","sv").put("fileName","Film.mkv").put("resType",1).put("dirType",1).put("fileSize",20_765_217_539L),json.createObjectNode().put("fileId","ss").put("fileName","Film.sup").put("resType",1).put("dirType",1).put("fileSize",58_928_453));return files();});
        when(client.call(anyString(),any())).thenAnswer(i->{String path=i.getArgument(0);JsonNode body=i.getArgument(1);events.add("called:"+path);switch(path){
            case CREATE->{assertEquals("DIRECTORY_SUBMITTING",state.getPhase());assertTrue(state.isDirectoryIntent());created=true;if(unknownCreate)throw action(path,true,0);return json.createObjectNode().put("fileId","temp");}
            case TRANSFER->{assertEquals("TRANSFER_SUBMITTING",state.getPhase());assertTrue(state.isTransferIntent());assertEquals(java.util.Set.of("sv","ss"),java.util.Set.copyOf(json.convertValue(body.path("fileIds"),List.class)));transferred=transferMaterialized;if(unknownTransfer)throw action(path,true,0);return json.createObjectNode().put("taskId","transfer-task");}
            case SHARE->{assertEquals("SHARE_SUBMITTING",state.getPhase());assertTrue(state.isShareIntent());shared=true;if(unknownShare)throw action(path,true,0);return json.createObjectNode().put("shareId","record1").put("code","abcd");}
            case "/userres/v1/get_task_status"->{return json.createObjectNode().put("status",2);}
            case CANCEL->{assertEquals("CANCEL_SUBMITTING",state.getPhase());assertTrue(state.isCancelIntent());assertEquals("record1",body.path("ids").path(0).asText());cancelled=true;if(unknownCancel)throw action(path,true,0);return json.createObjectNode().put("msg","success");}
            case TRASH->{assertEquals("TRASH_SUBMITTING",state.getPhase());assertTrue(state.isTrashIntent());assertEquals("temp",body.path("fileIds").path(0).asText());trashed=true;if(unknownTrash)throw action(path,true,0);return json.createObjectNode().put("taskId","");}
            default->throw new AssertionError("Unexpected offline operation "+path);
        }});
        service=new GuangyaTemporaryTransferService(properties,client,store,discoveries,movies,json,clock);
    }
    @Test void firstSelectionWaitsForHealthyTransferOneToTwoAndReturnsItsOwnShareOnce(){
        long started=clock.now;var polls=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(i->{if(polls.getAndIncrement()==0){clock.now+=2000;return json.createObjectNode().put("status",1);}return json.createObjectNode().put("status",2);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertEquals("https://www.guangyapan.com/s/publicShare1",result.resource().getUrl());
        assertEquals(2,polls.get());assertEquals(started+2000,state.getShareConfirmedAt());assertEquals(state.getShareConfirmedAt()+60_000,state.getDeleteAfter());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());verify(store,times(1)).findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString());
        var budgets=org.mockito.ArgumentCaptor.forClass(Long.class);verify(client,times(2)).setOperationDeadline(budgets.capture());assertEquals(List.of(started+45_000,started+45_000),budgets.getAllValues());
        long deadline=state.getDeleteAfter();assertEquals(result.expiresAt(),service.select(1L,"qq:user").expiresAt());assertEquals(deadline,state.getDeleteAfter());verify(client,times(1)).call(eq(SHARE),any());
    }
    @Test void firstSelectionWaitsForHealthyShareOneToTwoWithoutAnotherShareWrite(){
        long started=clock.now;var sharePolls=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(i->{shared=true;return json.createObjectNode().put("shareId","record1").put("code","abcd").put("taskId","share-task");}).when(client).call(eq(SHARE),any());
        doAnswer(i->{JsonNode body=i.getArgument(1);if(body.path("taskId").asText().equals("share-task")&&sharePolls.getAndIncrement()==0){clock.now+=1000;return json.createObjectNode().put("status",1);}return json.createObjectNode().put("status",2);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertEquals(2,sharePolls.get());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());assertEquals(60_000,state.getDeleteAfter()-state.getShareConfirmedAt());
        var budgets=org.mockito.ArgumentCaptor.forClass(Long.class);verify(client,times(2)).setOperationDeadline(budgets.capture());assertEquals(List.of(started+45_000,started+45_000),budgets.getAllValues());
    }
    @Test void healthyPendingTaskStopsAtFortyFiveSelectionPollsThenFallsBack(){
        doAnswer(i->json.createObjectNode().put("status",1)).when(client).call(eq("/userres/v1/get_task_status"),any());
        assertNull(service.select(1L,"qq:user").resource());assertEquals("TRANSFER_WAIT",state.getPhase());assertNull(state.getFailureCode());
        verify(client,times(45)).call(eq("/userres/v1/get_task_status"),any());verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
        verify(store,times(1)).findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString());assertEquals(0,state.getShareConfirmedAt());assertEquals(0,state.getDeleteAfter());
    }
    @Test void exhaustedOriginalSelectionBudgetDoesNotStartAnotherPoll(){
        long started=clock.now;doAnswer(i->{clock.now=started+44_999;return json.createObjectNode().put("status",1);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        assertNull(service.select(1L,"qq:user").resource());verify(client,times(1)).call(eq("/userres/v1/get_task_status"),any());verify(client,times(1)).setOperationDeadline(started+45_000);verify(store,times(1)).claim(100L);
    }
    @Test void selectionBudgetStartsBeforeTaskAllocationAndIsNotResetByItsCost(){
        long started=clock.now;doAnswer(i->{clock.now+=5000;return task;}).when(store).findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString());
        assertNotNull(service.select(1L,"qq:user").resource());verify(client).setOperationDeadline(started+45_000);
    }
    @Test void unknownAndAuthenticationFailuresDoNotEnterTheShortPollLoop(){
        unknownTransfer=true;assertNull(service.select(1L,"qq:user").resource());verify(store,times(1)).claim(100L);verify(client,times(1)).setOperationDeadline(anyLong());
        reset(store);when(store.findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString())).thenReturn(task);when(store.get(100L)).thenReturn(task);when(store.read(task)).thenReturn(state);when(store.claim(100L)).thenReturn(new GuangyaTemporaryTaskStore.Claimed(task,state,"owner"));
        state.setPhase("TRANSFER_WAIT");state.setFailureCode(null);state.setTransferTaskId("transfer-task");
        var auth=mock(GuangyaWebClient.ActionException.class);when(auth.authUnavailable()).thenReturn(true);when(auth.outcome()).thenReturn(GuangyaWebClient.Outcome.AUTH_UNAVAILABLE);when(auth.stage()).thenReturn("ACCOUNT_INFO");doThrow(auth).when(client).verifyAccount();
        assertNull(service.select(1L,"qq:user").resource());verify(store,times(1)).claim(100L);verify(client,times(1)).call(eq(TRANSFER),any());
    }
    GuangyaWebClient.ActionException taskReadFailure(GuangyaWebClient.Outcome outcome,Integer code){
        var failure=mock(GuangyaWebClient.ActionException.class);when(failure.stage()).thenReturn("GET_TASK_STATUS");when(failure.outcome()).thenReturn(outcome);when(failure.code()).thenReturn(code);
        when(failure.authUnavailable()).thenReturn(outcome==GuangyaWebClient.Outcome.AUTH_UNAVAILABLE);when(failure.unknown()).thenReturn(outcome==GuangyaWebClient.Outcome.UNKNOWN);return failure;
    }
    @Test void transientRejectedTransferTaskReadRecoversWithinOriginalBudgetWithoutReplay(){
        long started=clock.now;var reads=new java.util.concurrent.atomic.AtomicInteger();var failure=taskReadFailure(GuangyaWebClient.Outcome.REJECTED,null);
        doAnswer(i->{clock.now+=1000;if(reads.getAndIncrement()==0)throw failure;return json.createObjectNode().put("status",2);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertEquals(2,reads.get());assertNull(state.getFailureCode());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());verify(store,times(1)).findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString());
        var budgets=org.mockito.ArgumentCaptor.forClass(Long.class);verify(client,times(2)).setOperationDeadline(budgets.capture());assertEquals(List.of(started+45_000,started+45_000),budgets.getAllValues());
        long confirmed=state.getShareConfirmedAt(),expires=state.getDeleteAfter();assertEquals(confirmed+60_000,expires);clock.now+=1000;assertEquals(result.expiresAt(),service.select(1L,"qq:user").expiresAt());assertEquals(confirmed,state.getShareConfirmedAt());assertEquals(expires,state.getDeleteAfter());verify(client,times(1)).call(eq(SHARE),any());
    }
    @Test void transientRejectedShareTaskReadRecoversWithoutAnotherShareSubmission(){
        var reads=new java.util.concurrent.atomic.AtomicInteger();var failure=taskReadFailure(GuangyaWebClient.Outcome.REJECTED,null);
        doAnswer(i->{shared=true;return json.createObjectNode().put("shareId","record1").put("code","abcd").put("taskId","share-task");}).when(client).call(eq(SHARE),any());
        doAnswer(i->{JsonNode body=i.getArgument(1);if("share-task".equals(body.path("taskId").asText())&&reads.getAndIncrement()==0)throw failure;return json.createObjectNode().put("status",2);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertEquals(2,reads.get());assertNull(state.getFailureCode());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());assertEquals(state.getShareConfirmedAt()+60_000,state.getDeleteAfter());
    }
    @Test void healthyTaskCanFinishAfterSeventeenPendingReadsWithinOriginalBudget(){
        long started=clock.now;var reads=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(i->{clock.now+=1000;return json.createObjectNode().put("status",reads.incrementAndGet()<18?1:2);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertEquals(18,reads.get());assertEquals(started+18_000,state.getShareConfirmedAt());assertEquals(state.getShareConfirmedAt()+60_000,state.getDeleteAfter());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());verify(client,times(18)).setOperationDeadline(started+45_000);
    }
    @Test void continuallyRejectedTaskReadsStopAtOriginalBudgetWithoutReplayingWrites(){
        long started=clock.now;var failure=taskReadFailure(GuangyaWebClient.Outcome.REJECTED,null);
        doAnswer(i->{clock.now+=1000;throw failure;}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertNull(result.resource());assertEquals("GUANGYA_REJECTED_GET_TASK_STATUS",result.status());assertEquals(started+45_000,clock.now);assertEquals("TRANSFER_WAIT",state.getPhase());
        verify(client,times(45)).call(eq("/userres/v1/get_task_status"),any());verify(client,times(45)).setOperationDeadline(started+45_000);verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
        verify(store,times(1)).findOrCreate(eq(source),anyString(),anyString(),nullable(String.class),anyString(),anyString(),anyString());assertEquals(0,state.getShareConfirmedAt());assertEquals(0,state.getDeleteAfter());
    }
    @Test void successfulPendingReadClearsEarlierTaskReadFailureBeforeFallingBack(){
        var reads=new java.util.concurrent.atomic.AtomicInteger();var failure=taskReadFailure(GuangyaWebClient.Outcome.REJECTED,null);
        doAnswer(i->{if(reads.getAndIncrement()==0)throw failure;return json.createObjectNode().put("status",1);}).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertNull(result.resource());assertEquals("WAITING_SHARE",result.status());assertNull(state.getFailureCode());assertEquals("TRANSFER_WAIT",state.getPhase());
        verify(client,times(45)).call(eq("/userres/v1/get_task_status"),any());verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
    }
    @Test void nonzeroBusinessTaskRejectionDoesNotEnterSelectionPolling(){
        doThrow(taskReadFailure(GuangyaWebClient.Outcome.REJECTED,429)).when(client).call(eq("/userres/v1/get_task_status"),any());
        var result=service.select(1L,"qq:user");assertNull(result.resource());assertEquals("GUANGYA_REJECTED_GET_TASK_STATUS_CODE_429",result.status());
        verify(client,times(1)).call(eq("/userres/v1/get_task_status"),any());verify(store,times(1)).claim(100L);verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
    }
    @Test void authenticationTaskReadFailureDoesNotEnterSelectionPolling(){
        doThrow(taskReadFailure(GuangyaWebClient.Outcome.AUTH_UNAVAILABLE,null)).when(client).call(eq("/userres/v1/get_task_status"),any());
        assertNull(service.select(1L,"qq:user").resource());verify(client,times(1)).call(eq("/userres/v1/get_task_status"),any());verify(store,times(1)).claim(100L);verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
    }
    @Test void explicitlyFailedNativeTaskDoesNotEnterSelectionPolling(){
        doReturn(json.createObjectNode().put("status",3)).when(client).call(eq("/userres/v1/get_task_status"),any());
        assertNull(service.select(1L,"qq:user").resource());assertEquals("ORPHAN",state.getPhase());assertEquals("GUANGYA_TRANSFER_REJECTED",state.getFailureCode());verify(client,times(1)).call(eq("/userres/v1/get_task_status"),any());verify(client,never()).call(eq(SHARE),any());
    }
    @Test void taskReadRejectionWithoutPersistedTransferIntentCannotWaitOrWrite(){
        state.setPhase("TRANSFER_WAIT");state.setTransferTaskId("persisted-task");state.setTransferIntent(false);doThrow(taskReadFailure(GuangyaWebClient.Outcome.REJECTED,null)).when(client).call(eq("/userres/v1/get_task_status"),any());
        assertNull(service.select(1L,"qq:user").resource());verify(store,times(1)).claim(100L);verify(client,times(1)).call(eq("/userres/v1/get_task_status"),any());verify(client,never()).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());
    }
    @Test void savedTaskReadFailureWithoutTaskIdCannotWaitOrReplayWrites(){
        state.setPhase("TRANSFER_WAIT");state.setTransferIntent(true);state.setTransferTaskId(null);state.setFailureCode("GUANGYA_REJECTED_GET_TASK_STATUS");when(store.claim(100L)).thenReturn(null);
        assertNull(service.select(1L,"qq:user").resource());verify(store,times(1)).claim(100L);verify(client,never()).call(anyString(),any());
    }
    @Test void fullFlowMapsReturnedRecordIdAndKeepsOriginalAndPermanentLibraryUntouched(){
        var result=service.select(1L,"qq:user");assertEquals("SUCCEEDED",result.status());assertNotNull(result.resource());assertNull(result.resource().getId());
        assertEquals("https://www.guangyapan.com/s/publicShare1",result.resource().getUrl());assertEquals("record1",state.getShareResponseId());assertEquals("record1",state.getShareRecordId());assertEquals("publicShare1",state.getShareId());
        assertEquals("RUNNING",task.getStatus());assertEquals("SHARED",state.getPhase());assertEquals(60_000,state.getDeleteAfter()-state.getShareConfirmedAt());assertNull(source.getShareUrl());assertNull(source.getResourceLinkId());assertEquals("DISCOVERED",source.getStatus());
        assertTrue(events.indexOf("saved:DIRECTORY_SUBMITTING")<events.indexOf("called:"+CREATE));assertTrue(events.indexOf("saved:TRANSFER_SUBMITTING")<events.indexOf("called:"+TRANSFER));
        clock.now+=60_000;service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());assertEquals("SUCCEEDED",task.getStatus());assertTrue(cancelled&&trashed);
        verify(client,times(1)).call(eq(CREATE),any());verify(client,times(1)).call(eq(TRANSFER),any());verify(client,times(1)).call(eq(SHARE),any());verify(client,times(1)).call(eq(CANCEL),any());verify(client,times(1)).call(eq(TRASH),any());
    }
    @Test void mismatchedOwnShareUrlIdentityCannotBeReturnedOrDeleted(){
        when(client.listOwnShares()).thenAnswer(i->shared&&!cancelled?List.of(json.createObjectNode().put("id","record1").put("shareId","publicShare1").put("shareUrl","https://www.guangyapan.com/s/wrongShare").put("title",state.getShareTitle())):List.of());
        assertNull(service.select(1L,"qq:user").resource());assertNull(state.getShareConfirmedAt()==0?null:state.getShareUrl());verify(client,never()).call(eq(CANCEL),any());
    }
    @Test void repeatedPollingNeverExtendsFirstConfirmationDeadline(){
        var first=service.select(1L,"qq:user");long confirmed=state.getShareConfirmedAt(),deadline=state.getDeleteAfter();clock.now+=20_000;
        var next=service.select(1L,"qq:user");assertEquals(first.expiresAt(),next.expiresAt());assertEquals(confirmed,state.getShareConfirmedAt());assertEquals(deadline,state.getDeleteAfter());verify(client,times(1)).call(eq(SHARE),any());
    }
    @Test void unknownTransferReconcilesDestinationWithoutAnotherSubmission(){
        unknownTransfer=true;assertNull(service.select(1L,"qq:user").resource());assertEquals("TRANSFER_SUBMITTING",state.getPhase());
        assertNotNull(service.select(1L,"qq:user").resource());verify(client,times(1)).call(eq(TRANSFER),any());
    }
    @Test void unknownTransferWithoutEvidenceStaysPendingAndDoesNotShareOrTrash(){
        unknownTransfer=true;transferMaterialized=false;assertNull(service.select(1L,"qq:user").resource());assertNull(service.select(1L,"qq:user").resource());
        verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(SHARE),any());verify(client,never()).call(eq(TRASH),any());
    }
    @Test void unknownCreateIsAdoptedOnlyFromTheUniqueScopedEmptyDirectory(){
        unknownCreate=true;assertNull(service.select(1L,"qq:user").resource());assertNotNull(service.select(1L,"qq:user").resource());verify(client,times(1)).call(eq(CREATE),any());
    }
    @Test void unknownShareRecoversTheUniqueOwnRowInsteadOfCreatingAgain(){
        unknownShare=true;assertNull(service.select(1L,"qq:user").resource());assertEquals("SHARE_SUBMITTING",state.getPhase());assertNotNull(service.select(1L,"qq:user").resource());verify(client,times(1)).call(eq(SHARE),any());
    }
    @Test void persistedTrashTaskAcceptsDirTypeOneRowAndFinishesWithoutAnotherDelete(){
        assertNotNull(service.select(1L,"qq:user").resource());long deadline=state.getDeleteAfter();
        state.setTrashIntent(true);state.setTrashTaskId("saved-trash-task");state.setPhase("TRASH_SUBMITTING");trashed=true;clock.now+=60_000;
        var row=json.createObjectNode().put("fileId","temp").put("fileName",state.getDirectoryName()).put("resType",2).put("dirType",1).put("leftTime",30).put("utime",clock.now);
        doReturn(List.of(row)).when(client).listOwned("",true);
        service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());assertEquals("SUCCEEDED",task.getStatus());assertTrue(state.isTrashed());assertTrue(state.isShareCancelled());assertTrue(cancelled);
        service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());assertEquals(deadline,state.getDeleteAfter());assertEquals("saved-trash-task",state.getTrashTaskId());
        verify(client).call(eq("/userres/v1/get_task_status"),argThat(body->"saved-trash-task".equals(body.path("taskId").asText())));
        verify(client,atLeastOnce()).listOwned("",true);verify(client,never()).call(eq(TRASH),any());verify(client,times(1)).call(eq(CANCEL),any());
    }
    @Test void normalDirectoryStillPresentPreventsCleanupDespiteAMatchingTrashRow(){
        assertNotNull(service.select(1L,"qq:user").resource());long deadline=state.getDeleteAfter();
        state.setTrashIntent(true);state.setTrashTaskId("saved-trash-task");state.setPhase("TRASH_SUBMITTING");clock.now+=60_000;
        doReturn(List.of(directory(1))).when(client).listOwned("",true);
        service.cleanupDueTransfers();service.cleanupDueTransfers();assertEquals("TRASH_SUBMITTING",state.getPhase());assertEquals("RUNNING",task.getStatus());
        assertFalse(state.isTrashed());assertFalse(state.isShareCancelled());assertEquals(deadline,state.getDeleteAfter());assertEquals("saved-trash-task",state.getTrashTaskId());
        verify(client,never()).call(eq(TRASH),any());verify(client,never()).call(eq(CANCEL),any());
    }
    @Test void mismatchedTrashDirectoryIdNameOrTypeCannotConfirmCleanup(){
        assertNotNull(service.select(1L,"qq:user").resource());state.setTrashIntent(true);state.setTrashTaskId("saved-trash-task");state.setPhase("TRASH_SUBMITTING");trashed=true;clock.now+=60_000;
        var row=json.createObjectNode().put("fileId","temp").put("fileName",state.getDirectoryName()).put("resType",2).put("dirType",1);
        for(var other:List.of(row.deepCopy().put("fileId","other"),row.deepCopy().put("fileName","other"),row.deepCopy().put("resType",1))){
            doReturn(List.of(other)).when(client).listOwned("",true);service.cleanupDueTransfers();
            assertEquals("TRASH_SUBMITTING",state.getPhase());assertFalse(state.isTrashed());assertFalse(state.isShareCancelled());
        }
        verify(client,never()).call(eq(TRASH),any());verify(client,never()).call(eq(CANCEL),any());
    }
    @Test void unknownCancelAndTrashResumeWithQueriesOnly(){
        assertNotNull(service.select(1L,"qq:user").resource());unknownCancel=true;unknownTrash=true;clock.now+=60_000;
        service.cleanupDueTransfers();assertEquals("TRASH_SUBMITTING",state.getPhase());service.cleanupDueTransfers();assertEquals("CANCEL_SUBMITTING",state.getPhase());service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());
        verify(client,times(1)).call(eq(CANCEL),any());verify(client,times(1)).call(eq(TRASH),any());
    }
    @Test void unknownCancellationThatNeverAppliedDoesNotBlockTheFirstTrash(){
        assertNotNull(service.select(1L,"qq:user").resource());state.setCancelIntent(true);state.setPhase("CANCEL_SUBMITTING");clock.now+=60_000;
        service.cleanupDueTransfers();assertTrue(trashed);assertFalse(cancelled);assertNotEquals("CLEANED",state.getPhase());
        service.cleanupDueTransfers();verify(client,times(1)).call(eq(TRASH),any());verify(client,never()).call(eq(CANCEL),any());
    }
    @Test void explicitlyRejectedCancellationStillLeavesFilesCleanedWithoutReplayingEitherWrite(){
        assertNotNull(service.select(1L,"qq:user").resource());
        doAnswer(i->{throw action(CANCEL,false,422);}).when(client).call(eq(CANCEL),any());clock.now+=60_000;
        service.cleanupDueTransfers();assertTrue(trashed);assertFalse(cancelled);service.cleanupDueTransfers();verify(client,times(1)).call(eq(TRASH),any());verify(client,times(1)).call(eq(CANCEL),any());
    }
    GuangyaWebClient.ActionException deadline(){var value=mock(GuangyaWebClient.ActionException.class);when(value.stage()).thenReturn("OPERATION_DEADLINE");when(value.outcome()).thenReturn(GuangyaWebClient.Outcome.REJECTED);return value;}
    @Test void knownUnsentCreateDeadlineDoesNotBecomeUnknownOrAllocateACloudDirectory(){
        doThrow(deadline()).when(client).call(eq(CREATE),any());assertNull(service.select(1L,"qq:user").resource());assertEquals("BUDGET_REJECTED",state.getPhase());assertFalse(state.isDirectoryIntent());assertNull(state.getDirectoryId());assertFalse(created);verify(client).clearOperationDeadline();
    }
    @Test void knownUnsentTransferDeadlineSchedulesTheAlreadyCreatedEmptyDirectoryForCleanup(){
        doThrow(deadline()).when(client).call(eq(TRANSFER),any());assertNull(service.select(1L,"qq:user").resource());assertEquals("ORPHAN",state.getPhase());assertFalse(state.isTransferIntent());assertNotNull(state.getDirectoryId());clock.now+=60_000;service.cleanupDueTransfers();assertTrue(trashed);assertEquals("CLEANED",state.getPhase());verify(client,times(1)).call(eq(TRANSFER),any());
    }
    @Test void readDeadlineDuringAnOldUnknownTransferNeverResetsItsIntent(){
        unknownTransfer=true;transferMaterialized=false;assertNull(service.select(1L,"qq:user").resource());
        doThrow(deadline()).when(client).listOwned(eq("temp"),eq(false));assertNull(service.select(1L,"qq:user").resource());assertEquals("TRANSFER_SUBMITTING",state.getPhase());assertTrue(state.isTransferIntent());verify(client,times(1)).call(eq(TRANSFER),any());verify(client,never()).call(eq(TRASH),any());
    }
    @Test void queuedSlowSourceDoesNotBlockReservedCleanupAndDuplicateScansDoNotQueueTwice(){
        assertNotNull(service.select(1L,"qq:user").resource());clock.now+=60_000;
        var slow=new ResourceHubTask();slow.setId(101L);var slowState=new GuangyaTemporaryTaskState();slowState.setPhase("NEW");when(store.read(slow)).thenReturn(slowState);when(store.runnable()).thenReturn(List.of(slow,task));
        var queue=new ArrayList<Runnable>();service=new GuangyaTemporaryTransferService(properties,client,store,discoveries,movies,json,clock,Runnable::run,queue::add);
        service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());assertEquals(1,queue.size());when(store.runnable()).thenReturn(List.of(slow));service.cleanupDueTransfers();assertEquals(1,queue.size());
    }
    @Test void stoppingAdmissionStillDrainsOldTemporaryScopes(){
        assertNotNull(service.select(1L,"qq:user").resource());properties.setEnabled(false);assertEquals("GUANGYA_NOT_READY",service.select(1L,"qq:user").status());clock.now+=60_000;service.cleanupDueTransfers();assertEquals("CLEANED",state.getPhase());
    }
    @Test void changedDestinationAndAccountRejectReplyAndDeletion(){
        assertNotNull(service.select(1L,"qq:user").resource());extraFile=true;assertNull(service.select(1L,"qq:user").resource());clock.now+=60_000;service.cleanupDueTransfers();verify(client,never()).call(eq(CANCEL),any());verify(client,never()).call(eq(TRASH),any());
        extraFile=false;when(client.accountId()).thenReturn("another-account");service.cleanupDueTransfers();verify(client,never()).call(eq(TRASH),any());
    }
    @Test void missingLeaseAndFailedIntentPersistenceCannotWrite(){
        when(store.claim(100L)).thenReturn(null);assertNull(service.select(1L,"qq:user").resource());verify(client,never()).call(anyString(),any());
        when(store.claim(100L)).thenAnswer(i->new GuangyaTemporaryTaskStore.Claimed(task,state,"owner"));
        doAnswer(i->{if(state.getPhase().equals("DIRECTORY_SUBMITTING"))throw new IllegalStateException("GUANGYA_PROGRESS_NOT_PERSISTED");return null;}).when(store).save(any());
        assertNull(service.select(1L,"qq:user").resource());verify(client,never()).call(eq(CREATE),any());
    }
    @Test void onlyDefiniteSourceInvalidityRejectsTheCandidateBeforeCloudWrites(){
        doThrow(action("/userres/v1/get_share_access_token",false,201)).when(client).anonymousCall(anyString(),any());var result=service.select(1L,"qq:user");assertEquals("SOURCE_INVALID",result.status());assertEquals("REJECTED",state.getPhase());verify(client,never()).call(anyString(),any());
    }
}
