package com.gying.movie.service.impl;

import static com.gying.movie.service.impl.MaterialTaskStore.Phase;
import static com.gying.movie.service.impl.MaterialTaskStore.Claim;
import static com.gying.movie.service.impl.MaterialTaskStore.State;

import com.gying.movie.client.BaiduActionException;
import com.gying.movie.client.BaiduSessionVault;
import com.gying.movie.client.BaiduWebClient;
import com.gying.movie.client.MaterialFiles;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.client.QuarkShareClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.utils.BaiduTemporaryPaths;
import com.gying.movie.utils.QqTransferMarker;
import com.gying.movie.utils.SearchKeywordPolicy;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Only a confirmed own share with a committed cleanup deadline can leave this service. */
@Service
@Slf4j
@RequiredArgsConstructor
class MaterialTransferService {
    private static final long RECOVERY_MS = 180_000;
    private static final long CLEANUP_REVIEW_MS = 180_000;
    private static final long BAIDU_VERIFY_WINDOW_MS = 8_000;
    // Keep the helper's numeric-only path contract in a distinct range from movie task ids.
    private static final long MATERIAL_BASE = 8_000_000_000_000_000_000L;
    private final MaterialTaskStore store;
    private final ResourceHubProperties hub;
    private final QqBotProperties bot;
    private final QqTransferCleanupSettings settings;
    private final QuarkAutoSaveClient quark;
    private final QuarkShareClient shares;
    private final BaiduWebClient baidu;
    private final BaiduSessionVault vault;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(10), runnable -> new Thread(runnable, "material-cleanup"));

    enum Status { READY, WAITING, SKIP, DISABLED }
    record Result(Status status, String title, String provider, String url, String code, long expiresAt) {
        static Result pending(Status status) { return new Result(status, null, null, null, null, 0); }
    }

    Result select(String request, MaterialSearchService.Candidate candidate, MaterialFiles policy) {
        try {
            if (!settings.enabled() || !bot.isAutoTransfer() || !hub.isEnabled()) return Result.pending(Status.DISABLED);
            if (!enabled(candidate.provider())) return Result.pending(Status.SKIP);
            Claim claim = store.acquire(request, candidate.provider(), candidate.title(), candidate.source());
            if (claim != null) return process(claim, policy);
        } catch (RuntimeException failure) {
            log.warn("event=material_selection_failed type={}", failure.getClass().getSimpleName());
        }
        return Result.pending(Status.WAITING);
    }

    /** Reconcile an already-created request before a retry starts a new PanSou search. */
    Result resume(String request, MaterialFiles policy) {
        try {
            if (!settings.enabled() || !bot.isAutoTransfer() || !hub.isEnabled()) return Result.pending(Status.DISABLED);
            var existing = store.findOpen(request, false);
            if (existing == null) return null;
            Claim claim = store.claim(existing);
            if (claim == null) return Result.pending(Status.WAITING);
            return process(claim, policy);
        } catch (RuntimeException failure) {
            log.warn("event=material_recovery_failed type={}", failure.getClass().getSimpleName());
            return Result.pending(Status.WAITING);
        }
    }

    private boolean enabled(String provider) {
        return hub.isDriveDiscoveryEnabled(provider) && hub.isDriveTransferEnabled(provider) && hub.isDriveShareEnabled(provider)
                && ("QUARK".equals(provider) ? hub.getQuark().isRunImmediately() : "BAIDU".equals(provider) && baidu.isConfigured());
    }

    @Scheduled(fixedDelay = 10_000)
    void cleanupDue() {
        for (var row : store.due()) {
            try {
                workers.execute(() -> {
                    try {
                        Claim claim = store.claim(row);
                        if (claim != null) process(claim, null);
                    } catch (RuntimeException conflict) {
                        log.debug("event=material_claim_unavailable id={}", row.getId());
                    }
                });
            } catch (RejectedExecutionException busy) { break; }
        }
    }

    @PreDestroy
    void shutdown() { workers.shutdown(); }

    private Result process(Claim claim, MaterialFiles policy) {
        State state = claim.state();
        String error = null;
        Result result = Result.pending(Status.WAITING);
        try {
            if (state.phase == Phase.REVIEW) {
                error = "MATERIAL_REVIEW_REQUIRED";
            } else if ("BAIDU".equals(claim.task().getSource())) {
                synchronized (vault) { result = advance(claim, policy, false); }
            } else {
                result = advance(claim, policy, true);
            }
        } catch (RuntimeException failure) {
            error = diagnostic(failure);
            if (state.phase == Phase.PLANNING) {
                state.phase = Phase.REJECTED;
                result = Result.pending(Status.SKIP);
            }
            log.warn("event=material_progress id={} provider={} phase={} code={}", claim.task().getId(),
                    claim.task().getSource(), state.phase, error);
        }
        long now = System.currentTimeMillis();
        long cleanupDue = Math.max(state.trashStartedAt, state.confirmedAt > 0 ? state.cleanupAt : state.recoverUntil);
        if (cleanupDue > 0 && now - cleanupDue >= CLEANUP_REVIEW_MS && state.phase != Phase.CLEANED) {
            state.phase = Phase.REVIEW;
            error = error == null ? "MATERIAL_CLEANUP_UNCONFIRMED" : error;
        }
        store.release(claim, error);
        return result;
    }

    private Result advance(Claim claim, MaterialFiles policy, boolean isQuark) {
        State state = claim.state();
        String provider = claim.task().getSource();
        long id = claim.task().getId();
        String target = isQuark ? settings.quarkTarget(Math.addExact(MATERIAL_BASE, id))
                : BaiduTemporaryPaths.target(settings.baiduRoot() + "/materials", id);
        if (state.phase == Phase.PLANNING) {
            if (policy == null || !enabled(provider) || !settings.enabled()) {
                state.phase = Phase.REJECTED;
                return Result.pending(Status.SKIP);
            }
            state.destination = target;
            if (isQuark) submitQuark(claim, policy);
            else submitBaidu(claim, policy);
        }
        boolean hasRecoveryDeadline = state.phase == Phase.TRANSFERRING || state.phase == Phase.SHARING;
        if (!target.equals(state.destination) || state.account == null || state.account.isBlank()
                || hasRecoveryDeadline && state.recoverUntil <= 0
                || state.phase == Phase.SHARED && state.cleanupAt <= 0) {
            throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
        }
        if (!isQuark && !state.account.equals(vault.metadata().uid())) throw new IllegalStateException("MATERIAL_ACCOUNT_CHANGED");
        if (state.phase == Phase.TRASHING
                || state.phase == Phase.SHARED && state.cleanupAt <= System.currentTimeMillis()
                || (state.phase == Phase.TRANSFERRING || state.phase == Phase.SHARING)
                        && state.recoverUntil <= System.currentTimeMillis()) {
            cleanup(claim, isQuark);
            return Result.pending(state.phase == Phase.CLEANED ? Status.SKIP : Status.WAITING);
        }
        if (policy == null && state.phase == Phase.SHARED) return Result.pending(Status.WAITING);
        if (policy == null && state.phase == Phase.TRANSFERRING) return Result.pending(Status.WAITING);
        if (!enabled(provider) || !settings.enabled() || !bot.isAutoTransfer() || !hub.isEnabled()
                || policy != null && SearchKeywordPolicy.blocked(state.title, policy.blocked())) return Result.pending(Status.WAITING);
        if (!matchesDestination(state, isQuark)) return Result.pending(Status.WAITING);
        if (state.phase == Phase.TRANSFERRING) {
            // A recovery worker may reconcile an existing share but never creates one without a waiting user.
            if (policy == null || System.currentTimeMillis() >= policy.deadline()) return Result.pending(Status.WAITING);
            state.shareAttempted = true;
            state.phase = Phase.SHARING;
            store.checkpoint(claim);
            if (isQuark) {
                state.shareTaskId = shares.startMaterialShare(state.account, state.quarkFolder, state.title);
                store.checkpoint(claim);
            } else {
                state.shareUrl = baidu.createMaterialShare(state.baiduFolder);
                store.checkpoint(claim);
            }
        }
        if (state.phase == Phase.SHARING && state.shareUrl == null) {
            if (isQuark) {
                if (state.shareTaskId == null) return Result.pending(Status.WAITING);
                if (state.quarkShareId == null) {
                    state.quarkShareId = shares.materialShareId(state.account, state.shareTaskId);
                    store.checkpoint(claim);
                }
                state.shareUrl = shares.materialShareUrl(state.account, state.quarkShareId);
            } else {
                state.shareUrl = baidu.findOwnShare(target, state.baiduFolder.directoryId());
            }
            if (state.shareUrl == null) return Result.pending(Status.WAITING);
            store.checkpoint(claim);
        }
        if (!state.shareAttempted || isQuark && state.quarkShareId == null || state.shareUrl == null
                || !verified(state, provider)) return Result.pending(Status.WAITING);
        long now = System.currentTimeMillis();
        if (state.phase == Phase.SHARING) {
            if (now >= state.recoverUntil) {
                cleanup(claim, isQuark);
                return Result.pending(Status.WAITING);
            }
            state.confirmedAt = now;
            state.cleanupAt = now + MaterialTaskStore.RETENTION_MS;
            // release() commits the deadline and schedules cleanup before process() returns the URL.
            state.phase = Phase.SHARED;
        }
        if (state.phase != Phase.SHARED || state.cleanupAt != state.confirmedAt + MaterialTaskStore.RETENTION_MS) {
            throw new IllegalStateException("MATERIAL_DEADLINE_CHANGED");
        }
        if (policy == null || now >= state.cleanupAt) return Result.pending(Status.WAITING);
        String code = BaiduWebClient.extractShareCode(state.shareUrl);
        return new Result(Status.READY, state.title, provider, state.shareUrl, code, state.cleanupAt);
    }

    private void submitQuark(Claim claim, MaterialFiles policy) {
        State state = claim.state();
        quark.requireQqAccountRouting();
        var accounts = quark.getConfiguredAccountIds();
        if (accounts.isEmpty()) throw new IllegalStateException("MATERIAL_ACCOUNT_UNAVAILABLE");
        state.account = accounts.get(0);
        quark.verifyAccount(state.account);
        var plan = quark.planMaterials(state.source, policy);
        state.quarkFiles = plan.entries();
        if (shares.inspectMaterials(state.destination, state.account, null) != null) throw new IllegalStateException("MATERIAL_PATH_EXISTS");
        var payload = quark.buildTaskPayload(state.title, state.source, state.destination, ".*");
        payload.put("origin", QqTransferMarker.ORIGIN);
        payload.put("targetPath", state.destination);
        payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, state.account);
        payload.put("qq_file_plan", plan.selection());
        beginTransfer(claim, policy);
        String response = quark.runTaskNow(payload, state.account);
        if (!QuarkTransferRunnerServiceImpl.hasQqTransferCompletion(response)) {
            throw new IllegalStateException("MATERIAL_TRANSFER_UNCONFIRMED");
        }
    }

    private void submitBaidu(Claim claim, MaterialFiles policy) {
        State state = claim.state();
        state.account = vault.metadata().uid();
        if (state.account == null || state.account.isBlank()) throw new IllegalStateException("MATERIAL_ACCOUNT_UNAVAILABLE");
        state.baiduPlan = baidu.planMaterials(state.source, state.destination, policy);
        beginTransfer(claim, policy);
        baidu.transfer(state.baiduPlan);
        verifyBaiduTransferWithinWindow(state, policy);
    }

    private void verifyBaiduTransferWithinWindow(State state, MaterialFiles policy) {
        long stopAt = Math.min(policy.deadline(), System.currentTimeMillis() + BAIDU_VERIFY_WINDOW_MS);
        int attempt = 0;
        while (System.currentTimeMillis() < stopAt) {
            var evidence = baidu.inspectMaterialTransfer(state.baiduPlan);
            if (BaiduWebClient.matchesDestinationEvidence(state.baiduPlan, evidence)) {
                state.baiduFolder = evidence;
                return;
            }
            long wait = Math.min(250L << Math.min(attempt, 3), stopAt - System.currentTimeMillis());
            if (wait <= 0) return;
            pause(wait);
            attempt++;
        }
    }

    private void beginTransfer(Claim claim, MaterialFiles policy) {
        if (System.currentTimeMillis() >= policy.deadline()) throw new IllegalStateException("MATERIAL_TIMEOUT");
        claim.state().phase = Phase.TRANSFERRING;
        claim.state().recoverUntil = System.currentTimeMillis() + RECOVERY_MS;
        store.checkpoint(claim);
    }

    private boolean matchesDestination(State state, boolean isQuark) {
        if (isQuark) {
            var folder = shares.inspectMaterials(state.destination, state.account, state.quarkFiles);
            if (folder == null || folder.fileIds().size() != state.quarkFiles.size()) return false;
            if (state.quarkFolder == null && state.phase == Phase.TRANSFERRING) state.quarkFolder = folder;
            return folder.equals(state.quarkFolder);
        }
        if (!state.destination.equals(state.baiduPlan.destination())) throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
        if (state.baiduFolder == null && state.phase == Phase.TRANSFERRING) {
            var current = baidu.inspectMaterialTransfer(state.baiduPlan);
            if (!BaiduWebClient.matchesDestinationEvidence(state.baiduPlan, current)) return false;
            state.baiduFolder = current;
        }
        return BaiduWebClient.matchesDestinationEvidence(state.baiduPlan, state.baiduFolder)
                && state.account.equals(state.baiduFolder.accountUid())
                && baidu.inspectTemporaryDirectory(state.baiduFolder) == BaiduWebClient.DestinationState.MATCHING;
    }

    private boolean verified(State state, String provider) {
        String url = MaterialSearchService.normalize(provider, state.shareUrl, null);
        if (!url.equals(state.shareUrl) || url.contains("#") || URI.create(url).getPath().equals(URI.create(state.source).getPath())) return false;
        if ("BAIDU".equals(provider)) return baidu.validateOwnShare(url);
        var result = shares.verifyAnonymousShareNotEmpty(url);
        return result != null && result.checked() && result.valid() && url.equals(result.link());
    }

    private void cleanup(Claim claim, boolean isQuark) {
        State state = claim.state();
        if (isQuark) {
            var current = shares.inspectMaterials(state.destination, state.account, state.quarkFiles);
            if (current == null) { confirmCleanup(state, true); return; }
            if (state.phase == Phase.TRANSFERRING && state.quarkFolder == null) state.quarkFolder = current;
            if (!current.equals(state.quarkFolder)) throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
            if (state.phase == Phase.TRASHING) return;
            beginTrash(claim);
            shares.trashMaterialFolder(state.account, state.destination, state.quarkFiles, current);
            if (shares.inspectMaterials(state.destination, state.account, null) == null) confirmCleanup(state, true);
        } else {
            if (!state.destination.equals(state.baiduPlan.destination())) throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
            if (state.phase == Phase.TRANSFERRING && state.baiduFolder == null) {
                state.baiduFolder = baidu.inspectMaterialTransfer(state.baiduPlan);
                if (state.baiduFolder == null) { confirmCleanup(state, false); return; }
            }
            var folder = state.baiduFolder;
            if (folder == null || !state.account.equals(folder.accountUid()) || !state.destination.equals(folder.destination())) {
                throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
            }
            var current = baidu.inspectTemporaryDirectory(folder);
            if (current == BaiduWebClient.DestinationState.MISSING) { confirmCleanup(state, false); return; }
            if (current != BaiduWebClient.DestinationState.MATCHING) throw new IllegalStateException("MATERIAL_SCOPE_CHANGED");
            if (state.phase == Phase.TRASHING) return;
            beginTrash(claim);
            baidu.trashTemporaryDirectory(folder);
            confirmCleanup(state, false);
        }
    }

    private void beginTrash(Claim claim) {
        claim.state().phase = Phase.TRASHING;
        claim.state().trashStartedAt = System.currentTimeMillis();
        store.checkpoint(claim);
    }

    private void confirmCleanup(State state, boolean isQuark) {
        if (state.shareUrl == null) {
            boolean shareWasAttempted = state.shareAttempted || state.shareTaskId != null || state.quarkShareId != null;
            if (!shareWasAttempted && state.confirmedAt == 0) {
                state.phase = Phase.CLEANED;
                return;
            }
            if (isQuark) {
                state.phase = Phase.REVIEW;
                return;
            }
            // A submitted share may appear in /share/record after its folder disappears.
            // Empty reads are inconclusive. Only a confirmed dead link can finish the task.
            state.shareUrl = baidu.findOwnShare(state.destination, state.baiduFolder.directoryId());
            if (state.shareUrl == null) return;
        }
        if (isQuark) {
            var result = shares.verifyAnonymousShareNotEmpty(state.shareUrl);
            if (result != null && result.checked() && !result.valid() && state.shareUrl.equals(result.link())) state.phase = Phase.CLEANED;
        } else if (!baidu.validateOwnShare(state.shareUrl)) {
            state.phase = Phase.CLEANED;
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MATERIAL_INTERRUPTED", interrupted);
        }
    }

    private String diagnostic(RuntimeException failure) {
        if (failure instanceof BaiduActionException action) return action.code();
        String message = Objects.toString(failure.getMessage(), "");
        return message.matches("(?:QUARK|MATERIAL)_[A-Z_]{1,70}") ? message : failure.getClass().getSimpleName();
    }
}
