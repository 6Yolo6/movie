'use client';

import { type ReactNode, useEffect, useEffectEvent, useState } from 'react';
import { App, Empty, Select, Skeleton } from 'antd';
import {
    CloudUploadOutlined, CommentOutlined, DownOutlined, PlaySquareOutlined, QqOutlined,
    RightOutlined, SearchOutlined, WeiboOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatDateTime } from '@/lib/formatters';
import { tiebaResolution, type PublishingControls, type PublishingQueueItem } from '@/lib/socialPublishing';
import FlowActionDialog, { actionTitleKey, useFlowAction } from './FlowActionDialog';
import { queueAdvice, TiebaDraftActions } from './PublishingQueue';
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

export function tiebaEventResolution(row: EventRow) {
    if (row.domain === 'SOCIAL_POST' && row.platform === 'TIEBA' && row.postedAt == null && row.externalUrl == null) {
        return tiebaResolution(row.status, row.retryBlockedReason);
    }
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
    shareReason?: 'NO_SHARE';
    queue?: PublishingQueueItem;
    version?: string;
}

interface FlowProps {
    recent: MovieOption[];
    request: Read;
    openTab: (tab: string) => void;
    publishing: PublishingControls;
    refresh: () => void;
    movieId?: string;
    data?: { movieId: string; title?: string; events: EventRow[]; actions: ChannelAction[]; gyingSyncId?: string; gyingReceipt?: { resourceId?: number; verifiedAt?: string; provider?: string }; truncated: boolean };
    readError?: ReactNode;
    choose: (id: string) => void;
    onOpen: (event: EventRow) => void;
    badge: (row: EventRow) => ReactNode;
}

function shareIssue(action: ChannelAction) {
    return action.reason === 'NO_SHARE' ? action.reason : action.shareReason;
}

interface OperationProps extends Pick<FlowProps, 'openTab' | 'publishing'> {
    action: ChannelAction;
    manualShare: boolean;
    busy: boolean;
    syncing: boolean;
    onSelect: () => void;
}

function ChannelOperation({ action, manualShare, busy, syncing, onSelect, publishing, openTab }: OperationProps) {
    const { t } = useTranslation();
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const { reason, platform, targetId, forum, targetName } = action;
    const blocked = action.kind === 'BLOCKED';
    const queue = action.queue?.targetId === targetId ? action.queue : undefined;
    const resolution = blocked && queue && platform === 'TIEBA' && queue.resolution === reason
        ? tiebaResolution(queue.status, reason) : undefined;
    const showHistory = reason === 'CHECK_HISTORY' || reason === 'QUEUE_BUSY';
    const showSettings = blocked && !queue && !showHistory && !shareIssue(action) && reason !== 'ALREADY_SENT';
    const context = [targetName, forum !== targetName && forum, targetId && label('target') + ' #' + targetId,
        action.provider, action.resourceId && '#' + action.resourceId, manualShare && t('resourceManualTrusted'),
        !queue && action.logId && label('log') + ' #' + action.logId,
        reason && !resolution && reason !== shareIssue(action) && label(reason), action.kind === 'SYNC_ONCE' && label('manualOnly')]
        .filter(Boolean).join(' · ');
    return <div className={styles.operation} data-target-id={targetId}>
        <div className={styles.context}>
            {context && <span>{context}</span>}
            {queue && <div className={styles.queue} data-queue-log={queue.logId} data-resolution={resolution}>
                <strong>{label('log')} #{queue.logId} · {queue.title || queue.movieId}</strong>
                {resolution ? <span><b>{label(resolution)}</b> · <span>{label('tiebaClosed')}</span></span>
                    : <span>{t('socialPublishingStatus.' + queue.status, { defaultValue: queue.status })} · {label(queueAdvice(queue))}</span>}
                <div className={styles.links}>
                    <button type="button" onClick={() => publishing.showLogs({ platform, targetId, logId: queue.logId })}>
                        {label('viewLog')}
                    </button>
                    {!resolution && platform === 'TIEBA' && queue.forum === forum && <TiebaDraftActions item={queue}
                        publishing={publishing} hideRetry={!blocked || reason !== 'QUEUE_BUSY'} />}
                </div>
            </div>}
            {!queue && showHistory && <button type="button" onClick={() => publishing.showLogs({ platform, targetId,
                queue: reason === 'QUEUE_BUSY' })}>{label('viewLog')}</button>}
            {showSettings && (platform === 'GYING' ? <a href="/admin/gying-source">{label('gyingLink')}</a> :
                <button type="button" onClick={() => openTab(reason === 'CHECK_LEGACY' ? 'channel' : 'social')}>
                    {label(reason === 'CHECK_LEGACY' ? 'viewLog' : reason === 'noTarget' ? 'setupTarget' : 'configure')}
                </button>)}
        </div>
        {!resolution && <button type="button" className={styles.execute} data-operation={action.kind}
            disabled={busy || blocked} title={context} onClick={onSelect}>
            {label(syncing ? 'syncing' : actionTitleKey(action))}
            {platform === 'TIEBA' && forum && !blocked && ' · ' + forum}
        </button>}
    </div>;
}

export default function AutomationFlow({ recent, movieId, data, readError, choose, onOpen, badge, request, refresh, openTab, publishing }: FlowProps) {
    const { t } = useTranslation();
    const [search, setSearch] = useState('');
    const [expanded, setExpanded] = useState('');
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const query = search.trim();
    const { message } = App.useApp();
    const [matches, setMatches] = useState<{ term: string; rows: MovieOption[]; failed?: boolean }>();
    const [pending, setPending] = useState<ChannelAction>();
    const busy = !!pending || publishing.busy;
    const runAction = useFlowAction(request);
    const selectAction = (action: ChannelAction) => {
        if (action.platform !== 'TIEBA') {
            setPending(action);
            return;
        }
        if (!movieId) return;
        publishing.runTieba(async () => {
            await runAction(movieId, action);
            refresh();
        });
    };
    const receipt = data?.gyingReceipt;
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
    const rows = data?.events || [];
    // Only annotate a server-selected share when its matching link is present in this film's history.
    const manualShares = new Set(rows.filter(row => row.domain === 'RESOURCE_LINK' && row.movieId === movieId
        && row.source === 'ADMIN_MANUAL' && row.resourceType === 'DISK' && row.resourceStatus === 'ACTIVE'
        && row.status === 'NORMAL' && !row.failureCode).map(row => row.recordId));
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
            {readError || (!movieId ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={label('noMovies')} />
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
                                const shareReason = operations.map(shareIssue).find(Boolean);
                                const review = events.filter(row => !tiebaEventResolution(row)
                                    && (row.failureCode || /FAIL|INVALID|UNKNOWN/.test(row.status))).length;
                                return (
                                    <div className={styles.branch} key={key} data-channel={key}>
                                        <button type="button" disabled={!last} className={styles.destination}
                                            data-platform={key} aria-expanded={expanded === key} onClick={() => open(key)}>
                                            <Icon className={styles.icon} aria-hidden />
                                            <b>{key === 'GYING' ? 'GYING' : label(key)}</b>
                                            <span className={styles.state}>
                                                {last ? <>
                                                    {key === 'GYING' && <span>{t('qqAutomationStatus.POSTED')} · {label('linkState')}</span>}
                                                    {badge(last)}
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
                                            {shareReason && <div className={styles.shareIssue}>
                                                <span>{label(shareReason)}</span>
                                                <div className={styles.links}>
                                                    <a href={'/admin/resource-hub?tab=manual&movieId=' + encodeURIComponent(movieId)}>
                                                        {label('findShares')}</a>
                                                    <a href={'/admin/resource-hub?tab=discoveries&movieId=' + encodeURIComponent(movieId)}>
                                                        {label('reviewShares')}</a>
                                                </div>
                                            </div>}
                                            {operations.map(action => <ChannelOperation key={action.targetId || key}
                                                action={action} busy={busy || syncing} syncing={syncing} openTab={openTab}
                                                manualShare={action.kind !== 'BLOCKED' && action.kind !== 'CHECK_TIEBA_LINK'
                                                    && !!action.resourceId && manualShares.has(action.resourceId)}
                                                publishing={publishing} onSelect={() => selectAction(action)} />)}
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
                                {badge(row)}
                                <span>{[row.platform, row.provider, row.taskType, row.resourceLinkId && label('link') +
                                    ' #' + row.resourceLinkId, row.targetId && label('target') + ' #' + row.targetId]
                                    .filter(Boolean).join(' · ')}</span>
                                <time>{formatDateTime(row.eventAt)}</time>
                                <RightOutlined />
                            </button>
                        ))}
                    </div>}
                </>)}
            {pending && movieId && <FlowActionDialog selection={{ movieId, title, action: pending }} request={request}
                onCancel={() => setPending(undefined)} onFinish={jobId => {
                    setPending(undefined);
                    if (jobId) setStartedJob(jobId);
                    else refresh();
                }} />}
        </section>
    );
}
