'use client';

import { useEffect, useMemo, useState } from 'react';
import Link from 'next/link';
import { Alert, Button, Card, Empty, Input, Pagination, Select, Skeleton, Switch, Table, Tag, Tooltip, Typography } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { ArrowRightOutlined, ClockCircleOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useMonitoringData } from '@/hooks/useMonitoringData';
import { count, formatMonitoringTime, statusColor } from '@/lib/monitoring';
import {
    parseTransferFailurePage,
    transferFailureLabel,
    transferFailureSourceRef,
    transferFailureUrl,
    type TransferFailureFacet,
    type TransferFailurePage,
    type TransferFailureQuery,
    type TransferFailureRecord,
} from '@/lib/monitoringTransferFailures';

const { Text } = Typography;
const INITIAL_QUERY: TransferFailureQuery = {
    provider: 'all', category: 'all', kind: 'all', movieId: '', q: '', from: '', to: '', page: 1, size: 20,
};
const KNOWN_KINDS = ['QUARK_TASK', 'BAIDU_TASK', 'XUNLEI_TASK', 'DISCOVERY', 'QQ_SEARCH', 'HUB_TASK'];
const KNOWN_CATEGORIES = ['DIRECTORY', 'YEAR', 'MEDIA_TYPE', 'SCOPE', 'EMPTY_FILES', 'AUTHENTICATION',
    'NETWORK', 'SHARE', 'CLEANUP', 'QUOTA', 'POLICY', 'CONFIGURATION', 'UNKNOWN'];
const categoryColor: Record<string, string> = {
    DIRECTORY: 'blue', AUTHENTICATION: 'purple', NETWORK: 'orange', POLICY: 'gold', SHARE: 'cyan', UNKNOWN: 'default',
};

function shown(value: unknown, fallback = '—'): string {
    return value == null || value === '' ? fallback : String(value);
}

function translated(t: (key: string, options?: Record<string, unknown>) => string, scope: string, value: unknown): string {
    const normalized = transferFailureLabel(value);
    return t('monitoring.transferFailures.' + scope + '.' + normalized, { defaultValue: normalized });
}

function actionHref(record: TransferFailureRecord): string | null {
    const action = record.repairAction;
    const actionRecord = action && typeof action === 'object' && !Array.isArray(action) ? action as Record<string, unknown> : null;
    const candidate = typeof action === 'string' ? action : actionRecord?.href ?? actionRecord?.path;
    if (typeof candidate === 'string' && ['/admin/resource-hub', '/admin/monitoring', '/admin/movies'].includes(candidate)) return candidate;
    if (record.movieId != null && String(record.movieId).trim()) {
        return '/admin/movies?movieId=' + encodeURIComponent(String(record.movieId));
    }
    return null;
}

function facetOptions(
    t: (key: string, options?: Record<string, unknown>) => string,
    items: TransferFailureFacet[],
    scope: string,
) {
    return items.map(item => ({ value: item.key, label: translated(t, scope, item.key) + ' · ' + item.count }));
}

function FailureFacetList({ title, items, scope, t, empty }: {
    title: string; items: TransferFailureFacet[]; scope: string;
    t: (key: string, options?: Record<string, unknown>) => string; empty: string;
}) {
    const max = Math.max(1, ...items.map(item => item.count));
    return <div className="min-w-0 rounded-xl border border-slate-100 p-3 dark:border-zinc-800">
        <div className="mb-3 flex items-center justify-between gap-2">
            <h3 className="text-sm font-semibold">{title}</h3>
            <span className="text-[11px] text-slate-400">{items.length ? t('monitoring.transferFailures.topItems') : empty}</span>
        </div>
        {items.length ? <div className="space-y-2">
            {items.slice(0, 8).map(item => <div key={item.key} className="min-w-0">
                <div className="mb-1 flex items-center justify-between gap-2 text-xs">
                    <span className="min-w-0 truncate">{translated(t, scope, item.key)}</span>
                    <span className="shrink-0 tabular-nums text-slate-500">{item.count.toLocaleString()}</span>
                </div>
                <div className="h-1.5 overflow-hidden rounded-full bg-slate-100 dark:bg-zinc-800">
                    <div className="h-full rounded-full bg-blue-500/80" style={{ width: String(Math.max(4, item.count / max * 100)) + '%' }} />
                </div>
            </div>)}
        </div> : <div className="py-3 text-xs text-slate-400">{empty}</div>}
    </div>;
}

function renderReason(record: TransferFailureRecord, t: (key: string, options?: Record<string, unknown>) => string) {
    const code = record.failureCode;
    const reason = record.failureReason;
    const title = [code, reason].filter(Boolean).join(' · ') || t('monitoring.transferFailures.unknown');
    return <Tooltip title={title}><span className="block max-w-[18rem] break-words text-rose-500">{title}</span></Tooltip>;
}

export default function MonitoringTransferFailures({ refreshToken = 0 }: { refreshToken?: number }) {
    const { t } = useTranslation();
    const [query, setQuery] = useState<TransferFailureQuery>(INITIAL_QUERY);
    const [searchDraft, setSearchDraft] = useState('');
    const [refresh, setRefresh] = useState(0);
    const [autoRefresh, setAutoRefresh] = useState(true);
    const url = transferFailureUrl(query);
    const snapshot = useMonitoringData<TransferFailurePage>(url, refresh + refreshToken, parseTransferFailurePage);
    const data = snapshot.data;
    const intervalSeconds = Math.max(30, data?.refreshIntervalSeconds ?? 900);

    useEffect(() => {
        if (!autoRefresh) return;
        const tick = () => {
            if (document.visibilityState === 'visible') setRefresh(value => value + 1);
        };
        const timer = window.setInterval(tick, intervalSeconds * 1000);
        document.addEventListener('visibilitychange', tick);
        return () => {
            window.clearInterval(timer);
            document.removeEventListener('visibilitychange', tick);
        };
    }, [autoRefresh, intervalSeconds]);

    const providerOptions = useMemo(() => [
        { value: 'all', label: t('monitoring.transferFailures.allProviders') },
        ...facetOptions(t, data?.byProvider ?? [], 'providers'),
    ], [data?.byProvider, t]);
    const categoryOptions = useMemo(() => [
        { value: 'all', label: t('monitoring.transferFailures.allCategories') },
        ...KNOWN_CATEGORIES.map(value => ({ value, label: translated(t, 'categories', value) })),
    ], [t]);
    const kindOptions = useMemo(() => {
        const values = Array.from(new Set([
            ...KNOWN_KINDS,
            ...(data?.byKind ?? []).map(item => item.key),
        ]));
        return [{ value: 'all', label: t('monitoring.transferFailures.allKinds') },
            ...values.map(value => ({ value, label: translated(t, 'kinds', value) }))];
    }, [data?.byKind, t]);

    const setFilter = (field: keyof TransferFailureQuery, value: string) => {
        setQuery(previous => ({ ...previous, [field]: value, page: 1 }));
    };
    const submitSearch = (value: string) => {
        const q = value.trim();
        setSearchDraft(q);
        setQuery(previous => ({ ...previous, q, page: 1 }));
    };
    const reset = () => {
        setSearchDraft('');
        setQuery(INITIAL_QUERY);
    };
    const repairHref = (record: TransferFailureRecord) => actionHref(record);
    const status = data?.collectionStatus?.toUpperCase() ?? 'UNKNOWN';
    const statusTagColor = status === 'OK' ? 'green' : status === 'COLLECTING' ? 'processing'
        : status === 'PARTIAL' ? 'orange' : status === 'DEGRADED' ? 'red' : 'default';
    const records = data?.records ?? [];
    const loading = snapshot.loading;
    const filterActive = query.provider !== 'all' || query.category !== 'all' || query.kind !== 'all'
        || Boolean(query.movieId || query.q || query.from || query.to);
    const columns: ColumnsType<TransferFailureRecord> = [
        {
            title: t('monitoring.transferFailures.columns.event'), key: 'event', width: 180,
            render: (_value, row) => <div className="min-w-0">
                <div className="truncate font-medium">{shown(row.eventId || row.id)}</div>
                <div className="text-xs text-slate-400">{translated(t, 'kinds', row.kind)} · {formatMonitoringTime(row.occurredAt)}</div>
                <div className="text-xs text-slate-400">{t('monitoring.transferFailures.recordId', { id: shown(row.recordId) })}</div>
            </div>,
        },
        {
            title: t('monitoring.transferFailures.columns.movie'), key: 'movie', width: 210,
            render: (_value, row) => <div className="min-w-0">
                <div className="truncate font-medium">{shown(row.movieTitle || row.movieId)}</div>
                <Text type="secondary" className="text-xs">{shown(row.movieId)}</Text>
            </div>,
        },
        {
            title: t('monitoring.transferFailures.columns.provider'), key: 'provider', width: 150,
            render: (_value, row) => <div className="min-w-0">
                <div>{translated(t, 'providers', row.provider)}</div>
                <Tooltip title={row.origin ? translated(t, 'origins', row.origin) : undefined}>
                    <span className="block truncate text-xs text-slate-400">{shown(row.source)}{row.sourceRef ? ' · ' + transferFailureSourceRef(row.sourceRef) : ''}</span>
                </Tooltip>
                <span className="block text-xs text-slate-400">{translated(t, 'origins', row.origin)}</span>
            </div>,
        },
        {
            title: t('monitoring.transferFailures.columns.stage'), key: 'stage', width: 175,
            render: (_value, row) => <div className="flex flex-wrap gap-1">
                {row.category && <Tag color={categoryColor[row.category.toUpperCase()] ?? 'default'}>{translated(t, 'categories', row.category)}</Tag>}
                {row.stage && <Tag className="!m-0">{translated(t, 'stages', row.stage)}</Tag>}
            </div>,
        },
        {
            title: t('monitoring.transferFailures.columns.reason'), key: 'reason', width: 250,
            render: (_value, row) => renderReason(row, t),
        },
        {
            title: t('monitoring.transferFailures.columns.currentStatus'), key: 'currentStatus', width: 150,
            render: (_value, row) => <div>
                <Tag color={statusColor(row.currentStatus)}>{translated(t, 'statuses', row.currentStatus)}</Tag>
                <div className="mt-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.capturedStatus', { status: translated(t, 'statuses', row.capturedStatus) })}</div>
            </div>,
        },
        {
            title: t('monitoring.transferFailures.columns.action'), key: 'action', fixed: 'right', width: 150,
            render: (_value, row) => repairHref(row)
                ? <Link href={repairHref(row)!} className="inline-flex items-center gap-1 text-sm text-blue-600 hover:underline">{t('monitoring.transferFailures.openManagement')} <ArrowRightOutlined /></Link>
                : <span className="text-xs text-slate-400">{t('monitoring.transferFailures.noRepair')}</span>,
        },
    ];

    const content = data ? <>
        <div className="mb-4 grid grid-cols-2 gap-3 md:grid-cols-4">
            <div className="rounded-xl border border-slate-100 p-3 dark:border-zinc-800" data-transfer-failure-total>
                <div className="text-xs text-slate-500">{t('monitoring.transferFailures.total')}</div>
                <div className="mt-1 text-2xl font-semibold tabular-nums">{count(data.summary.total || data.total).toLocaleString()}</div>
            </div>
            <div className="rounded-xl border border-slate-100 p-3 dark:border-zinc-800">
                <div className="text-xs text-slate-500">{t('monitoring.transferFailures.transferTaskCount')}</div>
                <div className="mt-1 text-2xl font-semibold tabular-nums">{count(data.summary.distinctTransferTaskCount).toLocaleString()}</div>
            </div>
            <div className="rounded-xl border border-slate-100 p-3 dark:border-zinc-800">
                <div className="text-xs text-slate-500">{t('monitoring.transferFailures.discoveryCount')}</div>
                <div className="mt-1 text-2xl font-semibold tabular-nums">{count(data.summary.discoveryEventCount).toLocaleString()}</div>
            </div>
            <div className="rounded-xl border border-slate-100 p-3 dark:border-zinc-800">
                <div className="text-xs text-slate-500">{t('monitoring.transferFailures.qqCount')}</div>
                <div className="mt-1 text-2xl font-semibold tabular-nums">{count(data.summary.qqEventCount).toLocaleString()}</div>
            </div>
        </div>
        <div className="mb-4 grid min-w-0 grid-cols-1 gap-3 lg:grid-cols-3">
            <FailureFacetList title={t('monitoring.transferFailures.byReason')} items={data.byCategory} scope="categories" t={t} empty={t('monitoring.transferFailures.noStats')} />
            <FailureFacetList title={t('monitoring.transferFailures.byProvider')} items={data.byProvider} scope="providers" t={t} empty={t('monitoring.transferFailures.noStats')} />
            <FailureFacetList title={t('monitoring.transferFailures.byDay')} items={data.byDay} scope="days" t={t} empty={t('monitoring.transferFailures.noStats')} />
        </div>
        <div className="mb-4 grid grid-cols-1 gap-3 lg:grid-cols-4">
            <Select size="large" value={query.provider} options={providerOptions} onChange={value => setFilter('provider', value)} aria-label={t('monitoring.transferFailures.filters.provider')} />
            <Select size="large" value={query.category} options={categoryOptions} onChange={value => setFilter('category', value)} aria-label={t('monitoring.transferFailures.filters.category')} />
            <Select size="large" value={query.kind} options={kindOptions} onChange={value => setFilter('kind', value)} aria-label={t('monitoring.transferFailures.filters.kind')} />
            <Input value={query.movieId} maxLength={100} onChange={event => setFilter('movieId', event.target.value)} placeholder={t('monitoring.transferFailures.filters.movieId')} aria-label={t('monitoring.transferFailures.filters.movieId')} size="large" />
            <Input.Search value={searchDraft} maxLength={100} onChange={event => setSearchDraft(event.target.value)} onSearch={submitSearch} enterButton={<SearchOutlined />} placeholder={t('monitoring.transferFailures.filters.query')} aria-label={t('monitoring.transferFailures.filters.query')} size="large" className="lg:col-span-2" />
            <label className="flex min-h-11 items-center gap-2 rounded-lg border border-slate-200 px-3 text-xs text-slate-500 dark:border-zinc-700">
                <span className="shrink-0">{t('monitoring.transferFailures.filters.from')}</span>
                <input type="date" value={query.from} max={query.to || undefined} onChange={event => setFilter('from', event.target.value)} className="min-w-0 flex-1 bg-transparent outline-none" aria-label={t('monitoring.transferFailures.filters.from')} />
            </label>
            <label className="flex min-h-11 items-center gap-2 rounded-lg border border-slate-200 px-3 text-xs text-slate-500 dark:border-zinc-700">
                <span className="shrink-0">{t('monitoring.transferFailures.filters.to')}</span>
                <input type="date" value={query.to} min={query.from || undefined} onChange={event => setFilter('to', event.target.value)} className="min-w-0 flex-1 bg-transparent outline-none" aria-label={t('monitoring.transferFailures.filters.to')} />
            </label>
        </div>
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2 text-xs text-slate-500 dark:text-zinc-400">
            <div className="flex min-w-0 flex-wrap items-center gap-2">
                <span>{t('monitoring.transferFailures.resultTotal', { count: data.total })}</span>
                {filterActive && <Button type="link" className="!px-0" onClick={reset}>{t('monitoring.transferFailures.clear')}</Button>}
            </div>
            {snapshot.updatedAt && <span><ClockCircleOutlined /> {t('monitoring.transferFailures.requestUpdatedAt', { time: formatMonitoringTime(snapshot.updatedAt, true) })}</span>}
        </div>
        {records.length ? <>
            <div className="hidden min-w-0 md:block">
                <Table<TransferFailureRecord> size="middle" rowKey={row => String(row.id) + ':' + String(row.occurredAt ?? '')} loading={loading}
                    dataSource={records} columns={columns} scroll={{ x: 1240 }} pagination={false} onRow={row => ({ className: 'transfer-failure-record', 'data-transfer-failure-record': row.id })} />
            </div>
            <div className="space-y-3 md:hidden" data-mobile-transfer-failures>
                {records.map(row => <article data-transfer-failure-record={row.id} key={String(row.id) + ':' + String(row.occurredAt ?? '')} className="min-w-0 rounded-xl border border-slate-200 p-3 dark:border-zinc-800">
                    <div className="mb-2 flex flex-wrap items-center justify-between gap-2 text-xs text-slate-400">
                        <span>{formatMonitoringTime(row.occurredAt)}</span><span className="break-all">{shown(row.eventId || row.id)}</span>
                    </div>
                    <div className="mb-2 text-xs text-slate-400">{translated(t, 'kinds', row.kind)} · {t('monitoring.transferFailures.recordId', { id: shown(row.recordId) })}</div>
                    <div className="mb-3 flex flex-wrap items-start justify-between gap-2">
                        <div className="min-w-0">
                            <div className="break-all font-medium">{shown(row.movieTitle || row.movieId)}</div>
                            <div className="text-xs text-slate-400">{shown(row.movieId)}</div>
                        </div>
                        <Tag color={statusColor(row.currentStatus)}>{translated(t, 'statuses', row.currentStatus)}</Tag>
                    </div>
                    <dl className="grid grid-cols-2 gap-x-3 gap-y-3 text-xs">
                        <div><dt className="mb-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.columns.provider')}</dt><dd>{translated(t, 'providers', row.provider)} · {shown(row.source)}<span className="block">{translated(t, 'origins', row.origin)}</span></dd></div>
                        <div><dt className="mb-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.columns.stage')}</dt><dd>{row.category ? translated(t, 'categories', row.category) : '—'}{row.stage ? ' · ' + translated(t, 'stages', row.stage) : ''}</dd></div>
                        <div className="col-span-2 min-w-0"><dt className="mb-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.columns.reason')}</dt><dd>{renderReason(row, t)}</dd></div>
                        <div><dt className="mb-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.columns.source')}</dt><dd>{row.sourceRef ? transferFailureSourceRef(row.sourceRef) : '—'}</dd></div>
                        <div><dt className="mb-1 text-[11px] text-slate-400">{t('monitoring.transferFailures.columns.currentStatus')}</dt><dd>{translated(t, 'statuses', row.currentStatus)}<span className="block text-slate-400">{t('monitoring.transferFailures.capturedStatus', { status: translated(t, 'statuses', row.capturedStatus) })}</span></dd></div>
                    </dl>
                    <div className="mt-3 flex items-center justify-between gap-2 border-t border-slate-100 pt-3 text-xs dark:border-zinc-800">
                        <span className="text-slate-400">{t('monitoring.transferFailures.historyEvent')}</span>
                        {repairHref(row) ? <Link href={repairHref(row)!} className="inline-flex items-center gap-1 text-blue-600 hover:underline">{t('monitoring.transferFailures.openManagement')} <ArrowRightOutlined /></Link> : <span className="text-slate-400">{t('monitoring.transferFailures.noRepair')}</span>}
                    </div>
                </article>)}
            </div>
        </> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t(filterActive ? 'monitoring.transferFailures.noMatches' : 'monitoring.transferFailures.empty')} />}
        {data.total > 0 && <div className="mt-5 flex flex-wrap items-center justify-between gap-3">
            <span className="text-xs text-slate-400">{t('monitoring.transferFailures.pageSummary', { page: data.page, count: records.length })}</span>
            <div className="flex max-w-full flex-wrap items-center gap-2">
                <Select aria-label={t('monitoring.transferFailures.recordsPerPage', { count: query.size })} value={query.size} disabled={loading}
                    options={[20, 50, 100].map(size => ({ value: size, label: t('monitoring.transferFailures.recordsPerPage', { count: size }) }))}
                    onChange={size => setQuery(previous => ({ ...previous, size, page: 1 }))} />
                <Pagination current={data.page} total={data.total} pageSize={query.size} showSizeChanger={false} showLessItems responsive
                    disabled={loading} onChange={page => setQuery(previous => ({ ...previous, page }))} />
            </div>
        </div>}
    </> : loading ? <Skeleton active paragraph={{ rows: 8 }} /> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('monitoring.transferFailures.empty')} />;

    return <Card id="monitoring-transfer-failures" className="min-w-0 scroll-mt-20 !rounded-2xl" styles={{ body: { padding: 20 } }} data-transfer-failure-review data-transfer-failures>
        <div className="mb-4 flex flex-col justify-between gap-4 xl:flex-row xl:items-start">
            <div className="min-w-0">
                <h2 className="text-base font-semibold">{t('monitoring.transferFailures.title')}</h2>
                <p className="mt-1 max-w-3xl text-xs leading-5 text-slate-500 dark:text-zinc-400">{t('monitoring.transferFailures.subtitle')}</p>
                <div className="mt-3 flex flex-wrap items-center gap-2 text-xs text-slate-500 dark:text-zinc-400">
                    <Tag className="!m-0" color={statusTagColor}>{translated(t, 'collectionStatuses', status)}</Tag>
                    <span>{t('monitoring.transferFailures.lastRefreshAt', { time: formatMonitoringTime(data?.lastRefreshAt) })}</span>
                    <span>{t('monitoring.transferFailures.archiveStartedAt', { time: formatMonitoringTime(data?.archiveStartedAt) })}</span>
                    <span>{t('monitoring.transferFailures.interval', { seconds: intervalSeconds })}</span>
                </div>
            </div>
            <div className="flex flex-wrap items-center gap-x-4 gap-y-3">
                <label className="flex cursor-pointer items-center gap-2 text-xs text-slate-500 dark:text-zinc-400">
                    <Switch checked={autoRefresh} onChange={setAutoRefresh} aria-label={t('monitoring.transferFailures.autoRefresh')} />
                    <span>{t('monitoring.transferFailures.autoRefresh')}</span>
                </label>
                <Button icon={<ReloadOutlined />} loading={loading} onClick={() => setRefresh(value => value + 1)}>{t('monitoring.transferFailures.refresh')}</Button>
            </div>
        </div>
        {snapshot.error && <Alert className="!mb-4" type="error" showIcon title={t('monitoring.transferFailures.loadError')}
            description={data ? t('monitoring.transferFailures.stale') : t('monitoring.loadHint')}
            action={<Button aria-label={t('monitoring.retry')} onClick={() => setRefresh(value => value + 1)}>{t('monitoring.retry')}</Button>} />}
        {data && status !== 'OK' && <Alert className="!mb-4" type="warning" showIcon title={t('monitoring.transferFailures.incomplete')}
            description={t('monitoring.transferFailures.incompleteHint')} />}
        {data && <p className="mb-4 text-xs leading-5 text-slate-500 dark:text-zinc-400">{t('monitoring.transferFailures.countHint', { count: count(data.summary.hubTaskEventCount) })}</p>}
        {content}
    </Card>;
}
