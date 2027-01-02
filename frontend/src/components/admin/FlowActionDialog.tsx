'use client';

import { useRef, useState } from 'react';
import { Alert, App, Checkbox, Modal } from 'antd';
import { useTranslation } from 'react-i18next';
import { isTiebaShareBlocked } from '@/lib/socialPublishing';
import type { ChannelAction } from './AutomationFlow';
import type { Read } from './AutomationOverviewPanel';

type Selection = { movieId: string; title?: string; action: ChannelAction };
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

export function useFlowAction(request: Read) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const label = (key: string) => t('automation.' + key, { defaultValue: key });

    return async (movieId: string, pending: ChannelAction, manualSync = false) => {
        const needsReview = pending.kind === 'REVIEW_TIEBA';
        const checkingLink = pending.kind === 'CHECK_TIEBA_LINK';
        const needsForum = pending.platform === 'TIEBA' && !checkingLink;
        const once = pending.kind === 'SYNC_ONCE';
        if (!movieId || pending.kind === 'BLOCKED' || pending.reason || !pending.resourceId
            || (needsForum && !pending.forum?.trim()) || (once && !manualSync)) return;
        try {
            const result = await request<{ status: string; jobId?: string }>('/api/admin/automation/action', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ movieId, choice: pending, confirmed: true, confirmedForum: needsForum ? pending.forum : null,
                    ...(once ? { confirmedManualSync: manualSync } : {}),
                    ...(needsReview ? { confirmedNotPosted: true } : {}) }),
            });
            if (pending.platform === 'GYING' && result.status === 'SYNCING' && result.jobId) {
                return result.jobId;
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
        }
    };
}

export default function FlowActionDialog({ selection, request, onCancel, onFinish }: Props) {
    const { t } = useTranslation();
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const runAction = useFlowAction(request);
    const [busy, setBusy] = useState(false);
    const submitting = useRef(false);
    const [manualSync, setManualSync] = useState(false);
    const { movieId, title, action } = selection;
    const once = action.kind === 'SYNC_ONCE';
    const canConfirm = action.platform !== 'TIEBA' && action.kind !== 'BLOCKED' && !action.reason
        && !!action.resourceId && (!once || manualSync);
    const execute = async () => {
        if (submitting.current || !movieId || !canConfirm) return;
        submitting.current = true;
        setBusy(true);
        onFinish(await runAction(movieId, action, manualSync));
    };

    return (
        <Modal open title={label(actionTitleKey(action))} onOk={execute} confirmLoading={busy}
            okText={label('confirmAction')} cancelText={t('cancel')} maskClosable={false} closable={!busy}
            cancelButtonProps={{ disabled: busy }} onCancel={() => { if (!busy) onCancel(); }}
            okButtonProps={{ disabled: !canConfirm }}>
            <div className="grid gap-3 [overflow-wrap:anywhere]">
                <strong>{[title, movieId].filter(Boolean).join(' · ')}</strong>
                <div>{[label(action.platform), action.targetName, action.targetId && label('target') + ' #' + action.targetId,
                    action.provider, label('link') + ' #' + action.resourceId,
                    action.logId && label('log') + ' #' + action.logId].filter(Boolean).join(' · ')}</div>
                <Alert showIcon type="warning" title={label(action.platform === 'GYING' ? 'confirmSync' : 'confirmSend')} />
                {once && <Checkbox checked={manualSync} onChange={event => setManualSync(event.target.checked)}>
                    {label('manualSyncConfirm')}
                </Checkbox>}
            </div>
        </Modal>
    );
}
