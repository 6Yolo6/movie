package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IResourceHubTaskService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class GuangyaTemporaryTaskStoreTest {
    final ObjectMapper json=new ObjectMapper();
    final Clock clock=Clock.fixed(Instant.parse("2026-12-19T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
    IResourceHubTaskService tasks;JdbcTemplate jdbc;TransactionTemplate transactions;GuangyaTemporaryTaskStore store;
    ResourceDiscoveryResult source;List<ResourceHubTask> inserted;
    @BeforeEach void setup(){
        tasks=mock(IResourceHubTaskService.class);jdbc=mock(JdbcTemplate.class);transactions=mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(i->((TransactionCallback<?>)i.getArgument(0)).doInTransaction(mock(TransactionStatus.class)));
        when(jdbc.queryForList(anyString(),eq(String.class),eq("movie-test"))).thenReturn(List.of("movie-test"));
        inserted=new ArrayList<>();when(tasks.save(any())).thenAnswer(i->{ResourceHubTask t=i.getArgument(0);t.setId(100L+inserted.size());inserted.add(t);return true;});
        when(tasks.update(any(Wrapper.class))).thenReturn(true);when(tasks.getById(anyLong())).thenAnswer(i->inserted.stream().filter(t->t.getId().equals(i.getArgument(0))).findFirst().orElse(null));
        store=new GuangyaTemporaryTaskStore(tasks,jdbc,transactions,json,clock);
        source=new ResourceDiscoveryResult();source.setId(1L);source.setMovieId("movie-test");source.setProvider("GUANGYA");
    }
    ResourceHubTask allocate(String user){return store.findOrCreate(source,user,"https://www.guangyapan.com/s/source",null,"source","","Film 4K");}
    @Test void movieLockAndCompleteScopeArePersistedBeforeReturning(){
        var task=allocate("qq:user");var state=store.read(task);assertEquals("PENDING",task.getStatus());assertEquals(1,state.getRevision());
        assertEquals("GUANGYA_QQ_TRANSFER",task.getTaskType());assertEquals("movie-test",state.getMovieId());
        assertEquals("GYing-QQ-Guangya-100-"+state.getScopeKey(),state.getDirectoryName());assertNotNull(state.getRequestHash());
        verify(jdbc).queryForList(contains("FOR UPDATE"),eq(String.class),eq("movie-test"));
        assertFalse(task.getPayload().contains("access_token"));assertFalse(task.getPayload().contains("refresh_token"));
    }
    @Test void repeatAndRestartReuseUncleanedScope(){
        var first=allocate("qq:user");when(tasks.getOne(any(QueryWrapper.class),eq(false))).thenReturn(first);
        assertSame(first,allocate("qq:user"));assertEquals(1,inserted.size());
        var query=ArgumentCaptor.forClass(QueryWrapper.class);verify(tasks,times(2)).getOne(query.capture(),eq(false));
        assertTrue(query.getValue().getSqlSegment().contains("requestHash"));assertTrue(query.getValue().getSqlSegment().contains("FOR UPDATE"));
    }
    @Test void confirmedCleanedScopeAllowsNewTaskButUnknownDoesNot()throws Exception{
        var first=allocate("qq:user");var state=store.read(first);state.setPhase("TRANSFER_SUBMITTING");state.setTransferIntent(true);first.setPayload(json.writeValueAsString(state));
        when(tasks.getOne(any(QueryWrapper.class),eq(false))).thenReturn(first);assertSame(first,allocate("qq:user"));
        state.setPhase("CLEANED");first.setStatus("SUCCEEDED");first.setPayload(json.writeValueAsString(state));var next=allocate("qq:user");
        assertNotEquals(first.getId(),next.getId());assertNotEquals(state.getScopeKey(),store.read(next).getScopeKey());
    }
    @Test void saveFailureAndMissingMoviePreventAllocation(){
        doReturn(false).when(tasks).save(any());assertThrows(IllegalStateException.class,()->allocate("qq:user"));verify(tasks,never()).update(any(Wrapper.class));
        when(jdbc.queryForList(anyString(),eq(String.class),eq("movie-test"))).thenReturn(List.of());assertThrows(IllegalStateException.class,()->allocate("qq:user"));
    }
    @Test void liveLeaseAndLostCasDoNotRunSecondOwner()throws Exception{
        var task=allocate("qq:user");var state=store.read(task);state.setLeaseOwner("other");state.setLeaseUntil(clock.millis()+1000);task.setPayload(json.writeValueAsString(state));assertNull(store.claim(task.getId()));
        state.setLeaseOwner(null);state.setLeaseUntil(0);task.setPayload(json.writeValueAsString(state));when(tasks.update(any(Wrapper.class))).thenReturn(false);assertNull(store.claim(task.getId()));
    }
    @Test void progressUsesRevisionScopeStatusAndTaskTypeCas(){
        var task=allocate("qq:user");var claim=store.claim(task.getId());assertNotNull(claim);claim.state().setPhase("SHARED");store.save(claim);
        assertEquals("RUNNING",task.getStatus());var update=ArgumentCaptor.forClass(Wrapper.class);verify(tasks,atLeast(3)).update(update.capture());String sql=update.getValue().getSqlSegment();
        assertTrue(sql.contains("revision"));assertTrue(sql.contains("scopeKey"));assertTrue(sql.contains("task_type"));assertTrue(sql.contains("status"));
        claim.state().setPhase("CLEANED");store.save(claim);assertEquals("SUCCEEDED",task.getStatus());assertNotNull(task.getFinishedAt());
    }
    @Test void releaseRetainsSubmittingEvidenceAndFixedDeadline(){
        var task=allocate("qq:user");var claim=store.claim(task.getId());claim.state().setPhase("TRASH_SUBMITTING");claim.state().setTrashIntent(true);claim.state().setDeleteAfter(100);
        store.save(claim);store.release(claim);var state=store.read(task);assertEquals("RUNNING",task.getStatus());assertTrue(state.isTrashIntent());assertEquals(100,state.getDeleteAfter());assertNull(state.getLeaseOwner());
    }
    @Test void sharedDeadlineControlsSchedulingAndProgressIsRequeuedAwayFromTheHead(){
        var task=allocate("qq:user");var claim=store.claim(task.getId());claim.state().setPhase("SHARED");claim.state().setShareConfirmedAt(clock.millis());claim.state().setDeleteAfter(clock.millis()+60_000);store.save(claim);
        assertEquals(java.time.LocalDateTime.ofInstant(clock.instant().plusSeconds(60),clock.getZone()),task.getScheduledAt());assertEquals(clock.millis()+120_000,claim.state().getLeaseUntil());
        claim.state().setPhase("TRANSFER_SUBMITTING");store.save(claim);assertEquals(java.time.LocalDateTime.ofInstant(clock.instant().plusSeconds(10),clock.getZone()),task.getScheduledAt());
    }
    @Test void pastCleanupDeadlineIsNeverExtendedButTheFailedHeadIsRequeued(){
        var task=allocate("qq:user");var claim=store.claim(task.getId());long past=clock.millis()-10_000;claim.state().setPhase("SHARED");claim.state().setShareConfirmedAt(past-60_000);claim.state().setDeleteAfter(past);store.save(claim);
        assertEquals(past,store.read(task).getDeleteAfter());assertEquals(java.time.LocalDateTime.ofInstant(clock.instant().plusSeconds(10),clock.getZone()),task.getScheduledAt());
        claim.state().setPhase("ORPHAN");claim.state().setOrphanDeleteAfter(past);store.save(claim);assertEquals(past,store.read(task).getOrphanDeleteAfter());assertEquals(java.time.LocalDateTime.ofInstant(clock.instant().plusSeconds(10),clock.getZone()),task.getScheduledAt());
    }
    @Test void onlyKnownNeverSentBudgetFailureCanAllocateANewScopeBeforeCleanup()throws Exception{
        var first=allocate("qq:user");var state=store.read(first);state.setPhase("BUDGET_REJECTED");first.setStatus("FAILED");first.setPayload(json.writeValueAsString(state));when(tasks.getOne(any(QueryWrapper.class),eq(false))).thenReturn(first);
        assertNotEquals(first.getId(),allocate("qq:user").getId());state.setDirectoryIntent(true);first.setPayload(json.writeValueAsString(state));assertSame(first,allocate("qq:user"));
    }
    @Test void runnableWorkerIsBoundedAndNeverClaimsOtherTypes(){
        store.runnable();var query=ArgumentCaptor.forClass(QueryWrapper.class);verify(tasks).list(query.capture());assertTrue(query.getValue().getSqlSegment().contains("task_type"));assertTrue(query.getValue().getSqlSegment().contains("LIMIT 10"));assertTrue(query.getValue().getSqlSegment().contains("leaseUntil"));assertTrue(query.getValue().getSqlSegment().contains("deleteAfter"));assertTrue(query.getValue().getSqlSegment().contains("CASE WHEN"));
        var other=new ResourceHubTask();other.setId(5L);other.setTaskType("METADATA_SYNC");other.setStatus("PENDING");when(tasks.getById(5L)).thenReturn(other);assertNull(store.claim(5L));
    }
}
