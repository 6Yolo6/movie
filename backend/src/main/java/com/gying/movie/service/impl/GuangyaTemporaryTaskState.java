package com.gying.movie.service.impl;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;

/** A QQ-only durable scope. OAuth and share access tokens never enter this payload. */
@Data
public class GuangyaTemporaryTaskState {
    private int version = 1;
    private long revision;
    private String movieId;
    private Long sourceDiscoveryId;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String materialDigest;
    private String sourceUrl;
    private String sourceUrlHash;
    private String sourceCode;
    private String sourceShareId;
    private String requestHash;
    private String scopeKey;
    private String accountId;
    private String deviceId;
    private String parentId;
    private String directoryName;
    private String directoryId;
    private String resourceName;
    private String phase = "NEW";
    private String leaseOwner;
    private long leaseUntil;
    private List<String> sourceRootIds = new ArrayList<>();
    private List<ExpectedFile> expectedFiles = new ArrayList<>();
    private String sourceInventoryHash;
    private List<String> ownedRootIds = new ArrayList<>();
    private boolean directoryIntent;
    private boolean transferIntent;
    private String transferTaskId;
    private boolean shareIntent;
    private long shareIntentAt;
    private String shareTitle;
    private String shareTaskId;
    private String shareResponseId;
    private String shareId;
    private String shareRecordId;
    private String shareUrl;
    private String shareUrlHash;
    private String shareCode;
    private long shareConfirmedAt;
    private long deleteAfter;
    private long orphanDeleteAfter;
    private boolean cancelIntent;
    private boolean shareCancelled;
    private boolean trashIntent;
    private String trashTaskId;
    private boolean trashed;
    private String failureCode;

    public record ExpectedFile(String path, long size, boolean directory, String hash) { }
    @Override public String toString() { return "GuangyaTemporaryTaskState[scope-only, redacted]"; }
}
