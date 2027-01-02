export const SOCIAL_POST_STATUSES = [
    'PENDING', 'PREPARING', 'PUBLISHING', 'POSTED', 'PREPARE_FAILED', 'UNKNOWN', 'FAILED',
] as const;

export function isTiebaShareBlocked(status: string): boolean {
    return status === 'SHARE_UNAVAILABLE' || status === 'SHARE_CHECK_FAILED';
}

export function canRetrySocialPost(status?: string): boolean {
    // Legacy FAILED may represent a lost acknowledgement after an actual publication.
    return status === 'PENDING' || status === 'PREPARE_FAILED';
}

export function socialPostStatusColor(status?: string): string {
    switch (status) {
        case 'POSTED': return 'green';
        case 'PENDING': return 'blue';
        case 'PREPARING':
        case 'PUBLISHING': return 'processing';
        case 'PREPARE_FAILED': return 'red';
        default: return 'orange';
    }
}

export interface SocialPublishTarget {
    id: number;
    platform: 'QQ_CHANNEL' | 'WEIBO' | 'TIEBA';
    accountKey: string;
    name: string;
    targetRef?: string;
    channelRef?: string;
    enabled: boolean;
    autoPostEnabled: boolean;
    scheduleTime: string;
    postsPerRun: number;
    postIntervalSeconds: number;
    template?: string;
    lastAutoRunAt?: string;
}

export interface PublishingQueueItem {
    logId: number;
    targetId: number;
    movieId: string;
    title?: string;
    resourceId: number;
    forum?: string;
    status: string;
    resolution?: 'TIEBA_NOT_POSTED' | 'TIEBA_DRAFT_DISCARDED' | null;
    needsReview: boolean;
    discardable: boolean;
    version?: string;
}

// FAILED also covers unresolved publications. Only the server can identify a closed record.
export function tiebaResolution(status: string, reason?: string | null) {
    if (status === 'FAILED' && (reason === 'TIEBA_NOT_POSTED' || reason === 'TIEBA_DRAFT_DISCARDED')) return reason;
}

export function canReviewTiebaDraft(item: PublishingQueueItem) {
    return !item.resolution && item.needsReview === false && canRetrySocialPost(item.status) && !!item.movieId?.trim() && !!item.forum?.trim()
        && [item.targetId, item.logId, item.resourceId].every(id => Number.isSafeInteger(id) && id > 0);
}

export function canDiscardTiebaDraft(item: PublishingQueueItem) {
    return canReviewTiebaDraft(item) && item.status === 'PREPARE_FAILED' && item.discardable === true && !!item.version?.trim();
}

export interface SocialLogFilter {
    platform?: string;
    targetId?: number;
    logId?: number;
    status?: string;
    queue?: boolean;
}

export type QueueOperation = { item: PublishingQueueItem; intent: 'retry' | 'discard' };

export interface PublishingControls {
    busy: boolean;
    runTieba: (operation: () => Promise<void>) => void;
    showLogs: (filters: SocialLogFilter) => void;
    review: (operation: QueueOperation) => void;
}

export interface SocialPostLog {
    id: number;
    targetId: number;
    platform: 'QQ_CHANNEL' | 'WEIBO' | 'TIEBA';
    resourceLinkId: number;
    movieId: string;
    title?: string;
    status: string;
    queue?: PublishingQueueItem;
    externalUrl?: string;
    errorMessage?: string;
    postedAt?: string;
    createdAt?: string;
}

export function tiebaDraftForLog(log: SocialPostLog) {
    const item = log.queue;
    if (log.platform !== 'TIEBA' || !item || log.externalUrl != null || log.postedAt != null) return;
    if (log.id !== item.logId || log.targetId !== item.targetId || log.movieId !== item.movieId
        || log.resourceLinkId !== item.resourceId || log.status !== item.status) return;
    return item;
}
