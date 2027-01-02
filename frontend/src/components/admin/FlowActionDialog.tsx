'use client';

import { useEffect, useRef, useState } from 'react';
import { Alert, App, Checkbox, Input, Modal, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { canReviewTiebaDraft, isTiebaShareBlocked, type PublishingQueueItem } from '@/lib/socialPublishing';
import type { ChannelAction } from './AutomationFlow';
import type { Read } from './AutomationOverviewPanel';

type Selection = { movieId: string; title?: string; action: ChannelAction } | { queue: PublishingQueueItem };
interface Props {
    selection: Selection;
    request: Read;
    onCancel: () => void;
    onFinish: (jobId?: string) => void;
}

export function actionTitleKey(action: ChannelAction) {
    if (action.platform === 'GYING') return 'SYNC';
    if (['CHECK_TIEBA_LINK', 'REVIEW_TIEBA', 'SEND_OWNED'].includes(action.kind)) return action.kind;
    if (action.platform === 'TIEBA') return action.kind === 'RETRY' ? 'retryTieba' : 'sendTieba';
    return action.platform === 'WEIBO' ? 'sendWeibo' : 'sendChannel';
}

// A queue entry may refer to another film. Only use that film's fresh, exact operation.
async function readOriginalAction(item: PublishingQueueItem, request: Read, signal: AbortSignal) {
    const flow = await request<{ movieId: string; actions: ChannelAction[] }>(
        '/api/admin/automation/flow?movieId=' + encodeURIComponent(item.movieId), { signal, cache: 'no-store' });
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

export default function FlowActionDialog({ selection, request, onCancel, onFinish }: Props) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const [busy, setBusy] = useState(false);
    const submitting = useRef(false);
    const [forum, setForum] = useState('');
    const [reviewed, setReviewed] = useState(false);
    const [manualSync, setManualSync] = useState(false);
    const [original, setOriginal] = useState<ChannelAction | null>();
    const item = 'queue' in selection ? selection.queue : undefined;
    const { movieId, title } = 'queue' in selection ? selection.queue : selection;
    const pending = 'queue' in selection ? original : selection.action;
    useEffect(() => {
        if (!item) return;
        const controller = new AbortController();
        readOriginalAction(item, request, controller.signal).then(action => {
            if (!controller.signal.aborted) setOriginal(action);
        }).catch(() => { if (!controller.signal.aborted) setOriginal(null); });
        return () => controller.abort();
    }, [item, request]);

    const needsReview = pending?.kind === 'REVIEW_TIEBA';
    const checkingLink = pending?.kind === 'CHECK_TIEBA_LINK';
    const needsForum = pending?.platform === 'TIEBA' && !checkingLink;
    const confirmation = pending?.platform === 'TIEBA'
        ? (checkingLink ? 'confirmTiebaCheck' : 'confirmTiebaSend')
        : (pending?.platform === 'GYING' ? 'confirmSync' : 'confirmSend');
    const once = pending?.kind === 'SYNC_ONCE';
    const canConfirm = pending && pending.kind !== 'BLOCKED' && !pending.reason && !!pending.resourceId
        && (!needsForum || (!!pending.forum && forum === pending.forum)) && (!needsReview || reviewed) && (!once || manualSync);
    const execute = async () => {
        if (!pending || submitting.current || !movieId || !canConfirm) return;
        submitting.current = true;
        setBusy(true);
        let tracking: string | undefined;
        try {
            const result = await request<{ status: string; jobId?: string }>('/api/admin/automation/action', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ movieId, choice: pending, confirmed: true, confirmedForum: needsForum ? forum : null,
                    ...(once ? { confirmedManualSync: manualSync } : {}),
                    ...(needsReview ? { confirmedNotPosted: reviewed } : {}) }),
            });
            if (pending.platform === 'GYING' && result.status === 'SYNCING' && result.jobId) {
                tracking = result.jobId;
            } else if (checkingLink) {
                if (result.status === 'CHECKED') message.success(label('tiebaLinkChecked'));
                else message.warning(label('tiebaCheckFailed'), 7);
            } else if (needsForum && isTiebaShareBlocked(result.status)) {
                const reason = label(result.status);
                message.warning(needsReview ? reason + ' ' + label('tiebaReviewOpen') : reason, 7);
            } else if (result.status === 'POSTED' || result.status === 'SYNCED') message.success(label(result.status === 'POSTED' ? 'sent' : 'synced'));
            else if (result.status === 'PREPARE_FAILED' && needsForum) message.error(label('tiebaPreparationFailed'), 7);
            else message.warning(label('verifyResult') + ' · ' + (result.status || 'UNKNOWN'), 7);
        } catch (error) {
            const detail = error instanceof Error ? error.message : '';
            message.warning(checkingLink ? label('tiebaCheckFailed') : needsForum && /^(贴吧记录|贴吧处于|无法核对贴吧)/.test(detail) ? detail : label('verifyResult'), 7);
        } finally {
            onFinish(tracking);
        }
    };

    return (
        <Modal open title={label(pending ? actionTitleKey(pending) : 'retryTieba')} onOk={execute} confirmLoading={busy}
            okText={label('confirmAction')} cancelText={t('cancel')} maskClosable={false} closable={!busy}
            cancelButtonProps={{ disabled: busy }} onCancel={() => { if (!busy) onCancel(); }}
            okButtonProps={{ disabled: !canConfirm }}>
            <div className="grid gap-3 [overflow-wrap:anywhere]">
                <strong>{[title, movieId].filter(Boolean).join(' · ')}</strong>
                {pending === undefined && <Skeleton active paragraph={{ rows: 2 }} />}
                {pending === null && <Alert type="warning" showIcon title={label('queueChanged')} />}
                {pending && <>
                    <div>{[label(pending.platform), pending.targetName, pending.targetId && label('target') + ' #' + pending.targetId,
                        pending.provider, label('link') + ' #' + pending.resourceId,
                        pending.logId && label('log') + ' #' + pending.logId].filter(Boolean).join(' · ')}</div>
                    <Alert showIcon type={checkingLink ? 'info' : 'warning'} title={label(confirmation)} />
                    {once && <Checkbox checked={manualSync} onChange={event => setManualSync(event.target.checked)}>
                        {label('manualSyncConfirm')}
                    </Checkbox>}
                    {needsReview && <Checkbox checked={reviewed} onChange={event => setReviewed(event.target.checked)}>
                        {label('tiebaReviewed')}
                    </Checkbox>}
                    {needsForum && pending.forum && <label>{label('confirmForum')} · {pending.forum}
                        <Input value={forum} onChange={event => setForum(event.target.value)} autoComplete="off" />
                    </label>}
                </>}
            </div>
        </Modal>
    );
}
