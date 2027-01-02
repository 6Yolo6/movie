'use client';

import { useEffect, useReducer, useRef, useState } from 'react';
import { Alert, Button, Card, Descriptions, Drawer, Empty, Flex, Grid, List, Select, Skeleton, Space, Tag, Timeline, Typography } from 'antd';
import { ArrowRightOutlined, LinkOutlined } from '@ant-design/icons';
import { useSearchParams } from 'next/navigation';
import { readMovieId } from './MovieShortcuts';
import { useTranslation } from 'react-i18next';
import { ApiError, timedReadSignal } from '@/lib/api';
import type { PublishingControls } from '@/lib/socialPublishing';
import { formatDateTime } from '@/lib/formatters';
import AutomationFlow, { tiebaEventResolution, type MovieOption, type ChannelAction } from './AutomationFlow';
import AccountHealth from './AccountHealth';
import CopyableError from './CopyableError';
import styles from './AutomationOverviewPanel.module.css';

const domains = ['RESOURCE_HUB_TASK', 'RESOURCE_DISCOVERY', 'RESOURCE_LINK', 'QQ_BOT_SEARCH', 'QQ_CHANNEL_POST', 'SOCIAL_POST'];
const tabs: Record<string, string> = { QQ_BOT_SEARCH: 'bot', QQ_CHANNEL_POST: 'channel', SOCIAL_POST: 'social' };
const base = '/api/admin/automation';
export type Read = <T>(path: string, options?: RequestInit) => Promise<T>;

export interface EventRow {
    domain: string;
    recordId: number;
    status: string;
    movieId?: string;
    taskId?: number;
    resourceLinkId?: number;
    resourceType?: string;
    resourceStatus?: string;
    targetId?: number;
    taskType?: string;
    title?: string;
    keyword?: string;
    source?: string;
    provider?: string;
    platform?: string;
    failureCode?: string;
    directoryReview?: {
        reason: string; visited?: number; directoryLimit?: number; depthLimit?: number;
        candidates?: string[]; complete?: boolean; ai?: string;
    };
    eventAt?: string;
    scheduledAt?: string;
    postedAt?: string;
    externalUrl?: string;
    retryEligible: boolean;
    retryBlockedReason?: string;
}

export interface HealthRow {
    key: string;
    accountIndex?: number;
    status: string;
    reason?: string;
    consecutiveFailures?: number;
}

export interface Overview {
    movies: MovieOption[];
    tiebaFollowUp?: { logId: number; movieId: string; title?: string; status: string }[];
    generatedAt: string;
    domains: Record<string, number>;
    statuses: Record<string, Record<string, number>>;
    events: EventRow[];
    health: {
        manual?: boolean;
        enabled: boolean;
        checkedAt?: string;
        accounts: HealthRow[];
        gying: HealthRow;
        lastPublishedCheckAt?: string;
        lastPublishedCheck?: { status: string; checked: number; valid: number; invalid: number; unclear: number };
    };
}

interface Flow {
    gyingSyncId?: string;
    gyingReceipt?: { resourceId?: number; verifiedAt?: string; provider?: string };
    actions: ChannelAction[];
    movieId: string;
    title?: string;
    events: EventRow[];
    truncated: boolean;
}

interface Detail {
    record: EventRow;
    timeline: EventRow[];
    truncated: boolean;
}

function useRead<T>(request: Read, path: string, externalRevision: number) {
    const [attempt, retry] = useReducer((value: number) => value + 1, 0);
    const revision = externalRevision + attempt;
    const [result, setResult] = useState<{ path: string; revision: number; data?: T; error?: string }>();
    useEffect(() => {
        if (!path) return;
        const controller = new AbortController();
        const signal = timedReadSignal(controller.signal);
        request<T>(path, { signal, cache: 'no-store' }).then(data => {
            if (!controller.signal.aborted) setResult({ path, revision, data });
        }).catch(error => {
            if (controller.signal.aborted) return;
            const code = error instanceof ApiError ? error.status : 0;
            const message = signal.aborted || code === 504 ? 'loadTimeout' : code >= 500 ? 'loadUnavailable' : 'loadError';
            setResult({ path, revision, error: message });
        });
        return () => controller.abort();
    }, [request, path, revision]);
    const current = result?.path === path && result.revision === revision ? result : undefined;
    return { data: current?.data, error: current?.error, retry };
}

function color(value: string) {
    if (/FAILED|EXPIRED|ERROR|INVALID|UNAUTHORIZED|REJECTED/.test(value)) return 'red';
    if (/UNKNOWN|PENDING|WAITING|UNCLEAR|CLEANUP/.test(value)) return 'orange';
    if (/^(READY|POSTED|SUCCEEDED|NORMAL|VALID)$/.test(value)) return 'green';
    if (/ING$|CONFIGURED/.test(value)) return 'blue';
    return 'default';
}

function summary(row: EventRow) {
    return row.title || row.keyword || row.taskType || row.movieId || '#' + row.recordId;
}

function identity(row: EventRow) {
    return row.domain + '/' + row.recordId;
}

function resourceHubUrl(row: EventRow) {
    const query = new URLSearchParams();
    if (row.domain === 'RESOURCE_HUB_TASK') {
        query.set('review', 'tasks');
        query.set('taskId', String(row.recordId));
    } else if (row.domain === 'RESOURCE_DISCOVERY') {
        query.set('review', 'discoveries');
        query.set('discoveryId', String(row.recordId));
    } else if (row.domain === 'RESOURCE_LINK' || row.resourceLinkId) {
        query.set('review', 'discoveries');
        query.set('resourceLinkId', String(row.domain === 'RESOURCE_LINK' ? row.recordId : row.resourceLinkId));
    } else if (row.taskId) {
        query.set('review', 'tasks');
        query.set('taskId', String(row.taskId));
    } else if (row.movieId) {
        query.set('review', 'discoveries');
    } else return undefined;
    if (row.movieId) query.set('movieId', row.movieId);
    return '/admin/resource-hub?' + query;
}

export default function AutomationOverviewPanel({ request, revision: externalRevision, openTab, publishing }: {
    request: Read; revision: number; openTab: (tab: string) => void; publishing: PublishingControls;
}) {
    const { t } = useTranslation();
    const screens = Grid.useBreakpoint();
    const [updates, setUpdates] = useState(0);
    const revision = externalRevision + updates;
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const state = (status: string) => t(['automation.' + status, 'qqAutomationStatus.' + status, 'monitoring.statuses.' + status], { defaultValue: status });
    const badge = (status: string) => <Tag color={color(status)}>{state(status)}</Tag>;
    const eventBadge = (row: EventRow) => badge(tiebaEventResolution(row) || row.status);
    const [domain, setDomain] = useState<string>();
    const [status, setStatus] = useState<string>();
    const [selected, setSelected] = useState('');
    const detailStart = useRef<HTMLDivElement>(null);
    const [page, setPage] = useState(1);
    const overview = useRead<Overview>(request, base + '/overview?limit=100', revision);
    const filter = new URLSearchParams({ limit: '100' });
    if (domain) filter.set('domain', domain);
    if (status) filter.set('status', status);
    const filtered = useRead<EventRow[]>(request, domain || status ? base + '/events?' + filter : '', revision);
    const detail = useRead<Detail>(request, selected ? base + '/events/' + selected : '', revision);
    const data = overview.data;
    const movie = readMovieId(useSearchParams());
    const setMovie = (id?: string) => {
        if (!id || movie === id) return;
        const url = new URL(window.location.href);
        url.searchParams.set('movieId', id);
        window.history.replaceState(null, '', url);
    };
    const flowRef = useRef<HTMLDivElement>(null);
    const recent = data?.movies || [];
    const movieId = movie === null ? undefined : movie || recent[0]?.movieId;
    const requested = useRead<Flow>(request, data && movieId ? base + '/flow?movieId=' + encodeURIComponent(movieId) : '', revision);
    const flow = requested.data && requested.data.movieId !== movieId
        ? { data: undefined, error: 'loadError', retry: requested.retry } : requested;
    const readError = ({ error, retry }: { error?: string; retry: () => void }) => error && (
        <Alert type="error" showIcon title={label(error)} action={<Button onClick={retry}>{label('reloadData')}</Button>} />
    );
    if (overview.error) return readError(overview);
    if (!data) return <Card><Skeleton active paragraph={{ rows: 8 }} /></Card>;

    const rows = domain || status ? filtered.data : data.events;
    const counts: Record<string, number> = {};
    for (const group of domain ? [domain] : domains) {
        for (const [key, count] of Object.entries(data.statuses[group] || {})) counts[key] = (counts[key] || 0) + count;
    }
    const record = detail.data?.record;
    const resolved = record && tiebaEventResolution(record);
    const hubUrl = record && resourceHubUrl(record);
    const tiebaFollowUp = record?.domain === 'SOCIAL_POST' && record.platform === 'TIEBA'
        && ['PREPARE_FAILED', 'PENDING', 'UNKNOWN'].includes(record.status) && !record.postedAt && !record.externalUrl;
    const manualFlow = record?.source === 'ADMIN_MANUAL' && (record.resourceType === 'DISK'
        || record.domain === 'RESOURCE_DISCOVERY' || record.domain === 'RESOURCE_HUB_TASK');
    const preferFlow = tiebaFollowUp || manualFlow;
    const selectDomain = (key?: string) => {
        setDomain(key);
        setStatus(undefined);
        setPage(1);
    };
    const ids = (row: EventRow) => [
        row.movieId && label('movie') + ' ' + row.movieId,
        row.taskId && label('task') + ' #' + row.taskId,
        row.resourceLinkId && label('link') + ' #' + row.resourceLinkId,
        row.targetId && label('target') + ' #' + row.targetId,
    ].filter(Boolean).join(' · ');
    const provenance = (row: EventRow) => [row.source === 'ADMIN_MANUAL' ? t('resourceManualSource') : row.source,
        row.provider, row.platform].filter(Boolean).join(' / ');
    return (
        <div className={styles.panel}>
            <div ref={flowRef} className={styles.flowAnchor}>
                {!!data.tiebaFollowUp?.length && <Flex wrap gap={8} className="mb-3">
                    {data.tiebaFollowUp.map(row => (
                        <Button key={row.logId} type="dashed" size="small" style={{ maxWidth: '100%', whiteSpace: 'normal', height: 'auto' }}
                            aria-pressed={movieId === row.movieId} onClick={() => setMovie(row.movieId)}>
                            {label('tiebaFollowUp')} #{row.logId} · {row.title || row.movieId} · {state(row.status)}
                        </Button>
                    ))}
                </Flex>}
                {movie === null && <Alert type="warning" showIcon title={t('filmTools.invalid')} />}
                <AutomationFlow key={movieId} movieId={movieId} recent={recent}
                    data={flow.data} readError={readError(flow)} choose={setMovie} request={request} openTab={openTab}
                    publishing={{
                        ...publishing,
                        showLogs: filters => { setMovie(movieId); publishing.showLogs(filters); },
                        review: operation => { setMovie(movieId); publishing.review(operation); },
                    }}
                    refresh={() => { setMovie(movieId); setUpdates(value => value + 1); }}
                    onOpen={row => setSelected(identity(row))} badge={eventBadge} />
            </div>
            <AccountHealth health={data.health} request={request} badge={badge} openTab={openTab} />
            <Card size="small">
                <div className={styles.domains}>
                    {domains.map(key => (
                        <button key={key} className={styles.domain} aria-pressed={domain === key}
                            onClick={() => selectDomain(domain === key ? undefined : key)}>
                            <Typography.Text type="secondary">{label(key)}</Typography.Text>
                            <strong>{data.domains[key].toLocaleString()}</strong>
                        </button>
                    ))}
                </div>
                <Flex align="center" justify="space-between" gap={12} wrap>
                    <div>
                        <Typography.Title level={5} style={{ margin: 0 }}>{label('events')}</Typography.Title>
                        <Typography.Text type="secondary">{label('limit')} · {formatDateTime(data.generatedAt)}</Typography.Text>
                    </div>
                    <Flex wrap gap={8}>
                        <Select aria-label={label('domain')} allowClear value={domain} placeholder={label('domain')} style={{ minWidth: 145 }}
                            onChange={selectDomain} options={domains.map(value => ({ value, label: label(value) }))} />
                        <Select aria-label={label('status')} allowClear value={status} placeholder={label('status')} style={{ minWidth: 160 }}
                            onChange={value => { setStatus(value); setPage(1); }}
                            options={Object.entries(counts).sort().map(([value, count]) => ({ value, label: state(value) + ' (' + count.toLocaleString() + ')' }))} />
                    </Flex>
                </Flex>
                {readError(filtered) ||
                    <List dataSource={rows || []} loading={!rows} rowKey={identity} locale={{ emptyText: <Empty description={label('empty')} /> }}
                        pagination={{ current: Math.min(page, Math.max(1, Math.ceil((rows?.length || 0) / 10))), pageSize: 10, onChange: setPage, showSizeChanger: false, responsive: true }}
                        renderItem={row => (
                            <List.Item>
                                <button className={styles.event} data-event={identity(row)} onClick={() => setSelected(identity(row))}>
                                    <div>
                                        <Typography.Text type="secondary">{label(row.domain)} #{row.recordId}</Typography.Text>
                                        <div>{eventBadge(row)}</div>
                                    </div>
                                    <div>
                                        <b>{summary(row)}</b>
                                        <div><Typography.Text type="secondary">{[provenance(row), ids(row)].filter(Boolean).join(' · ')}</Typography.Text></div>
                                        {row.failureCode && <Typography.Text type="warning">{label(row.failureCode)}</Typography.Text>}
                                    </div>
                                    <div>
                                        <div>{formatDateTime(row.eventAt)}</div>
                                        {row.scheduledAt && <Typography.Text type="secondary">{label('scheduled')} {formatDateTime(row.scheduledAt)}</Typography.Text>}
                                    </div>
                                    <span className={styles.action}>{label('details')} <ArrowRightOutlined /></span>
                                </button>
                            </List.Item>
                        )} />}
            </Card>
            <Drawer title={label('details')} size={screens.sm ? 560 : undefined} open={!!selected} onClose={() => setSelected('')}>
                <div ref={detailStart} tabIndex={-1} aria-label={label('details')} />
                {detail.error ? readError(detail) : !record ? <Skeleton active /> : (
                    <Space orientation="vertical" size="large" className={styles.full}>
                        <Descriptions column={1} size="small" bordered>
                            <Descriptions.Item label={label(record.domain)}>{summary(record)} · #{record.recordId}</Descriptions.Item>
                            <Descriptions.Item label={label('state')}>{eventBadge(record)} {!resolved && record.status}</Descriptions.Item>
                            <Descriptions.Item label={label('source')}>{provenance(record) || '—'}</Descriptions.Item>
                            <Descriptions.Item label={label('related')}>{ids(record) || '—'}</Descriptions.Item>
                            {record.scheduledAt && <Descriptions.Item label={label('scheduled')}>{formatDateTime(record.scheduledAt)}</Descriptions.Item>}
                            {record.postedAt && <Descriptions.Item label={label('posted')}>{formatDateTime(record.postedAt)}</Descriptions.Item>}
                            {record.externalUrl?.startsWith('https://') && <Descriptions.Item label={label('external')}>
                                <a href={record.externalUrl} target="_blank" rel="noopener noreferrer"><LinkOutlined /> {label('open')}</a>
                            </Descriptions.Item>}
                        </Descriptions>
                        <Alert showIcon type={record.failureCode ? 'warning' : 'info'}
                            title={resolved ? label('tiebaClosed') : record.failureCode ? label('errorSummary') : label('retry')}
                            description={!resolved && <div className={styles.line}>
                                {record.failureCode && <CopyableError expanded text={[
                                    label(record.failureCode), record.failureCode,
                                    label(record.domain) + ' #' + record.recordId + ' · ' + record.status,
                                    ids(record), provenance(record),
                                ].filter(Boolean).join('\n')} />}
                                <span>{manualFlow ? t('resourceManualHelp') : tiebaFollowUp ? label('tiebaFlowHelp')
                                    : record.retryEligible ? label('eligible') : label(record.retryBlockedReason || 'blocked')}</span>
                            </div>} />
                        {record.directoryReview && <Card size="small" title={label('reviewTitle')}>
                            <Space orientation="vertical" className={styles.full}>
                                <Typography.Text strong>{label('scope' + record.directoryReview.reason)}</Typography.Text>
                                {record.directoryReview.visited === undefined ? <Typography.Text type="secondary">
                                    {label('noSnapshot')}
                                </Typography.Text> : <>
                                    <div>{t('automation.scanLimits', { visited: record.directoryReview.visited,
                                        limit: record.directoryReview.directoryLimit, depth: record.directoryReview.depthLimit })}
                                        {' · '}{label(record.directoryReview.complete ? 'scanComplete' : 'scanPartial')}</div>
                                    <div>{label('candidates')}
                                        {record.directoryReview.candidates?.length ? record.directoryReview.candidates.map((name, index) => (
                                            <div key={index} style={{ overflowWrap: 'anywhere' }}>{index + 1}. {name}</div>
                                        )) : ' —'}</div>
                                    <div>{label('ai' + record.directoryReview.ai)}</div>
                                </>}
                                <Typography.Text>{label(record.directoryReview.reason === 'INCOMPLETE' ? 'checkBoundary' : 'checkScope')}</Typography.Text>
                            </Space>
                        </Card>}
                        <Flex wrap gap={8}>
                            {hubUrl && <Button type={manualFlow ? 'default' : 'primary'} href={hubUrl}>
                                {label(record.directoryReview ? 'reviewAction' : 'hub')} <ArrowRightOutlined />
                            </Button>}
                            {tabs[record.domain] && <Button onClick={() => {
                                setSelected('');
                                if (record.domain === 'SOCIAL_POST') {
                                    publishing.showLogs({ platform: record.platform, targetId: record.targetId, logId: record.recordId });
                                } else openTab(tabs[record.domain]);
                            }}>
                                {label('viewLog')} <ArrowRightOutlined />
                            </Button>}
                            {record.movieId && <Button type={preferFlow ? 'primary' : 'default'} onClick={() => {
                                if (preferFlow) setUpdates(value => value + 1);
                                setMovie(record.movieId);
                                setSelected('');
                                flowRef.current?.scrollIntoView({ block: 'start' });
                            }}>{label(tiebaFollowUp ? 'openTiebaFlow' : 'openFlow')}</Button>}
                        </Flex>
                        <Typography.Title level={5}>{label('timeline')}</Typography.Title>
                        {detail.data?.truncated && <Typography.Text type="secondary">{label('truncated')}</Typography.Text>}
                        <Timeline items={detail.data?.timeline.map(row => ({
                            color: selected === identity(row) ? 'blue' : 'gray',
                            content: <div className={styles.line}>
                                <Typography.Text type="secondary">{formatDateTime(row.eventAt)}</Typography.Text>
                                <div>{eventBadge(row)} {label(row.domain)} #{row.recordId}</div>
                                <button className={styles.related} disabled={identity(row) === selected}
                                    onClick={() => {
                                        // The selected timeline button unmounts while the new detail loads.
                                        detailStart.current?.focus();
                                        detailStart.current?.scrollIntoView({ block: 'nearest' });
                                        setSelected(identity(row));
                                    }}>{summary(row)}</button>
                                {row.failureCode && <div>{label(row.failureCode)}</div>}
                            </div>,
                        }))} />
                    </Space>
                )}
            </Drawer>
        </div>
    );
}
