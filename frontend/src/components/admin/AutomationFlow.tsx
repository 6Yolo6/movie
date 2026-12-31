'use client';

import { type ReactNode, useEffect, useEffectEvent, useRef, useState } from 'react';
import { Alert, App, Checkbox, Empty, Input, Modal, Select, Skeleton } from 'antd';
import {
    CloudUploadOutlined, CommentOutlined, DownOutlined, PlaySquareOutlined, QqOutlined,
    RightOutlined, SearchOutlined, WeiboOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatDateTime } from '@/lib/formatters';
import type { EventRow, Read } from './AutomationOverviewPanel';
import MovieShortcuts from './MovieShortcuts';
import styles from './AutomationFlow.module.css';

const platforms = [
    { key: 'GYING', Icon: CloudUploadOutlined },
    { key: 'WEIBO', Icon: WeiboOutlined },
    { key: 'TIEBA', Icon: CommentOutlined },
    { key: 'QQ_CHANNEL', Icon: QqOutlined },
];

function destination(event: EventRow) {
    if (event.domain === 'SOCIAL_POST') return event.platform;
    if (event.domain === 'QQ_CHANNEL_POST') return 'QQ_CHANNEL';
    // A sourced link, a completed discovery or a healthy account alone does not prove publication.
    if (event.domain === 'RESOURCE_LINK' && event.source === 'GYING_PUBLISHED') return 'GYING';
}

export interface MovieOption {
    movieId: string;
    title: string;
    year?: number;
    season?: number;
}

export interface ChannelAction {
    platform: string;
    targetId?: number;
    targetName?: string;
    forum?: string;
    kind: 'SEND' | 'SEND_OWNED' | 'SYNC' | 'SYNC_ONCE' | 'RETRY' | 'REVIEW_TIEBA' | 'CHECK_TIEBA_LINK' | 'BLOCKED';
    resourceId?: number;
    provider?: string;
    logId?: number;
    reason?: string;
    version?: string;
}

interface FlowProps {
    recent: MovieOption[];
    request: Read;
    openTab: (tab: string) => void;
    refresh: () => void;
    movieId?: string;
    data?: { movieId: string; title?: string; events: EventRow[]; actions: ChannelAction[]; gyingSyncId?: string; gyingReceipt?: { resourceId?: number; verifiedAt?: string; provider?: string }; truncated: boolean };
    failed?: boolean;
    choose: (id: string) => void;
    onOpen: (event: EventRow) => void;
    badge: (status: string) => ReactNode;
}

export default function AutomationFlow({ recent, movieId, data, failed, choose, onOpen, badge, request, refresh, openTab }: FlowProps) {
    const { t } = useTranslation();
    const [search, setSearch] = useState('');
    const [expanded, setExpanded] = useState('');
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const query = search.trim();
    const { message } = App.useApp();
    const [matches, setMatches] = useState<{ term: string; rows: MovieOption[]; failed?: boolean }>();
    const [pending, setPending] = useState<ChannelAction>();
    const [busy, setBusy] = useState(false);
    const [forum, setForum] = useState('');
    const [reviewed, setReviewed] = useState(false);
    const [manualSync, setManualSync] = useState(false);
    const once = pending?.kind === 'SYNC_ONCE';
    const receipt = data?.gyingReceipt;
    const needsReview = pending?.kind === 'REVIEW_TIEBA';
    const checkingLink = pending?.kind === 'CHECK_TIEBA_LINK';
    const needsForum = pending?.platform === 'TIEBA' && !checkingLink;
    const canConfirm = (!needsForum || (!!pending?.forum && forum === pending.forum)) && (!needsReview || reviewed) && (!once || manualSync);
    const actionTitle = (action: ChannelAction) => {
        if (action.platform === 'GYING') return label('SYNC');
        if (['CHECK_TIEBA_LINK', 'REVIEW_TIEBA', 'SEND_OWNED'].includes(action.kind)) return label(action.kind);
        return label(action.platform === 'TIEBA' ? 'sendTieba' : action.platform === 'WEIBO' ? 'sendWeibo' : 'sendChannel');
    };
    const submitting = useRef(false);
    const [startedJob, setStartedJob] = useState<string>();
    const [finishedJob, setFinishedJob] = useState<string>();
    const syncId = startedJob || (data?.gyingSyncId !== finishedJob ? data?.gyingSyncId : undefined);
    const finishSync = useEffectEvent((id: string, status: string) => {
        setStartedJob(undefined);
        setFinishedJob(id);
        if (status === 'SYNCED') message.success(label('synced'));
        else message.warning(label(status === 'SHARED_RESOURCE' ? 'SHARED_RESOURCE' : 'verifySync'), 8);
        refresh();
    });
    // Resume the current film's read-only progress check after navigation or reload.
    useEffect(() => {
        if (!syncId) return;
        const controller = new AbortController();
        let timer: ReturnType<typeof setTimeout>;
        let failures = 0;
        const poll = async () => {
            try {
                const result = await request<{ status: string }>(
                    '/api/admin/automation/gying-sync/' + encodeURIComponent(syncId),
                    { signal: controller.signal, cache: 'no-store' });
                if (controller.signal.aborted) return;
                if (result.status !== 'SYNCING') return finishSync(syncId, result.status);
                failures = 0;
            } catch {
                if (controller.signal.aborted) return;
                if (++failures >= 3) return finishSync(syncId, 'UNKNOWN');
            }
            timer = setTimeout(poll, 2000);
        };
        void poll();
        return () => { controller.abort(); clearTimeout(timer); };
    }, [syncId, request]);
    useEffect(() => {
        if (!query || query.length > 128) return;
        const controller = new AbortController();
        const timer = setTimeout(() => {
            request<MovieOption[]>('/api/admin/automation/movies?q=' + encodeURIComponent(query),
                { signal: controller.signal, cache: 'no-store' }).then(rows => {
                if (!controller.signal.aborted) setMatches({ term: query, rows });
            }).catch(() => {
                if (!controller.signal.aborted) setMatches({ term: query, rows: [], failed: true });
            });
        }, 230);
        return () => { clearTimeout(timer); controller.abort(); };
    }, [query, request]);
    const found = query && matches?.term === query ? matches : undefined;
    const searching = !!query && query.length <= 128 && !found;
    const choices = query ? found?.rows || [] : recent;
    const options = choices.map(item => ({
        value: item.movieId, label: [item.title, item.year, item.season && 'S' + item.season, item.movieId].filter(Boolean).join(' · '),
    }));
    const execute = async () => {
        if (!pending || submitting.current || !movieId || !canConfirm) return;
        submitting.current = true;
        setBusy(true);
        let tracking = false;
        try {
            const result = await request<{ status: string; jobId?: string }>('/api/admin/automation/action', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ movieId, choice: pending, confirmed: true, confirmedForum: needsForum ? forum : null,
                    ...(once ? { confirmedManualSync: manualSync } : {}),
                    ...(needsReview ? { confirmedNotPosted: reviewed } : {}) }),
            });
            if (pending.platform === 'GYING' && result.status === 'SYNCING' && result.jobId) {
                setStartedJob(result.jobId);
                tracking = true;
            } else if (checkingLink) {
                if (result.status === 'CHECKED') message.success(label('tiebaLinkChecked'));
                else message.warning(label('tiebaCheckFailed'), 7);
            } else if (result.status === 'POSTED' || result.status === 'SYNCED') message.success(label(result.status === 'POSTED' ? 'sent' : 'synced'));
            else if (result.status === 'PREPARE_FAILED' && needsForum) message.error(label('tiebaPreparationFailed'), 7);
            else message.warning(label('verifyResult') + ' · ' + (result.status || 'UNKNOWN'), 7);
        } catch (error) {
            const detail = error instanceof Error ? error.message : '';
            message.warning(checkingLink ? label('tiebaCheckFailed') : needsForum && /^(贴吧记录|贴吧处于|无法核对贴吧)/.test(detail) ? detail : label('verifyResult'), 7);
        } finally {
            setBusy(false);
            setPending(undefined);
            submitting.current = false;
            if (!tracking) refresh();
        }
    };
    const rows = data?.events || [];
    const title = data?.title || recent.find(row => row.movieId === movieId)?.title;
    const open = (key: string) => setExpanded(expanded === key ? '' : key);
    const groups = platforms.map(platform => ({
        ...platform, events: rows.filter(row => destination(row) === platform.key),
        actions: (data?.actions || []).filter(action => action.platform === platform.key),
    }));
    const records = expanded === 'all' ? rows : groups.find(group => group.key === expanded)?.events;
    const toggle = (key: string) => expanded === key ? <DownOutlined /> : <RightOutlined />;

    return (
        <section className={styles.flow} aria-label={label('flow')}>
            <header className={styles.header}>
                <div>
                    <h3>{label('flow')}</h3>
                    <p>{label('flowScope')}</p>
                </div>
                <Select className={styles.select} prefix={<SearchOutlined />} aria-label={label('flowSelect')}
                    placeholder={label('flowSelect')} value={movieId} options={options} loading={searching} disabled={busy}
                    labelRender={({ value }) => [title, value].filter(Boolean).join(' · ')}
                    popupMatchSelectWidth
                    notFoundContent={searching ? t('loading') : found?.failed ? label('loadError') : label('noMatch')}
                    showSearch={{ filterOption: false, onSearch: setSearch }} onOpenChange={active => { if (!active) setSearch(''); }}
                    onChange={id => { if (choices.some(row => row.movieId === id)) choose(id); }} />
            </header>
            {failed || (data && data.movieId !== movieId) ? <Alert showIcon type="error" title={label('loadError')}
                action={<button type="button" onClick={refresh}>{t('retry')}</button>} />
                : !movieId ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={label('noMovies')} />
                : !data ? <Skeleton active paragraph={{ rows: 5 }} />
                : <>
                    <div className={styles.canvas}>
                        <div className={styles.film}>
                            <div className={styles.filmLabel}><PlaySquareOutlined /> {label('movie')}</div>
                            <h4>{title || movieId}</h4>
                            {title && <div className={styles.id}>{movieId}</div>}
                            <MovieShortcuts movieId={movieId} from="automation" />
                            <button type="button" disabled={!rows.length} aria-expanded={expanded === 'all'}
                                onClick={() => open('all')}>
                                {label('flowRecords')} <b>{rows.length}</b> {rows.length > 0 && toggle('all')}
                            </button>
                        </div>
                        <div className={styles.destinations}>
                            {groups.map(({ key, Icon, events, actions }) => {
                                const last = events[0];
                                const syncing = key === 'GYING' && !!syncId;
                                const verified = key === 'GYING' && receipt?.resourceId && receipt.verifiedAt;
                                const operations: ChannelAction[] = actions.length ? actions : [{
                                    platform: key, kind: 'BLOCKED', reason: key === 'GYING' ? 'loadError' : 'noTarget',
                                }];
                                const review = events.filter(row => row.failureCode || /FAIL|INVALID|UNKNOWN/.test(row.status)).length;
                                return (
                                    <div className={styles.branch} key={key} data-channel={key}>
                                        <button type="button" disabled={!last} className={styles.destination}
                                            data-platform={key} aria-expanded={expanded === key} onClick={() => open(key)}>
                                            <Icon className={styles.icon} aria-hidden />
                                            <b>{key === 'GYING' ? 'GYING' : label(key)}</b>
                                            <span className={styles.state}>
                                                {last ? <>
                                                    {key === 'GYING' && <span>{t('qqAutomationStatus.POSTED')} · {label('linkState')}</span>}
                                                    {badge(last.status)}
                                                    {review > 0 && events.length > 1 &&
                                                        <span className={styles.review}>{label('needsReview')} {review}</span>}
                                                </> : verified ? <span className={styles.verified}>{label('verifiedSync')}</span> : label('noEvidence')}
                                            </span>
                                            {last && <span className={styles.count}>{events.length} {toggle(key)}</span>}
                                        </button>
                                        <div className={styles.operations}>
                                            {syncing && <div className={styles.receipt} role="status">{label('syncProgress')}</div>}
                                            {verified && <div className={styles.receipt} data-gying-receipt>
                                                {last && label('verifiedSync') + ' · '}{receipt?.provider} #{receipt?.resourceId} · {formatDateTime(verified)}
                                            </div>}
                                            {operations.map(action => {
                                                const reason = action.reason;
                                                const blocked = action.kind === 'BLOCKED';
                                                const history = reason === 'CHECK_HISTORY' || reason === 'CHECK_LEGACY' || reason === 'QUEUE_BUSY';
                                                const context = [action.targetName, action.provider, action.resourceId && '#' + action.resourceId,
                                                    action.logId && label('log') + ' #' + action.logId, reason && label(reason),
                                                    action.kind === 'SYNC_ONCE' && label('manualOnly')].filter(Boolean).join(' · ');
                                                return <div className={styles.operation} key={action.targetId || key}>
                                                    <div className={styles.context}>
                                                        <span>{context}</span>
                                                        {blocked && reason !== 'ALREADY_SENT' && (reason === 'NO_SHARE' ?
                                                            <a href={'/admin/resource-hub?review=discoveries&movieId=' + encodeURIComponent(movieId)}>
                                                                {label('reviewShares')}</a> : key === 'GYING' ?
                                                            <a href="/admin/gying-source">{label('gyingLink')}</a> :
                                                            <button type="button" onClick={() => openTab(reason === 'CHECK_LEGACY' ? 'channel' : 'social')}>
                                                                {label(history ? 'viewLog' : reason === 'noTarget' ? 'setupTarget' : 'configure')}
                                                            </button>)}
                                                    </div>
                                                    <button type="button" className={styles.execute} data-operation={action.kind}
                                                        disabled={busy || blocked || syncing} title={context}
                                                        onClick={() => { setManualSync(false); setReviewed(false); setForum(''); setPending(action); }}>
                                                        {syncing ? label('syncing') : actionTitle(action)}
                                                    </button>
                                                </div>;
                                            })}
                                        </div>
                                    </div>
                                );
                            })}
                        </div>
                    </div>
                    {data.truncated && <p role="note">{label('flowLimit')}</p>}
                    {records && <div className={styles.records}>
                        {records.map(row => (
                            <button type="button" key={row.domain + row.recordId} onClick={() => onOpen(row)}
                                data-flow-record={row.domain + '/' + row.recordId}>
                                <span>{label(row.domain)} #{row.recordId}</span>
                                {badge(row.status)}
                                <span>{[row.platform, row.provider, row.taskType, row.resourceLinkId && label('link') +
                                    ' #' + row.resourceLinkId, row.targetId && label('target') + ' #' + row.targetId]
                                    .filter(Boolean).join(' · ')}</span>
                                <time>{formatDateTime(row.eventAt)}</time>
                                <RightOutlined />
                            </button>
                        ))}
                    </div>}
                </>}
            <Modal open={!!pending} title={pending && actionTitle(pending)} onOk={execute} confirmLoading={busy}
                okText={label('confirmAction')} cancelText={t('cancel')} maskClosable={false} closable={!busy}
                cancelButtonProps={{ disabled: busy }} onCancel={() => { if (!busy) setPending(undefined); }}
                okButtonProps={{ disabled: !canConfirm }}>
                {pending && <div style={{ display: 'grid', gap: 12, overflowWrap: 'anywhere' }}>
                    <strong>{title} · {movieId}</strong>
                    <div>{[label(pending.platform), pending.targetName, pending.provider, label('link') + ' #' + pending.resourceId,
                        pending.logId && label('log') + ' #' + pending.logId].filter(Boolean).join(' · ')}</div>
                    <Alert showIcon type={checkingLink ? 'info' : 'warning'}
                        title={label(checkingLink ? 'confirmTiebaCheck' : pending.platform === 'GYING' ? 'confirmSync' : 'confirmSend')} />
                    {once && <Checkbox checked={manualSync} onChange={event => setManualSync(event.target.checked)}>
                        {label('manualSyncConfirm')}
                    </Checkbox>}
                    {needsReview && <Checkbox checked={reviewed} onChange={event => setReviewed(event.target.checked)}>
                        {label('tiebaReviewed')}
                    </Checkbox>}
                    {needsForum && pending.forum && <label>{label('confirmForum')} · {pending.forum}
                        <Input value={forum} onChange={event => setForum(event.target.value)} />
                    </label>}
                </div>}
            </Modal>
        </section>
    );
}
