'use client';

import { App, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import {
    canDiscardTiebaDraft, canReviewTiebaDraft, type PublishingControls, type PublishingQueueItem, type QueueOperation,
} from '@/lib/socialPublishing';
import type { Read } from './AutomationOverviewPanel';
import { useFlowAction } from './FlowActionDialog';
import type { ChannelAction } from './AutomationFlow';

export function queueAdvice(item: PublishingQueueItem) {
    if (['PREPARING', 'PUBLISHING'].includes(item.status)) return 'queueWaiting';
    if (item.needsReview !== false || item.status === 'UNKNOWN') return 'queueReview';
    if (item.status === 'PREPARE_FAILED') return 'queuePreparationFailed';
    if (item.status === 'PENDING') return 'queuePending';
    return 'queueReview';
}

interface ActionsProps {
    item: PublishingQueueItem;
    publishing: PublishingControls;
    hideRetry?: boolean;
}

export function TiebaDraftActions({ item, publishing, hideRetry }: ActionsProps) {
    const { t } = useTranslation();
    return <>
        {!hideRetry && canReviewTiebaDraft(item) && <Button size="small" type="link" style={{ maxWidth: '100%', whiteSpace: 'normal', height: 'auto' }} data-retry-draft={item.logId}
            disabled={publishing.busy} onClick={() => publishing.review({ item, intent: 'retry' })}>
            {t(item.status === 'PENDING' ? 'automation.resumeTieba' : 'automation.retryTieba')} · {item.forum}
        </Button>}
        {canDiscardTiebaDraft(item) && <Button size="small" type="link" style={{ maxWidth: '100%', whiteSpace: 'normal', height: 'auto' }} danger data-discard-draft={item.logId}
            disabled={publishing.busy} onClick={() => publishing.review({ item, intent: 'discard' })}>
            {t('automation.discardTieba')} · {item.forum}
        </Button>}
    </>;
}

// A queue entry may refer to another film. Only use that film's fresh, exact operation.
async function readOriginalAction(item: PublishingQueueItem, request: Read) {
    const flow = await request<{ movieId: string; actions: ChannelAction[] }>(
        '/api/admin/automation/flow?movieId=' + encodeURIComponent(item.movieId), { cache: 'no-store' });
    if (flow.movieId !== item.movieId || !canReviewTiebaDraft(item)) return null;
    const match = flow.actions.find(choice => choice.platform === 'TIEBA' && choice.targetId === item.targetId
        && choice.logId === item.logId && choice.resourceId === item.resourceId && choice.forum === item.forum);
    if (!match || match.reason || !match.version || !['RETRY', 'CHECK_TIEBA_LINK'].includes(match.kind)) return null;
    const current = match.queue;
    if (!current || !canReviewTiebaDraft(current) || current.status !== item.status || current.version !== item.version
        || current.targetId !== item.targetId || current.logId !== item.logId || current.movieId !== item.movieId
        || current.resourceId !== item.resourceId || current.forum !== item.forum) return null;
    return match;
}

export function useQueueOperation(request: Read) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const runAction = useFlowAction(request);

    return async ({ item, intent }: QueueOperation) => {
        if (intent === 'retry') {
            const action = await readOriginalAction(item, request).catch(() => null);
            if (!action) {
                message.warning(t('automation.queueChanged'));
                return;
            }
            await runAction(item.movieId, action);
            return;
        }
        if (!canDiscardTiebaDraft(item)) return;
        try {
            const result = await request<{ status: string; logId: number }>(
                '/api/admin/social-publishing/logs/' + item.logId + '/discard-tieba-draft', {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ targetId: item.targetId, movieId: item.movieId, resourceId: item.resourceId,
                        version: item.version, confirmedForum: item.forum, confirmedDiscard: true }),
                });
            if (result.status === 'FAILED' && result.logId === item.logId) message.success(t('automation.draftDiscarded'));
            else message.warning(t('automation.discardUnconfirmed'), 7);
        } catch {
            message.warning(t('automation.discardUnconfirmed'), 7);
        }
    };
}
