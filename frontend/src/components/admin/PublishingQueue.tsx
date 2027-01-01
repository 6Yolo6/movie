'use client';

import { useRef, useState } from 'react';
import { Alert, App, Button, Input, Modal } from 'antd';
import { useTranslation } from 'react-i18next';
import {
    canDiscardTiebaDraft, canReviewTiebaDraft, type PublishingControls, type PublishingQueueItem, type QueueOperation,
} from '@/lib/socialPublishing';
import type { Read } from './AutomationOverviewPanel';
import FlowActionDialog from './FlowActionDialog';

export function queueAdvice(item: PublishingQueueItem) {
    if (['PREPARING', 'PUBLISHING'].includes(item.status)) return 'queueWaiting';
    if (item.needsReview !== false || item.status === 'UNKNOWN') return 'queueReview';
    if (item.status === 'PREPARE_FAILED') return 'queuePreparationFailed';
    if (item.status === 'PENDING') return 'queuePending';
    return 'queueReview';
}

interface ActionsProps {
    item: PublishingQueueItem;
    review: PublishingControls['review'];
    hideRetry?: boolean;
}

export function TiebaDraftActions({ item, review, hideRetry }: ActionsProps) {
    const { t } = useTranslation();
    return <>
        {!hideRetry && canReviewTiebaDraft(item) && <Button size="small" type="link" data-retry-draft={item.logId}
            onClick={() => review({ item, intent: 'retry' })}>
            {t(item.status === 'PENDING' ? 'automation.resumeTieba' : 'automation.retryTieba')}
        </Button>}
        {canDiscardTiebaDraft(item) && <Button size="small" type="link" danger data-discard-draft={item.logId}
            onClick={() => review({ item, intent: 'discard' })}>
            {t('automation.discardTieba')}
        </Button>}
    </>;
}

interface QueueDialogProps {
    operation: QueueOperation;
    request: Read;
    onCancel: () => void;
    onFinish: () => void;
}

export function QueueDialog({ operation, request, onCancel, onFinish }: QueueDialogProps) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const [busy, setBusy] = useState(false);
    const submitting = useRef(false);
    const [forum, setForum] = useState('');
    const { item, intent } = operation;
    if (intent === 'retry') return <FlowActionDialog selection={{ queue: item }} request={request}
        onFinish={onFinish} onCancel={onCancel} />;

    const canConfirm = canDiscardTiebaDraft(item) && item.forum === forum;
    const discard = async () => {
        if (!canConfirm || submitting.current) return;
        submitting.current = true;
        setBusy(true);
        try {
            const result = await request<{ status: string; logId: number }>(
                '/api/admin/social-publishing/logs/' + item.logId + '/discard-tieba-draft', {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ targetId: item.targetId, movieId: item.movieId, resourceId: item.resourceId,
                        version: item.version, confirmedForum: forum, confirmedDiscard: true }),
                });
            if (result.status === 'FAILED' && result.logId === item.logId) message.success(t('automation.draftDiscarded'));
            else message.warning(t('automation.discardUnconfirmed'), 7);
        } catch {
            message.warning(t('automation.discardUnconfirmed'), 7);
        } finally {
            onFinish();
        }
    };

    return <Modal open title={t('automation.discardTieba')} onOk={discard} confirmLoading={busy}
        okText={t('automation.confirmDiscard')} cancelText={t('cancel')} maskClosable={false} closable={!busy}
        okButtonProps={{ danger: true, disabled: !canConfirm }} cancelButtonProps={{ disabled: busy }}
        onCancel={() => { if (!busy) onCancel(); }}>
        <div className="grid gap-3 [overflow-wrap:anywhere]">
            <strong>{[item.title, item.movieId].filter(Boolean).join(' · ')}</strong>
            <div>{item.forum} · {t('automation.target')} #{item.targetId} · {t('automation.log')} #{item.logId} · {t('automation.link')} #{item.resourceId}</div>
            <Alert type="warning" showIcon title={t('automation.discardTiebaHelp')} />
            <label>{t('automation.confirmForum')} · {item.forum}
                <Input value={forum} onChange={event => setForum(event.target.value)} autoComplete="off" />
            </label>
        </div>
    </Modal>;
}
