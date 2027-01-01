package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.client.QuarkAutoSaveClient;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.QuarkTransferRunResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.QuarkTransferTask;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.entity.ResourceHubTask;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IQuarkShareService;
import com.gying.movie.service.IQuarkTransferRunnerService;
import com.gying.movie.service.IQuarkTransferTaskService;
import com.gying.movie.service.IResourceDiscoveryResultService;
import com.gying.movie.service.IResourceHubTaskService;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.utils.DriveTransferPolicy;
import com.gying.movie.utils.SeasonSearchUtils;
import com.gying.movie.utils.ShareCodeUtils;
import com.gying.movie.utils.ResourceNamingUtils;
import com.gying.movie.utils.QqTransferMarker;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class QuarkTransferRunnerServiceImpl implements IQuarkTransferRunnerService {

    private static final int DEFAULT_LIMIT = 5;
    private static final int MAX_LIMIT = 20;

    private final ResourceHubProperties resourceHubProperties;
    private final QuarkAutoSaveClient quarkAutoSaveClient;
    private final IQuarkShareService quarkShareService;
    private final IQuarkTransferTaskService quarkTransferTaskService;
    private final IResourceDiscoveryResultService discoveryResultService;
    private final IResourceHubTaskService resourceHubTaskService;
    private final IMovieMetadataService movieService;
    private final ObjectMapper objectMapper;
    private ISysConfigService sysConfig;
    @Autowired(required = false)
    private QqTransferCleanupSettings cleanupSettings;
    private String defaultBlockedKeywords = "";

    @Autowired
    void configureQqFilePolicy(ISysConfigService config, QqBotProperties qqBot) {
        this.sysConfig = config;
        this.defaultBlockedKeywords = java.util.Objects.toString(qqBot.getBlockedKeywords(), "");
    }

    private String blockedKeywords() {
        return sysConfig == null ? defaultBlockedKeywords
                : sysConfig.getConfigValue("qq.bot.blocked_keywords", defaultBlockedKeywords);
    }

    private boolean backupAccountEnabled() {
        return sysConfig == null || !"false".equalsIgnoreCase(
                sysConfig.getConfigValue("qq.bot.quark_backup_enabled", "true"));
    }

    public QuarkTransferRunnerServiceImpl(
            ResourceHubProperties resourceHubProperties,
            QuarkAutoSaveClient quarkAutoSaveClient,
            IQuarkShareService quarkShareService,
            IQuarkTransferTaskService quarkTransferTaskService,
            IResourceDiscoveryResultService discoveryResultService,
            IResourceHubTaskService resourceHubTaskService,
            IMovieMetadataService movieService,
            ObjectMapper objectMapper) {
        this.resourceHubProperties = resourceHubProperties;
        this.quarkAutoSaveClient = quarkAutoSaveClient;
        this.quarkShareService = quarkShareService;
        this.quarkTransferTaskService = quarkTransferTaskService;
        this.discoveryResultService = discoveryResultService;
        this.resourceHubTaskService = resourceHubTaskService;
        this.movieService = movieService;
        this.objectMapper = objectMapper;
    }

    @Override
    public QuarkTransferRunResult submitPending(int limit) {
        ensureEnabled();
        int safeLimit = Math.min(Math.max(limit <= 0 ? DEFAULT_LIMIT : limit, 1), MAX_LIMIT);
        List<QuarkTransferTask> tasks = quarkTransferTaskService.list(new QueryWrapper<QuarkTransferTask>()
                .eq("status", "PENDING")
                .notExists(ResourceHubWorkerServiceImpl.SELECTED_TRANSFER)
                .orderByAsc("created_at")
                .last("LIMIT " + safeLimit));
        if (resourceHubProperties.getQuark().isShareEnabled() && tasks.size() < safeLimit) {
            int remaining = safeLimit - tasks.size();
            tasks.addAll(quarkTransferTaskService.list(new QueryWrapper<QuarkTransferTask>()
                    .eq("status", "SUBMITTED")
                    .isNull("share_url")
                    .notExists(ResourceHubWorkerServiceImpl.SELECTED_TRANSFER)
                    .orderByAsc("updated_at")
                    .last("LIMIT " + remaining)));
        }
        QuarkTransferRunResult result = new QuarkTransferRunResult();
        for (QuarkTransferTask task : tasks) {
            submit(task, result, false);
        }
        return result;
    }

    @Override
    public QuarkTransferRunResult submitOne(Long taskId) {
        return submitOne(taskId, false);
    }

    @Override
    public QuarkTransferRunResult submitSelected(Long taskId) {
        return submitOne(taskId, true);
    }

    private QuarkTransferRunResult submitOne(Long taskId, boolean selectedOnly) {
        ensureEnabled();
        QuarkTransferTask task = quarkTransferTaskService.getById(taskId);
        if (task == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Quark transfer task not found");
        }
        QuarkTransferRunResult result = new QuarkTransferRunResult();
        result.setTaskId(taskId);
        submit(task, result, selectedOnly);
        return result;
    }

    private void submit(QuarkTransferTask task, QuarkTransferRunResult result, boolean selectedOnly) {
        if (selectedOnly && (!"PENDING".equals(task.getStatus()) || task.getRequestPayload() != null
                || task.getShareUrl() != null || task.getSavedPath() != null || !Integer.valueOf(0).equals(task.getAttempts()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "所选版本已处理，请刷新转存记录");
        }
        boolean alreadySubmitted = "SUBMITTED".equalsIgnoreCase(task.getStatus());
        if (!"PENDING".equalsIgnoreCase(task.getStatus())
                && !"FAILED".equalsIgnoreCase(task.getStatus())
                && !alreadySubmitted) {
            result.setSkipped(result.getSkipped() + 1);
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        boolean qqTemporary = QqTransferMarker.isTemporary(task.getRequestPayload());
        boolean previousExecution = task.getSavedPath() != null && !task.getSavedPath().isBlank();
        String manualCode = null;
        try {
            MovieMetadata movie = movieService.getById(task.getMovieId());
            boolean originalLinksOnly = qqTemporary && sysConfig != null
                    && Boolean.parseBoolean(sysConfig.getConfigValue("qq.bot.original_links_only", "false"));
            boolean shortTemporary = qqTemporary && cleanupSettings != null && cleanupSettings.enabled()
                    && cleanupSettings.delayMinutes() == 1 && QqTransferMarker.hasOneMinuteRetention(task.getRequestPayload())
                    && task.getId() != null
                    && cleanupSettings.quarkTarget(task.getId()).equals(QqTransferMarker.targetPath(task.getRequestPayload()));
            if (originalLinksOnly || !(shortTemporary
                    ? DriveTransferPolicy.allowedQqTemporary(movie, "QUARK") : DriveTransferPolicy.allowed(movie, "QUARK"))) {
                String error = originalLinksOnly
                        ? "QQ_ORIGINAL_LINKS_ONLY: 当前仅返回原始链接，已暂停临时转存和自有分享"
                        : (DriveTransferPolicy.isDomestic(movie) ? DriveTransferPolicy.CODE : DriveTransferPolicy.REGION_UNKNOWN_CODE)
                                + ": " + DriveTransferPolicy.userMessage(movie, "QUARK");
                // Preserve remote intent, account ownership and saved paths for later review.
                if (!originalLinksOnly && "PENDING".equalsIgnoreCase(task.getStatus())) task.setStatus("FAILED");
                task.setLastError(error);
                task.setUpdatedAt(now);
                quarkTransferTaskService.updateById(task);
                result.setSkipped(result.getSkipped() + 1);
                addError(result, "task " + task.getId() + ": " + error);
                return;
            }
            ResourceDiscoveryResult discovery = task.getDiscoveryResultId() == null
                    ? null : discoveryResultService.getById(task.getDiscoveryResultId());
            if (discovery != null && "QQ_BOT_ORIGINAL_LINK".equalsIgnoreCase(discovery.getSource())) {
                task.setLastError("QQ_ORIGINAL_LINK_CANDIDATE_READ_ONLY: 原始链接候选不能转存或创建自有分享");
                task.setUpdatedAt(now);
                quarkTransferTaskService.updateById(task);
                result.setSkipped(result.getSkipped() + 1);
                addError(result, task.getLastError());
                return;
            }
            String initialOwner = qqTemporary ? QqTransferMarker.quarkAccountId(task.getRequestPayload()) : null;
            if (initialOwner != null && !backupAccountEnabled()) {
                List<String> accounts = quarkAutoSaveClient.getConfiguredAccountIds();
                if (accounts.isEmpty() || !initialOwner.equals(accounts.get(0))) {
                    task.setLastError("QUARK_BACKUP_ACCOUNT_PAUSED: 该任务属于整改暂停账号，请选择其他来源");
                    task.setUpdatedAt(now);
                    quarkTransferTaskService.updateById(task);
                    result.setSkipped(result.getSkipped() + 1);
                    addError(result, task.getLastError());
                    return;
                }
            }
            String initialState = qqTemporary ? QqTransferMarker.quarkExecutionState(task.getRequestPayload()) : null;
            // A new pre-write refusal cannot erase the uncertainty of an older execution.
            boolean mayHaveWrittenPreviously = initialOwner != null && !"VERIFICATION".equals(initialState);
            if (alreadySubmitted || qqTemporary && "TRANSFER_COMPLETE".equals(QqTransferMarker.quarkExecutionState(task.getRequestPayload()))) {
                if (ensureOwnShareUrl(task, result, selectedOnly)) result.setSubmitted(result.getSubmitted() + 1);
                return;
            }
            task.setStatus("RUNNING");
            task.setAttempts(task.getAttempts() == null ? 1 : task.getAttempts() + 1);
            task.setStartedAt(now);
            task.setLastError(null);
            task.setUpdatedAt(now);
            quarkTransferTaskService.updateById(task);

            boolean accountBoundQq = qqTemporary && (initialOwner != null || !previousExecution || initialState != null);
            QuarkAutoSaveClient source = accountBoundQq ? quarkAutoSaveClient.forQqTransfer(blockedKeywords()) : quarkAutoSaveClient;
            manualCode = selectedOnly ? selectedManualCode(task, discovery) : null;
            String transferShareUrl = manualCode == null ? task.getOriginalUrl()
                    : MaterialSearchService.normalize("QUARK", task.getOriginalUrl(), manualCode);
            boolean seasonTransfer = isSeasonTransfer(movie);
            boolean recursiveTransfer = seasonTransfer;
            boolean collectionTransfer = seasonTransfer && discovery != null
                    && SeasonSearchUtils.isCollectionResource(discovery.getTitle())
                    && !SeasonSearchUtils.requiresSeriesCollectionVerification(discovery.getTitle());
            if (seasonTransfer && !collectionTransfer) {
                transferShareUrl = source.resolveSeasonShareUrl(
                        transferShareUrl,
                        movie.getSeason(),
                        discovery == null ? null : discovery.getTitle(),
                        firstText(movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()),
                        movie.getTitleCn(),
                        movie.getTitleEn(),
                        movie.getAliases(),
                        movie.getYear());
            } else if (SeasonSearchUtils.isUnseasonedProgram(movie)) {
                QuarkAutoSaveClient.MovieShareSelection selection = source.resolveProgramShareUrl(
                        transferShareUrl,
                        discovery == null ? null : discovery.getTitle(),
                        firstText(movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()),
                        movie.getTitleCn(), movie.getTitleEn(), movie.getAliases(), movie.getYear());
                transferShareUrl = selection.shareUrl();
                recursiveTransfer = selection.recursive();
            } else if (SeasonSearchUtils.isUnseasonedSeries(movie)) {
                QuarkAutoSaveClient.MovieShareSelection selection = source.resolveSeriesShareUrl(transferShareUrl,
                        discovery == null ? null : discovery.getTitle(),
                        firstText(movie.getSeriesName(), movie.getTitleCn(), movie.getTitleEn()),
                        movie.getTitleCn(), movie.getTitleEn(), movie.getAliases(), movie.getYear());
                transferShareUrl = selection.shareUrl();
                recursiveTransfer = selection.recursive();
            } else if (movie != null && !seasonTransfer) {
                QuarkAutoSaveClient.MovieShareSelection selection = source.resolveMovieShareUrl(
                        transferShareUrl,
                        movie.getTitleCn(),
                        movie.getTitleEn(),
                        movie.getAliases(),
                        movie.getYear(),
                        discovery == null ? null : discovery.getTitle(), movie.getTmdbId());
                transferShareUrl = selection.shareUrl();
                recursiveTransfer = selection.recursive();
            }
            String taskName = buildTaskName(movie, task);
            String savePath = buildSavePath(movie, task);
            if (selectedOnly) savePath += "-" + task.getDiscoveryResultId();
            String updateSubdir = recursiveTransfer ? ".*" : null;

            Map<String, Object> requestPayload = resolveRequestPayload(task,
                    taskName,
                    transferShareUrl,
                    savePath,
                    updateSubdir);
            // Only the one-shot client request needs the source code. Keep the selected directory in the record.
            if (manualCode != null) {
                var recorded = new LinkedHashMap<>(requestPayload);
                recorded.put("shareurl", transferShareUrl.replace("?pwd=" + manualCode, ""));
                task.setRequestPayload(writePayload(recorded));
            } else {
                task.setRequestPayload(writePayload(requestPayload));
            }
            if (qqTemporary && !previousExecution && QqTransferMarker.quarkAccountId(task.getRequestPayload()) == null) {
                requestPayload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "VERIFICATION");
                persistQqExecution(task, requestPayload);
            }
            if (resourceHubProperties.getQuark().isRunImmediately() && !qqTemporary) {
                quarkAutoSaveClient.requireAccountReady();
            }

            task.setSavedPath(savePath);
            boolean oneShot = selectedOnly || qqTemporary || isWeeklyOneShot(task.getRequestPayload());
            if (oneShot && !resourceHubProperties.getQuark().isRunImmediately()) {
                throw new IllegalStateException("One-shot Quark transfer requires immediate execution");
            }
            JsonNode response = null;
            if (!alreadySubmitted && !oneShot) {
                response = quarkAutoSaveClient.addTask(requestPayload);
                task.setResponsePayload(writeResponsePayload(response, null));
            }
            if (resourceHubProperties.getQuark().isRunImmediately()) {
                String owner = QqTransferMarker.quarkAccountId(task.getRequestPayload());
                boolean[] backupSelected = {false};
                Map<String, String> filePlan = null;
                if (accountBoundQq) {
                    if (!savePath.equals(QqTransferMarker.targetPath(task.getRequestPayload()))
                            || task.getId() == null
                            || !savePath.endsWith("/quark-" + task.getId())
                            || !savePath.matches("/[^\\\\%\\r\\n]+/quark-[1-9][0-9]*")
                            || savePath.contains("..") || savePath.contains("//")) {
                        throw new IllegalStateException("QQ Quark execution target does not match temporary marker");
                    }
                    filePlan = source.buildQqFilePlan(transferShareUrl, recursiveTransfer);
                    if (filePlan == null || filePlan.isEmpty()) throw new IllegalStateException("QUARK_FILE_PLAN_FILTERED");
                    owner = prepareQqExecutionAccount(task, requestPayload, backupSelected);
                    requestPayload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "TRANSFER_STARTED");
                    persistQqExecution(task, requestPayload);
                } else if (qqTemporary) {
                    // Existing ownerless tasks stay with the primary account they historically used.
                    quarkAutoSaveClient.requireAccountReady();
                }
                String runOutput = accountBoundQq
                        ? runQqAccountTask(task, requestPayload, filePlan, owner, !mayHaveWrittenPreviously, !backupSelected[0])
                        : owner == null ? quarkAutoSaveClient.runTaskNow(requestPayload)
                        : quarkAutoSaveClient.runTaskNow(requestPayload, owner);
                if (qqTemporary && owner != null) owner = QqTransferMarker.quarkAccountId(task.getRequestPayload());
                task.setResponsePayload(writeResponsePayload(response, redactSourceCode(runOutput, manualCode)));
                String runError = detectRunError(runOutput);
                if (runError != null) throw new IllegalStateException(runError);
                if (qqTemporary && owner != null && !hasQqTransferCompletion(runOutput)) {
                    throw new IllegalStateException("QUARK_TRANSFER_RESULT_UNCONFIRMED: execution returned no completion evidence");
                }
                if (qqTemporary && owner != null) {
                    requestPayload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "TRANSFER_COMPLETE");
                    task.setRequestPayload(writePayload(requestPayload));
                }
            }
            task.setStatus("SUBMITTED");
            task.setFinishedAt(LocalDateTime.now());
            task.setUpdatedAt(LocalDateTime.now());
            if (qqTemporary && !quarkTransferTaskService.updateById(task)) {
                throw new IllegalStateException("QQ_QUARK_PROGRESS_NOT_PERSISTED: cannot save transfer completion");
            }
            if (!qqTemporary) quarkTransferTaskService.updateById(task);
            if (ensureOwnShareUrl(task, result, selectedOnly)) result.setSubmitted(result.getSubmitted() + 1);
        } catch (Exception e) {
            task.setStatus("FAILED");
            String error = redactSourceCode(e.getMessage(), manualCode);
            task.setLastError(trim(error, 1000));
            task.setFinishedAt(LocalDateTime.now());
            task.setUpdatedAt(LocalDateTime.now());
            quarkTransferTaskService.updateById(task);
            markDiscoveryFailed(task, task.getLastError(), task.getUpdatedAt());
            DirectoryReview.capture(task.getDiscoveryResultId(), task.getUpdatedAt(), e);
            if (!selectedOnly) enqueuePansouFallback(task);
            result.setFailed(result.getFailed() + 1);
            addError(result, "task " + task.getId() + ": " + error);
        }
    }

    private static String selectedManualCode(QuarkTransferTask task, ResourceDiscoveryResult row) {
        if (row == null || !ResourceDiscoveryServiceImpl.MANUAL_SOURCE.equals(row.getSource())) return null;
        String code = ShareCodeUtils.sanitize(row.getCode());
        if (code == null) return null;
        if (!"QUARK".equals(row.getProvider()) || !task.getDiscoveryResultId().equals(row.getId())
                || !task.getMovieId().equals(row.getMovieId()) || !task.getOriginalUrl().equals(row.getOriginalUrl())
                || !task.getOriginalUrl().startsWith("https://pan.quark.cn/s/")) {
            throw new IllegalStateException("夸克手工来源变更，请重新选择版本");
        }
        return code;
    }

    private static String redactSourceCode(String text, String code) {
        return text == null || code == null ? text : text.replace(code, "[redacted]");
    }

    private String prepareQqExecutionAccount(QuarkTransferTask task, Map<String, Object> payload, boolean[] backupSelected) {
        quarkAutoSaveClient.requireQqAccountRouting();
        List<String> accounts = quarkAutoSaveClient.getConfiguredAccountIds();
        if (accounts.isEmpty()) throw new IllegalStateException("QUARK_ACCOUNT_LOGIN_EXPIRED: no configured transfer account");
        String owner = QqTransferMarker.quarkAccountId(task.getRequestPayload());
        String state = QqTransferMarker.quarkExecutionState(task.getRequestPayload());
        if (owner == null && state != null && !"VERIFICATION".equals(state)) {
            throw new IllegalStateException("QQ Quark execution owner is missing for a started transfer");
        }
        boolean writesMayHaveStarted = owner != null && !"VERIFICATION".equals(state);
        if (owner == null || !writesMayHaveStarted && !owner.equals(accounts.get(0))) {
            owner = accounts.get(0);
            payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, owner);
            payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "VERIFICATION");
            persistQqExecution(task, payload);
        }
        try {
            quarkAutoSaveClient.verifyAccount(owner);
            return owner;
        } catch (QuarkAutoSaveClient.AccountAuthenticationException primaryFailure) {
            if (writesMayHaveStarted) throw primaryFailure;
            if (!owner.equals(accounts.get(0))) throw primaryFailure;
            String backup = backupAccountEnabled() && accounts.size() > 1 ? accounts.get(1) : null;
            if (backup == null) {
                throw new IllegalStateException("QUARK_ACCOUNT_LOGIN_EXPIRED: 主账号登录失效，未配置可接管的备用账号");
            }
            backupSelected[0] = true;
            payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, backup);
            payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "VERIFICATION");
            persistQqExecution(task, payload);
            try {
                quarkAutoSaveClient.verifyAccount(backup);
                return backup;
            } catch (QuarkAutoSaveClient.AccountAuthenticationException backupFailure) {
                throw new IllegalStateException("QUARK_PRIMARY_AND_BACKUP_LOGIN_EXPIRED: 主账号和备用账号登录均已失效，请管理员重新登录");
            } catch (Exception backupFailure) {
                throw new IllegalStateException("QUARK_BACKUP_VERIFICATION_FAILED: 主账号登录失效，备用账号验证失败；" + trim(backupFailure.getMessage(), 500));
            }
        }
    }

    // A fresh plan belongs to this attempt only. Never persist it in the task or reuse it on a later retry.
    private String runPlannedTransfer(Map<String, Object> payload, Map<String, String> filePlan, String owner) {
        Map<String, Object> execution = new LinkedHashMap<>(payload);
        execution.put("qq_file_plan", filePlan);
        return quarkAutoSaveClient.runTaskNow(execution, owner);
    }

    /** At most two executions; only a complete, write-free account refusal can reopen verification. */
    private String runQqAccountTask(QuarkTransferTask task, Map<String, Object> payload, Map<String, String> filePlan,
            String owner, boolean allowPrewriteRecovery, boolean allowAccountSwitch) {
        String output = runPlannedTransfer(payload, filePlan, owner);
        if (!allowPrewriteRecovery || !hasQqPrewriteAccountRefusal(output)) return output;

        task.setResponsePayload(writeResponsePayload(null, output));
        payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "VERIFICATION");
        persistQqExecution(task, payload);
        if (!allowAccountSwitch) return output;
        // The helper's account-info refusal alone cannot prove an expired session. Recheck officially.
        try {
            quarkAutoSaveClient.verifyAccount(owner);
            return output;
        } catch (QuarkAutoSaveClient.AccountAuthenticationException authenticationFailure) {
            List<String> accounts = quarkAutoSaveClient.getConfiguredAccountIds();
            if (accounts.isEmpty() || !owner.equals(accounts.get(0))) return output;
            String backup = accounts.size() > 1 ? accounts.get(1) : null;
            if (backup == null || backup.equals(owner)) {
                throw new IllegalStateException("QUARK_ACCOUNT_LOGIN_EXPIRED: 主账号登录失效，未配置可接管的备用账号");
            }
            payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, backup);
            persistQqExecution(task, payload);
            try {
                quarkAutoSaveClient.verifyAccount(backup);
            } catch (QuarkAutoSaveClient.AccountAuthenticationException backupFailure) {
                throw new IllegalStateException("QUARK_PRIMARY_AND_BACKUP_LOGIN_EXPIRED: 主账号和备用账号登录均已失效，请管理员重新登录");
            } catch (Exception backupFailure) {
                throw new IllegalStateException("QUARK_BACKUP_VERIFICATION_FAILED: 主账号登录失效，备用账号验证失败；" + trim(backupFailure.getMessage(), 500));
            }
            payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "TRANSFER_STARTED");
            persistQqExecution(task, payload);
            String backupOutput = runPlannedTransfer(payload, filePlan, backup);
            if (hasQqPrewriteAccountRefusal(backupOutput)) {
                task.setResponsePayload(writeResponsePayload(null, backupOutput));
                payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, "VERIFICATION");
                persistQqExecution(task, payload);
            }
            return backupOutput;
        }
    }

    private boolean hasQqPrewriteAccountRefusal(String output) {
        if (output == null || !(output.endsWith("\n\n") || output.endsWith("\r\n\r\n"))) return false;
        int businessLine = 0;
        for (String line : output.split("\\R")) {
            String text = line.trim();
            if (text.isEmpty()) continue;
            if (!text.startsWith("data:")) return false;
            text = text.substring("data:".length()).trim();
            if (businessLine == 0 && !"GYING_QQ_TRANSFER_NOT_STARTED account_bound=true".equals(text)) return false;
            if (businessLine == 1 && !java.util.Set.of("GYING_QQ_TRANSFER_ERROR code=QUARK_ACCOUNT_NOT_READY",
                    "GYING_QQ_TRANSFER_ERROR code=QUARK_ACCOUNT_VALIDATION_UNAVAILABLE").contains(text)) return false;
            if (businessLine == 2 && !"[DONE]".equals(text)) return false;
            if (++businessLine > 3) return false;
        }
        return businessLine == 3;
    }

    private void persistQqExecution(QuarkTransferTask task, Map<String, Object> payload) {
        task.setRequestPayload(writePayload(payload));
        task.setUpdatedAt(LocalDateTime.now());
        if (!quarkTransferTaskService.updateById(task)) {
            throw new IllegalStateException("QQ_QUARK_PROGRESS_NOT_PERSISTED: cannot save account owner and execution state");
        }
    }

    private boolean ensureOwnShareUrl(QuarkTransferTask task, QuarkTransferRunResult result, boolean selectedOnly) {
        try {
            String shareUrl = quarkShareService.ensureShareUrl(task);
            if ((selectedOnly || QqTransferMarker.isTemporary(task.getRequestPayload())) && resourceHubProperties.getQuark().isShareEnabled()
                    && (shareUrl == null || shareUrl.isBlank()) && (task.getShareUrl() == null || task.getShareUrl().isBlank())) {
                throw new IllegalStateException("QUARK_SHARE_RESULT_UNCONFIRMED: no usable own share was returned");
            }
            return true;
        } catch (Exception e) {
            LocalDateTime now = LocalDateTime.now();
            String error = trim("share creation failed: " + e.getMessage(), 1000);
            task.setStatus("FAILED");
            task.setLastError(error);
            task.setFinishedAt(now);
            task.setUpdatedAt(now);
            quarkTransferTaskService.updateById(task);
            markDiscoveryFailed(task, error, now);
            if (!selectedOnly) enqueuePansouFallback(task);
            result.setFailed(result.getFailed() + 1);
            addError(result, "task " + task.getId() + " share: " + e.getMessage());
            return false;
        }
    }

    static boolean hasQqTransferCompletion(String output) {
        if (output == null || output.isBlank()) return false;
        boolean completed = false;
        for (String line : output.split("\\R")) {
            String text = line.trim();
            if (!text.startsWith("data:")) continue;
            text = text.substring("data:".length()).trim();
            if ("[DONE]".equals(text)) return completed;
            if (!text.isBlank()) completed = "GYING_QQ_TRANSFER_COMPLETE account_bound=true".equals(text);
        }
        return false;
    }

    private void markDiscoveryFailed(QuarkTransferTask task, String error, LocalDateTime now) {
        if (task.getDiscoveryResultId() == null) {
            return;
        }
        ResourceDiscoveryResult discovery = discoveryResultService.getById(task.getDiscoveryResultId());
        if (discovery == null) {
            return;
        }
        discovery.setStatus("FAILED");
        discovery.setFailureReason(error);
        discovery.setUpdatedAt(now);
        discoveryResultService.updateById(discovery);
    }

    private void enqueuePansouFallback(QuarkTransferTask transferTask) {
        if (isWeeklyOneShot(transferTask.getRequestPayload()) || QqTransferMarker.isTemporary(transferTask.getRequestPayload())) return;
        if (transferTask.getDiscoveryResultId() == null) {
            return;
        }
        ResourceDiscoveryResult discovery = discoveryResultService.getById(transferTask.getDiscoveryResultId());
        if (discovery == null || !"GYING".equalsIgnoreCase(discovery.getSource())) {
            return;
        }
        long existing = resourceHubTaskService.count(new QueryWrapper<ResourceHubTask>()
                .eq("task_type", "RESOURCE_DISCOVERY")
                .eq("movie_id", transferTask.getMovieId())
                .eq("source", "PANSOU")
                .ge("created_at", LocalDateTime.now().minusHours(24)));
        if (existing > 0) {
            return;
        }
        try {
            ResourceHubTask fallback = new ResourceHubTask();
            fallback.setTaskType("RESOURCE_DISCOVERY");
            fallback.setMovieId(transferTask.getMovieId());
            fallback.setSource("PANSOU");
            fallback.setPriority(4);
            fallback.setPayload(objectMapper.writeValueAsString(Map.of(
                    "movieId", transferTask.getMovieId(),
                    "source", "PANSOU",
                    "maxResults", Math.min(Math.max(
                            resourceHubProperties.getTmdb().getDiscoveryMaxResults(), 1), 50))));
            resourceHubTaskService.enqueue(fallback);
        } catch (Exception ignored) {
            // Preserve the original transfer failure; the next manual retry can still search PanSou.
        }
    }

    private Map<String, Object> resolveRequestPayload(
            QuarkTransferTask task,
            String taskName,
            String shareUrl,
            String savePath,
            String updateSubdir) {
        if (task.getRequestPayload() != null && !task.getRequestPayload().isBlank()) {
            try {
                Map<String, Object> payload = objectMapper.readValue(task.getRequestPayload(),
                        new TypeReference<Map<String, Object>>() {
                        });
                if (hasPayloadText(payload, "taskname")
                        && hasPayloadText(payload, "shareurl")
                        && hasPayloadText(payload, "savepath")) {
                    payload.put("taskname", taskName);
                    payload.put("shareurl", shareUrl);
                    payload.put("savepath", savePath);
                    payload.put("update_subdir",
                            updateSubdir == null ? "" : updateSubdir.trim());
                    payload.remove("qq_file_plan");
                    removeEmptyRunWeek(payload);
                    return payload;
                }
            } catch (Exception ignored) {
            }
        }
        Map<String, Object> payload = quarkAutoSaveClient.buildTaskPayload(taskName, shareUrl, savePath, updateSubdir);
        if (isWeeklyOneShot(task.getRequestPayload())) payload.put("origin", "GYING_WEEKLY_ONE_SHOT");
        if (QqTransferMarker.isTemporary(task.getRequestPayload())) {
            payload.put("origin", QqTransferMarker.ORIGIN);
            payload.put("targetPath", QqTransferMarker.targetPath(task.getRequestPayload()));
            try {
                JsonNode retention = objectMapper.readTree(task.getRequestPayload()).get("cleanupRetentionMinutes");
                if (retention != null) payload.put("cleanupRetentionMinutes", retention);
            } catch (Exception invalid) {
                throw new IllegalStateException("QQ cleanup retention marker cannot be preserved");
            }
            String owner = QqTransferMarker.quarkAccountId(task.getRequestPayload());
            if (owner != null) payload.put(QqTransferMarker.QUARK_ACCOUNT_ID, owner);
            String state = QqTransferMarker.quarkExecutionState(task.getRequestPayload());
            if (state != null) payload.put(QqTransferMarker.QUARK_EXECUTION_STATE, state);
        }
        return payload;
    }

    private boolean isWeeklyOneShot(String payload) {
        if (payload == null || payload.isBlank()) return false;
        try { return "GYING_WEEKLY_ONE_SHOT".equals(objectMapper.readTree(payload).path("origin").asText()); }
        catch (Exception ignored) { return false; }
    }

    private void removeEmptyRunWeek(Map<String, Object> payload) {
        Object runWeek = payload.get("runweek");
        if (runWeek instanceof Collection<?> days && days.isEmpty()) {
            payload.remove("runweek");
        }
    }

    private boolean hasPayloadText(Map<String, Object> payload, String key) {
        Object value = payload == null ? null : payload.get(key);
        return value instanceof String text && !text.isBlank();
    }

    private String buildTaskName(MovieMetadata movie, QuarkTransferTask task) {
        ResourceDiscoveryResult discovery = task.getDiscoveryResultId() == null
                ? null
                : discoveryResultService.getById(task.getDiscoveryResultId());
        if (movie == null && discovery == null) return "GYing-" + task.getMovieId();
        return ResourceNamingUtils.resourceName(movie, discovery);
    }

    private String buildSavePath(MovieMetadata movie, QuarkTransferTask task) {
        if (task != null && task.getSavedPath() != null && !task.getSavedPath().isBlank()) {
            return task.getSavedPath();
        }
        String temporaryPath = task == null ? null : QqTransferMarker.targetPath(task.getRequestPayload());
        if (QqTransferMarker.isTemporary(task == null ? null : task.getRequestPayload())
                && temporaryPath != null && !temporaryPath.isBlank()) {
            return temporaryPath;
        }
        String basePath = resourceHubProperties.getQuark().getSavePath();
        if (basePath == null || basePath.isBlank()) {
            basePath = "/GYing Resource Hub";
        }
        String category = movie == null ? "unknown" : categoryDir(movie.getCategory());
        String movieId = task == null ? null : task.getMovieId();
        ResourceDiscoveryResult discovery = task == null || task.getDiscoveryResultId() == null
                ? null : discoveryResultService.getById(task.getDiscoveryResultId());
        String rawTitle = movie == null && discovery == null ? movieId : ResourceNamingUtils.resourceName(movie, discovery);
        String safeTitle = sanitizePathSegment(rawTitle);
        String safeId = sanitizePathSegment(movieId);
        String folderName = safeTitle + "（" + safeId + "）";
        String path = trimTrailingSlash(basePath) + "/" + category + "/" + folderName;
        return path;
    }

    private boolean isSeasonTransfer(MovieMetadata movie) {
        return SeasonSearchUtils.isSeasonScoped(movie);
    }

    private String categoryDir(String category) {
        if ("tv".equalsIgnoreCase(category)) {
            return "tv";
        }
        if ("ac".equalsIgnoreCase(category)) {
            return "anime";
        }
        return "movie";
    }

    private String writePayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encode Quark transfer request");
        }
    }

    private String writeResponsePayload(JsonNode addTaskResponse, String runOutput) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            if (addTaskResponse != null) {
                payload.set("addTask", addTaskResponse);
            }
            if (runOutput != null) {
                payload.put("runNowOutput", trim(runOutput, 4000));
            }
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return addTaskResponse == null ? "{}" : addTaskResponse.toString();
        }
    }

    private String detectRunError(String runOutput) {
        if (runOutput == null || runOutput.isBlank()) {
            return null;
        }
        String[] lines = runOutput.split("\\R");
        for (String line : lines) {
            String text = line.replaceFirst("^data:\\s*", "").trim();
            if (text.contains("GYING_QQ_TRANSFER_ERROR") || text.contains("❌")
                    || text.contains("跳过任务") && text.contains("网络异常")
                    || text.contains("好友已取消")
                    || text.contains("分享为空")
                    || text.contains("转存失败")
                    || text.contains("登录失败")
                    || text.contains("cookie无效")
                    || text.contains("不存在cookie必要参数")) {
                return trim("quark-auto-save run failed: " + text, 1000);
            }
        }
        return null;
    }

    private void ensureEnabled() {
        if (!resourceHubProperties.isDriveShareTransferEnabled("QUARK")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "夸克转存已关闭");
        }
        if (!resourceHubProperties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Resource Hub is disabled");
        }
    }

    private String sanitizePathSegment(String value) {
        String text = firstText(value, "unknown");
        return text.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    private String trimTrailingSlash(String value) {
        String result = value.trim();
        while (result.endsWith("/") && result.length() > 1) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private String firstText(String... values) {
        if (values == null) {
            return "unknown";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "unknown";
    }

    private void addError(QuarkTransferRunResult result, String message) {
        if (result.getErrors().size() < 10 && message != null && !message.isBlank()) {
            result.getErrors().add(trim(message, 500));
        }
    }

    private String trim(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }
}
