package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.GuangyaTemporaryFilePlan.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.client.GuangyaWebClient;
import com.gying.movie.config.GuangyaProperties;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import com.gying.movie.utils.GuangyaShareLinks;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.gying.movie.utils.ResourceNamingUtils;
import com.gying.movie.utils.ResourceTitleMatcher;

/** Full temporary native flow. Permanent resource_link and original discoveries remain untouched. */
@Service
public class GuangyaTemporaryTransferService {
    private static final Logger LOG = LoggerFactory.getLogger(GuangyaTemporaryTransferService.class);
    private static final long RETENTION = 60_000, ORPHAN_RETENTION = 600_000;
    private static final int MAX_SELECTION_POLLS = 45;
    private static final String RETRYABLE_TASK_READ = "GUANGYA_REJECTED_GET_TASK_STATUS";
    private static final String CREATE = "/userres/v1/file/create_dir", TRANSFER = "/userres/v1/restore_share",
            SHARE = "/userres/v1/share_file", TASK = "/userres/v1/get_task_status",
            CANCEL = "/userres/v1/delete_share", TRASH = "/userres/v1/file/delete_file";
    @Autowired
    private MaterialGrantService grants;
    private final GuangyaProperties properties;
    private final GuangyaWebClient client;
    private final GuangyaTemporaryTaskStore store;
    private final IResourceDiscoveryResultService discoveries;
    private final IMovieMetadataService movies;
    private final ObjectMapper json;
    private final GuangyaTemporaryFilePlan plans;
    private final Clock clock;
    private final Executor cleanupExecutor;
    private final Executor progressExecutor;
    private final Set<Long> active = ConcurrentHashMap.newKeySet();
    private static final class BeforeSubmitDeadline extends IllegalStateException {
        final String path;
        BeforeSubmitDeadline(String path) { super("GUANGYA_OPERATION_DEADLINE"); this.path=path; }
    }
    @Autowired
    public GuangyaTemporaryTransferService(GuangyaProperties properties, GuangyaWebClient client,
            GuangyaTemporaryTaskStore store, IResourceDiscoveryResultService discoveries,
            IMovieMetadataService movies, ObjectMapper json) {
        this(properties,client,store,discoveries,movies,json,Clock.systemDefaultZone(),executor("guangya-qq-cleanup"),executor("guangya-qq-progress"));
    }
    GuangyaTemporaryTransferService(GuangyaProperties properties, GuangyaWebClient client,
            GuangyaTemporaryTaskStore store, IResourceDiscoveryResultService discoveries,
            IMovieMetadataService movies, ObjectMapper json, Clock clock) {
        this(properties,client,store,discoveries,movies,json,clock,Runnable::run,Runnable::run);
    }
    GuangyaTemporaryTransferService(GuangyaProperties properties, GuangyaWebClient client,
            GuangyaTemporaryTaskStore store, IResourceDiscoveryResultService discoveries,
            IMovieMetadataService movies, ObjectMapper json, Clock clock, Executor cleanupExecutor,Executor progressExecutor) {
        this.cleanupExecutor=cleanupExecutor;this.progressExecutor=progressExecutor;
        this.properties=properties;this.client=client;this.store=store;this.discoveries=discoveries;
        this.movies=movies;this.json=json;this.clock=clock;this.plans=new GuangyaTemporaryFilePlan(properties,json);
    }
    public record SelectionResult(ResourceLink resource,String status,Long taskId,LocalDateTime expiresAt) { }
    public boolean isReady() { return properties.isEnabled() && properties.isCleanupEnabled() && client.isReady(); }
    public SelectionResult select(Long discoveryId,String userKey) {
        long deadline=clock.millis()+45_000;
        if(!isReady()) return outcome(null,"GUANGYA_NOT_READY");
        ResourceDiscoveryResult source=discoveryId==null?null:discoveries.getById(discoveryId);
        if(source==null || source.getId()==null || !"GUANGYA".equalsIgnoreCase(source.getProvider())
                || !GuangyaShareLinks.valid(source.getOriginalUrl()) || source.getMovieId()==null
                || Set.of("IGNORED","FAILED","INVALID").contains(Objects.toString(source.getStatus(),""))) return outcome(null,"INVALID_RESOURCE");
        MovieMetadata movie=movies.getById(source.getMovieId());
        if(movie==null || !"ACTIVE".equalsIgnoreCase(movie.getStatus()) || movie.getDeletedAt()!=null) return outcome(null,"INVALID_RESOURCE");
        if(!ResourceTitleMatcher.isCompatibleSeasonResource(movie,source.getTitle())) return outcome(null,"SOURCE_IDENTITY_MISMATCH");
        ResourceHubTask task=null;
        try {
            String code=source.getCode();
            if(code!=null && (code.length()>128 || code.chars().anyMatch(c->c<=32 || c==127))) return outcome(null,"SOURCE_FORMAT_INVALID");
            String url=GuangyaWebClient.canonicalSourceUrl(source.getOriginalUrl());
            task=store.findOrCreate(source,userKey,url,code,GuangyaWebClient.shareId(url),
                    Objects.toString(properties.getTemporaryParentId(),""),ResourceNamingUtils.resourceName(movie,source));
            return awaitSelection(task, deadline, discoveryId);
        } catch (Exception failure) {
            LOG.warn("event=guangya_qq_allocation discovery_id={} code={}", discoveryId, diagnostic(failure));
            return outcome(task, "WAITING_SHARE");
        }
    }

    SelectionResult selectMaterial(String user, String source, String code, String digest) {
        if (!isReady() || user == null || user.isBlank() || !GuangyaShareLinks.valid(source)) return null;
        String shareId = GuangyaWebClient.shareId(source);
        if (!grants.approved(shareId, digest)) return null;
        long deadline = clock.millis() + 45_000;
        String url = "https://www.guangyapan.com/s/" + shareId;
        var task = store.material(user, url, code, shareId, Objects.toString(properties.getTemporaryParentId(), ""), digest);
        return awaitSelection(task, deadline, null);
    }

    private SelectionResult awaitSelection(ResourceHubTask task, long deadline, Long discoveryId) {
        try {
            Long taskId=task.getId();
            boolean verified=run(taskId,deadline);task=store.get(taskId);var state=store.read(task);
            // Continue only the accepted task, including a transient task-status read rejection, within its original budget.
            for(int poll=1;!verified && poll<MAX_SELECTION_POLLS && awaitable(state);poll++) {
                long configured=Math.max(1,Math.min(1000,properties.getPollIntervalMs()));
                long interval=configured<=250?configured:(poll==1?250:(poll==2?500:configured));
                if(deadline-clock.millis()<=interval)break;
                try { Thread.sleep(interval); }
                catch(InterruptedException interrupted) { Thread.currentThread().interrupt();break; }
                if(clock.millis()>=deadline)break;
                verified=run(taskId,deadline);task=store.get(taskId);state=store.read(task);
            }
            if(!verified || !"SHARED".equals(state.getPhase()) || state.getFailureCode()!=null) return outcome(task,state.getFailureCode()==null?"WAITING_SHARE":state.getFailureCode());
            if(!properties.isCleanupEnabled() || state.getShareConfirmedAt()<=0
                    || state.getDeleteAfter()!=state.getShareConfirmedAt()+RETENTION || state.getDeleteAfter()<=clock.millis()) return outcome(task,"EXPIRED");
            ResourceLink link=new ResourceLink();link.setMovieId(task.getMovieId());link.setName(state.getResourceName());
            link.setProvider("GUANGYA");link.setType("DISK");link.setSource("GUANGYA_TEMP");link.setSourceUrl(state.getSourceUrl());
            link.setUrl(state.getShareUrl());link.setCode(state.getShareCode());link.setUrlHash(state.getShareUrlHash());
            return new SelectionResult(link,"SUCCEEDED",task.getId(),localTime(state.getDeleteAfter()));
        } catch(Exception failure) { LOG.warn("event=guangya_qq_selection discovery_id={} task_id={} code={}",discoveryId,task==null?null:task.getId(),diagnostic(failure));return outcome(task,"WAITING_SHARE"); }
    }
    private boolean awaitable(GuangyaTemporaryTaskState state) {
        if(state.getFailureCode()!=null) {
            if(!RETRYABLE_TASK_READ.equals(state.getFailureCode()))return false;
            return switch(state.getPhase()) {
                case "TRANSFER_WAIT" -> state.isTransferIntent() && state.getTransferTaskId()!=null && !state.getTransferTaskId().isBlank();
                case "SHARE_WAIT" -> state.isShareIntent() && state.getShareTaskId()!=null && !state.getShareTaskId().isBlank();
                default -> false;
            };
        }
        return switch(state.getPhase()) {
            case "TRANSFER_WAIT" -> state.isTransferIntent() && state.getTransferTaskId()!=null;
            case "SHARE_WAIT" -> state.isShareIntent() && (state.getShareResponseId()!=null || state.getShareTaskId()!=null || state.getShareId()!=null);
            case "SHARED" -> state.isShareIntent() && state.getShareConfirmedAt()>0 && state.getShareId()!=null && state.getShareRecordId()!=null
                    && state.getDeleteAfter()==state.getShareConfirmedAt()+RETENTION && state.getDeleteAfter()>clock.millis();
            default -> false;
        };
    }
    @Scheduled(fixedDelayString="$" + "{qq-bot.guangya-temporary-check-ms:10000}")
    public void cleanupDueTransfers() {
        if(!properties.isCleanupEnabled() || !client.isReady()) return;
        for(var task:store.runnable()) {
            try {
                if(!active.add(task.getId()))continue;
                Executor executor=cleanupDue(store.read(task))?cleanupExecutor:progressExecutor;
                executor.execute(()->{
                    try { run(task.getId()); }
                    catch(Exception failure) { LOG.warn("event=guangya_qq_worker task_id={} code={}",task.getId(),diagnostic(failure)); }
                    finally { active.remove(task.getId()); }
                });
            } catch(RejectedExecutionException full) { active.remove(task.getId()); }
            catch(Exception failure) { active.remove(task.getId());LOG.warn("event=guangya_qq_queue task_id={} code={}",task.getId(),diagnostic(failure)); }
        }
    }
    private static ExecutorService executor(String name) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1,1,60L,TimeUnit.SECONDS,new ArrayBlockingQueue<>(10),task->{
            Thread thread=new Thread(task,name);thread.setDaemon(true);return thread;
        },new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    @PreDestroy
    public void shutdown() {
        for(Executor executor:List.of(cleanupExecutor,progressExecutor)) if(executor instanceof ExecutorService service)service.shutdownNow();
    }
    boolean run(Long taskId) { return run(taskId,clock.millis()+45_000); }
    private boolean run(Long taskId,long deadline) {
        var claim=store.claim(taskId);if(claim==null)return false;
        try {
            client.setOperationDeadline(deadline);
            binding(claim);long budget=deadline;
            for(int step=0;step<12 && clock.millis()<=budget;step++) {
                String before=claim.state().getPhase();
                if(cleanupDue(claim.state()))cleanup(claim);else advance(claim);
                if(before.equals(claim.state().getPhase()) || Set.of("SHARED","CLEANED","REVIEW_REQUIRED","REJECTED","BUDGET_REJECTED").contains(claim.state().getPhase()))break;
            }
            return "SHARED".equals(claim.state().getPhase()) && claim.state().getFailureCode()==null;
        } catch(Exception failure) {
            String code=diagnostic(failure);claim.state().setFailureCode(code);
            if(failure instanceof BeforeSubmitDeadline unsent)handleUnsent(claim.state(),unsent.path);
            if(failure instanceof GuangyaWebClient.ActionException action && !action.unknown() && !action.authUnavailable()) {
                if(action.stage().contains("RESTORE_SHARE") && claim.state().isTransferIntent())orphanState(claim.state(),"GUANGYA_TRANSFER_REJECTED");
                else if(action.stage().contains("SHARE_FILE") && claim.state().isShareIntent())orphanState(claim.state(),"GUANGYA_SHARE_REJECTED");
                else if(Integer.valueOf(201).equals(action.code()) && !claim.state().isDirectoryIntent()) { claim.state().setPhase("REJECTED");claim.state().setFailureCode("SOURCE_INVALID"); }
            }
            if(Set.of("SOURCE_INVALID","SOURCE_NO_ALLOWED_FILES").contains(code) && !claim.state().isDirectoryIntent())claim.state().setPhase("REJECTED");
            try { store.save(claim); } catch(Exception ignored) { }
            LOG.warn("event=guangya_qq_progress task_id={} phase={} code={}",taskId,claim.state().getPhase(),code);return false;
        } finally { client.clearOperationDeadline();store.release(claim); }
    }
    private void advance(GuangyaTemporaryTaskStore.Claimed claim) {
        var s=claim.state();
        if (s.getMaterialDigest() != null && Set.of("NEW", "PREPARED", "DIRECTORY_READY", "TRANSFERRED").contains(s.getPhase())
                && !grants.approved(s.getSourceShareId(), s.getMaterialDigest())) {
            if (s.isDirectoryIntent()) orphan(claim, "SOURCE_AUTHORIZATION_EXPIRED");
            else throw error("SOURCE_INVALID");
            return;
        }
        switch(s.getPhase()) {
            case "NEW" -> {
                var plan=sourcePlanWithToken(s).plan();s.setSourceRootIds(plan.roots());s.setExpectedFiles(plan.expected());s.setSourceInventoryHash(plan.inventoryHash());
                s.setPhase("PREPARED");store.save(claim);
            }
            case "PREPARED" -> {
                if(!properties.isEnabled())return;
                if(s.isDirectoryIntent() || !directories(s).isEmpty())throw error("GUANGYA_DIRECTORY_PREEXISTS");
                s.setDirectoryIntent(true);s.setPhase("DIRECTORY_SUBMITTING");store.save(claim);
                JsonNode response=mutation(CREATE,object().put("parentId",s.getParentId()).put("dirName",s.getDirectoryName()).put("failIfNameExist",true));
                String id=firstText(response,"fileId","id");if(id!=null)s.setDirectoryId(opaque(id));reconcileDirectory(claim);
            }
            case "DIRECTORY_SUBMITTING" -> reconcileDirectory(claim);
            case "DIRECTORY_READY" -> {
                if(!properties.isEnabled()){orphan(claim,"GUANGYA_ADMISSION_PAUSED");return;}
                requireDirectory(s);if(!client.listOwned(s.getDirectoryId(),false).isEmpty())throw error("GUANGYA_DESTINATION_NOT_EMPTY");
                SourcePlanWithToken sourcePlan;
                try {
                    sourcePlan = sourcePlanWithToken(s);
                } catch (IllegalStateException changed) {
                    if (s.getMaterialDigest() == null) throw changed;
                    orphan(claim, "SOURCE_CHANGED");
                    return;
                }
                var plan=sourcePlan.plan();
                if(!plan.inventoryHash().equals(s.getSourceInventoryHash()) || !plan.roots().equals(s.getSourceRootIds()) || !plan.expected().equals(s.getExpectedFiles())){orphan(claim,"SOURCE_CHANGED");return;}
                String access=sourcePlan.accessToken();
                s.setTransferIntent(true);s.setPhase("TRANSFER_SUBMITTING");store.save(claim);
                JsonNode response=mutation(TRANSFER,ids(object().put("accessToken",access).put("parentId",s.getDirectoryId()),"fileIds",s.getSourceRootIds()));
                s.setTransferTaskId(taskId(response));s.setPhase("TRANSFER_WAIT");store.save(claim);
            }
            case "TRANSFER_SUBMITTING","TRANSFER_WAIT" -> {
                if(s.getTransferTaskId()!=null && !s.getTransferTaskId().isEmpty()) {
                    int status=taskState(claim,s.getTransferTaskId());if(status==-1 || status==3){orphan(claim,"GUANGYA_TRANSFER_REJECTED");return;}if(status!=2)return;
                }
                if(!destinationMatches(s,false))return;s.setPhase("TRANSFERRED");s.setFailureCode(null);store.save(claim);
            }
            case "TRANSFERRED" -> {
                if(!properties.isEnabled()){orphan(claim,"GUANGYA_ADMISSION_PAUSED");return;}
                List<JsonNode> rootRows=destinationRootsIfMatching(s,false);
                if(rootRows==null)throw error("GUANGYA_DESTINATION_CHANGED");
                s.setOwnedRootIds(rootRows.stream().map(row->opaque(text(row,"fileId"))).toList());
                if(s.getOwnedRootIds().isEmpty())throw error("GUANGYA_DESTINATION_EMPTY");
                s.setShareIntent(true);s.setShareIntentAt(clock.millis());s.setOrphanDeleteAfter(clock.millis()+ORPHAN_RETENTION);s.setPhase("SHARE_SUBMITTING");store.save(claim);
                JsonNode response=mutation(SHARE,ids(object().put("title",s.getShareTitle()).put("shareType",1).put("validateDuration",86400)
                        .put("downloadType",1).put("maxRestoreCount",0),"fileIds",s.getOwnedRootIds()));
                s.setShareResponseId(firstText(response,"shareId"));s.setShareCode(firstText(response,"code"));
                s.setShareTaskId(optionalTaskId(response));s.setPhase("SHARE_WAIT");store.save(claim);
            }
            case "SHARE_SUBMITTING","SHARE_WAIT" -> confirmShare(claim);
            case "SHARED" -> {
                requireDirectory(s);if(!destinationMatches(s,false) || !shareMatches(s))throw error("GUANGYA_SHARE_UNCONFIRMED");
                s.setFailureCode(null);store.save(claim);
            }
            case "ORPHAN","CANCEL_SUBMITTING","TRASH_SUBMITTING","REMOTE_DELETED","CLEANED","REVIEW_REQUIRED","REJECTED","BUDGET_REJECTED" -> { }
            default -> throw error("GUANGYA_PHASE_INVALID");
        }
    }
    private void reconcileDirectory(GuangyaTemporaryTaskStore.Claimed claim) {
        var s=claim.state();var rows=directories(s);if(rows.size()!=1)return;String id=opaque(text(rows.get(0),"fileId"));
        if(s.getDirectoryId()!=null && !id.equals(s.getDirectoryId()))throw error("GUANGYA_DIRECTORY_CHANGED");
        if(rows.get(0).path("dirType").asInt(0)==4)throw error("GUANGYA_DIRECTORY_CHANGED");
        s.setDirectoryId(id);if(!client.listOwned(id,false).isEmpty())throw error("GUANGYA_DESTINATION_NOT_EMPTY");
        s.setPhase("DIRECTORY_READY");s.setFailureCode(null);store.save(claim);
    }
    private void confirmShare(GuangyaTemporaryTaskStore.Claimed claim) {
        var s=claim.state();
        if(s.getShareTaskId()!=null && !s.getShareTaskId().isEmpty()) {
            int status=taskState(claim,s.getShareTaskId());if(status==-1 || status==3){orphan(claim,"GUANGYA_SHARE_REJECTED");return;}if(status!=2)return;
        }
        var rows=shareRows(s);if(rows.size()!=1)return;adoptShare(s,rows.get(0));
        if(!destinationMatches(s,false) || !shareContentMatches(s))return;
        if(s.getShareConfirmedAt()==0){s.setShareConfirmedAt(clock.millis());s.setDeleteAfter(s.getShareConfirmedAt()+RETENTION);}
        if(s.getDeleteAfter()!=s.getShareConfirmedAt()+RETENTION)throw error("GUANGYA_DEADLINE_CHANGED");
        s.setOrphanDeleteAfter(0);s.setPhase("SHARED");s.setFailureCode(null);store.save(claim);
    }
    /** Native share_file.shareId may be the own-list record id; only the own list supplies URL/share identity. */
    private List<JsonNode> shareRows(GuangyaTemporaryTaskState s) {
        return client.listOwnShares().stream().filter(row->s.getShareTitle().equals(firstText(row,"title")))
                .filter(row->s.getShareId()!=null?s.getShareId().equals(firstText(row,"shareId"))
                        :s.getShareResponseId()==null || s.getShareResponseId().equals(firstText(row,"id")) || s.getShareResponseId().equals(firstText(row,"shareId"))).toList();
    }
    private void adoptShare(GuangyaTemporaryTaskState s,JsonNode row) {
        String id=opaque(text(row,"shareId")),record=opaque(text(row,"id")),url=text(row,"shareUrl");
        if(!GuangyaShareLinks.valid(url) || !id.equals(GuangyaWebClient.shareId(url)) || !s.getShareTitle().equals(firstText(row,"title"))
                || s.getShareRecordId()!=null && !s.getShareRecordId().equals(record) || s.getShareUrl()!=null && !s.getShareUrl().equals(url))throw error("GUANGYA_SHARE_IDENTITY_CHANGED");
        s.setShareId(id);s.setShareRecordId(record);s.setShareUrl(url);s.setShareUrlHash(ResourceHubHashUtils.sha256(url));s.setShareCode(firstText(row,"code"));
    }
    private void cleanup(GuangyaTemporaryTaskStore.Claimed claim) {
        var s=claim.state();if(!properties.isCleanupEnabled())return;
        if(s.getDirectoryId()==null){s.setPhase("REVIEW_REQUIRED");store.save(claim);return;}
        // File retention does not depend on successful share cancellation. Trash is strictly once.
        if(!s.isTrashed()) {
            if(!s.isTrashIntent()) {
                requireDirectory(s);if(!destinationMatches(s,true))throw error("GUANGYA_DESTINATION_CHANGED");
                s.setTrashIntent(true);s.setPhase("TRASH_SUBMITTING");store.save(claim);
                JsonNode response=mutation(TRASH,ids(object(),"fileIds",List.of(s.getDirectoryId())));
                s.setTrashTaskId(optionalTaskId(response));store.save(claim);
            }
            if(s.getTrashTaskId()!=null && !s.getTrashTaskId().isEmpty()) {
                int status=taskState(s.getTrashTaskId());if(status==-1 || status==3)throw error("GUANGYA_TRASH_REJECTED");if(status!=2)return;
            }
            if(!directories(s).isEmpty() || !inTrash(s))return;
            s.setTrashed(true);s.setPhase("REMOTE_DELETED");store.save(claim);
        }
        // The normal directory has gone; cancellation now relies on the confirmed account and own-row identity.
        if(!s.isShareCancelled() && s.isShareIntent()) {
            var rows=shareRows(s);if(rows.size()>1)throw error("GUANGYA_SHARE_IDENTITY_CHANGED");
            if(rows.size()==1){adoptShare(s,rows.get(0));store.save(claim);}
            if(rows.isEmpty()) {
                if(s.getShareRecordId()!=null && client.listOwnShares().stream().anyMatch(row->s.getShareRecordId().equals(firstText(row,"id"))))throw error("GUANGYA_SHARE_IDENTITY_CHANGED");
                if(s.getShareId()!=null && !unavailable(s))return;
                s.setShareCancelled(true);store.save(claim);
            } else {
                if(!s.isCancelIntent()) {
                    s.setCancelIntent(true);s.setPhase("CANCEL_SUBMITTING");store.save(claim);
                    mutation(CANCEL,ids(object(),"ids",List.of(s.getShareRecordId())));
                }
                if(client.listOwnShares().stream().anyMatch(row->s.getShareRecordId().equals(firstText(row,"id"))))return;
                if(!unavailable(s))return;s.setShareCancelled(true);store.save(claim);
            }
        }
        if(s.getShareId()!=null && !unavailable(s))return;
        s.setPhase("CLEANED");s.setFailureCode(null);store.save(claim);
    }
    private JsonNode mutation(String path,JsonNode body) {
        try { return client.call(path,body); }
        catch(GuangyaWebClient.ActionException failure) {
            if(!failure.unknown() && !failure.authUnavailable() && failure.stage()!=null && ("OPERATION_DEADLINE".equals(failure.stage()) || failure.stage().endsWith("_DEADLINE")))throw new BeforeSubmitDeadline(path);
            throw failure;
        }
    }
    private void handleUnsent(GuangyaTemporaryTaskState s,String path) {
        switch(path) {
            case CREATE -> { s.setDirectoryIntent(false);s.setPhase("BUDGET_REJECTED"); }
            case TRANSFER -> { s.setTransferIntent(false);s.setTransferTaskId(null);orphanState(s,"GUANGYA_OPERATION_DEADLINE"); }
            case SHARE -> { s.setShareIntent(false);s.setShareTaskId(null);orphanState(s,"GUANGYA_OPERATION_DEADLINE"); }
            case CANCEL -> { s.setCancelIntent(false);s.setPhase("REMOTE_DELETED"); }
            case TRASH -> { s.setTrashIntent(false);s.setTrashTaskId(null);s.setPhase(s.getShareConfirmedAt()>0?"SHARED":"ORPHAN"); }
            default -> s.setPhase("REVIEW_REQUIRED");
        }
    }
    private boolean cleanupDue(GuangyaTemporaryTaskState s) {
        if(Set.of("CANCEL_SUBMITTING","TRASH_SUBMITTING","REMOTE_DELETED").contains(s.getPhase()))return true;
        if(s.getDeleteAfter()>0){if(s.getShareConfirmedAt()<=0 || s.getDeleteAfter()!=s.getShareConfirmedAt()+RETENTION)throw error("GUANGYA_DEADLINE_CHANGED");return s.getDeleteAfter()<=clock.millis();}
        return s.getOrphanDeleteAfter()>0 && s.getOrphanDeleteAfter()<=clock.millis();
    }
    private void orphan(GuangyaTemporaryTaskStore.Claimed claim,String code){orphanState(claim.state(),code);store.save(claim);}
    private void orphanState(GuangyaTemporaryTaskState s,String code){s.setFailureCode(code);s.setPhase("ORPHAN");if(s.getOrphanDeleteAfter()==0)s.setOrphanDeleteAfter(clock.millis()+RETENTION);}
    private void binding(GuangyaTemporaryTaskStore.Claimed claim) {
        var s=claim.state();if(!Objects.equals(claim.task().getMovieId(),s.getMovieId())
                || !("GYing-QQ-Guangya-"+claim.task().getId()+"-"+s.getScopeKey()).equals(s.getDirectoryName())
                || !(s.getResourceName()+" ["+s.getScopeKey()+"]").equals(s.getShareTitle())
                || !ResourceHubHashUtils.sha256(s.getSourceUrl()+"\n"+Objects.toString(s.getSourceCode(),"")).equals(s.getSourceUrlHash()))throw error("GUANGYA_SCOPE_CHANGED");
        client.verifyAccount();String account=client.accountId(),device=client.deviceId();
        if(s.getAccountId()==null){s.setAccountId(account);s.setDeviceId(device);store.save(claim);}
        if(!Objects.equals(account,s.getAccountId()) || !Objects.equals(device,s.getDeviceId()))throw error("GUANGYA_ACCOUNT_CHANGED");
    }
    private List<JsonNode> directories(GuangyaTemporaryTaskState s){return client.listOwned(s.getParentId(),false).stream()
            .filter(row->s.getDirectoryName().equals(firstText(row,"fileName")) && directory(row))
            .filter(row->!row.hasNonNull("parentId") || s.getParentId().isEmpty() || s.getParentId().equals(row.path("parentId").asText())).toList();}
    private void requireDirectory(GuangyaTemporaryTaskState s){var rows=directories(s);if(rows.size()!=1 || !Objects.equals(s.getDirectoryId(),firstText(rows.get(0),"fileId")) || rows.get(0).path("dirType").asInt(0)==4)throw error("GUANGYA_DIRECTORY_CHANGED");}
    // dirType=4 scopes the trash query; returned directories can retain dirType=1.
    private boolean inTrash(GuangyaTemporaryTaskState s){return client.listOwned("",true).stream().anyMatch(row->s.getDirectoryId().equals(firstText(row,"fileId")) && s.getDirectoryName().equals(firstText(row,"fileName")) && directory(row));}
    private record SourcePlanWithToken(GuangyaTemporaryFilePlan.Plan plan,String accessToken) { }
    private SourcePlanWithToken sourcePlanWithToken(GuangyaTemporaryTaskState s) {
        String token = access(s.getSourceShareId(), s.getSourceCode());
        var plan = s.getMaterialDigest() == null
                ? plans.source(parent -> client.listShareChildren(token, parent))
                : plans.material(parent -> client.listShareChildren(token, parent), s.getMaterialDigest());
        return new SourcePlanWithToken(plan, token);
    }
    private boolean destinationMatches(GuangyaTemporaryTaskState s,boolean subset){requireDirectory(s);return plans.matches(parent->client.listOwned(parent,false),s.getDirectoryId(),s.getExpectedFiles(),subset);}
    private List<JsonNode> destinationRootsIfMatching(GuangyaTemporaryTaskState s,boolean subset){
        requireDirectory(s);
        List<JsonNode> topRows=client.listOwned(s.getDirectoryId(),false);
        boolean matched=plans.matches(parent->s.getDirectoryId().equals(parent)?topRows:client.listOwned(parent,false),s.getDirectoryId(),s.getExpectedFiles(),subset);
        return matched?topRows:null;
    }
    private boolean shareMatches(GuangyaTemporaryTaskState s) {
        if(s.getShareId()==null || s.getShareRecordId()==null || !GuangyaShareLinks.valid(s.getShareUrl()))return false;
        var rows=shareRows(s);if(rows.size()!=1 || !s.getShareRecordId().equals(firstText(rows.get(0),"id")) || !s.getShareUrl().equals(firstText(rows.get(0),"shareUrl")))return false;
        return shareContentMatches(s);
    }
    private boolean shareContentMatches(GuangyaTemporaryTaskState s) {
        if(s.getShareId()==null || s.getShareRecordId()==null || !GuangyaShareLinks.valid(s.getShareUrl()))return false;
        String token=access(s.getShareId(),s.getShareCode());return plans.matches(parent->client.listShareChildren(token,parent),"",s.getExpectedFiles(),false);
    }
    private boolean unavailable(GuangyaTemporaryTaskState s){try{access(s.getShareId(),s.getShareCode());return false;}catch(GuangyaWebClient.ActionException failure){return !failure.unknown() && !failure.authUnavailable() && Integer.valueOf(201).equals(failure.code());}}
    private String access(String id,String code){var body=object().put("shareId",opaque(id));if(code!=null && !code.isEmpty())body.put("code",code);return opaque(client.anonymousCall("/userres/v1/get_share_access_token",body).path("accessToken").asText());}
    private int taskState(GuangyaTemporaryTaskStore.Claimed claim,String id) {
        int status=taskState(id);
        if(RETRYABLE_TASK_READ.equals(claim.state().getFailureCode())) {
            claim.state().setFailureCode(null);store.save(claim);
        }
        return status;
    }
    private int taskState(String id){JsonNode data=client.call(TASK,object().put("taskId",opaque(id))),value=data.get("status");if(value==null || !value.isIntegralNumber() || !value.canConvertToInt())throw error("GUANGYA_TASK_RESPONSE_INVALID");int status=value.asInt();JsonNode detail=data.path("detail");if(status==2 && detail.hasNonNull("code")){if(!detail.path("code").isIntegralNumber())throw error("GUANGYA_TASK_RESPONSE_INVALID");if(detail.path("code").asLong()!=0)return 3;}if(!Set.of(-1,0,1,2,3).contains(status))throw error("GUANGYA_TASK_RESPONSE_INVALID");return status;}
    private static String taskId(JsonNode response){if(!response.has("taskId") || !response.path("taskId").isTextual())throw error("GUANGYA_WRITE_RESPONSE_UNKNOWN");String id=response.path("taskId").asText();return id.isEmpty()?"":opaque(id);}
    private static String optionalTaskId(JsonNode response){return response.has("taskId")?taskId(response):null;}
    private ObjectNode object(){return json.createObjectNode();}
    private ObjectNode ids(ObjectNode body,String key,List<String> ids){var array=body.putArray(key);ids.forEach(array::add);return body;}
    private LocalDateTime localTime(long millis){return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis),clock.getZone());}
    private SelectionResult outcome(ResourceHubTask task,String status){LocalDateTime expiry=null;if(task!=null)try{long deadline=store.read(task).getDeleteAfter();if(deadline>0)expiry=localTime(deadline);}catch(Exception ignored){}return new SelectionResult(null,status,task==null?null:task.getId(),expiry);}
    private static String diagnostic(Exception failure){if(failure instanceof GuangyaWebClient.ActionException action)return "GUANGYA_"+action.outcome().name()+"_"+action.stage()+(action.code()==null?"":"_CODE_"+action.code());if(failure instanceof IllegalStateException && failure.getMessage()!=null && failure.getMessage().matches("(?:GUANGYA|SOURCE)_[A-Z0-9_]+"))return failure.getMessage();return "GUANGYA_"+failure.getClass().getSimpleName().replaceAll("[^A-Za-z0-9_]","");}
}
