'use client';

import { useEffect, useMemo, useState } from 'react';
import {
    Alert,
    Button,
    Card,
    Empty,
    Input,
    Pagination,
    Select,
    Skeleton,
    Space,
    Table,
    Tag,
    Tooltip,
    Typography,
} from 'antd';
import type { ColumnsType, TableRowSelection } from 'antd/es/table/interface';
import { ReloadOutlined, SearchOutlined, ToolOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { apiJson } from '@/lib/api';
import { count, formatMonitoringTime } from '@/lib/monitoring';
import type { Numeric } from '@/lib/monitoring';
import {
    normalizeResourceLinkStatus,
    parseResourceMonitorPage,
    resourceMonitorUrl,
    resourceRepairKeys,
    type ResourceLinkStatus,
    type ResourceMonitorPage,
    type ResourceMonitorQuery,
    type ResourceMonitorRecord,
    type ResourceStatusFilter,
} from '@/lib/monitoringResources';

const { Text } = Typography;
const PAGE_SIZE_OPTIONS = [20, 50, 100];
const PROVIDERS = ['QUARK', '115', 'BAIDU', 'XUNLEI', 'ALIYUN', 'UC', 'MAGNET', 'TORRENT'];
const INITIAL_QUERY: ResourceMonitorQuery = { provider: 'all', keyword: '', linkStatus: 'all', page: 1, size: 20 };

interface WorkflowJob { jobId?: string; status?: string; result?: Record<string, unknown>; errors?: string[]; error?: string }
class WorkflowFailedError extends Error {}

const statusColor: Record<ResourceLinkStatus, string> = {
    NORMAL: 'green', INVALID: 'red', SUSPECTED_INVALID: 'orange', UNKNOWN: 'default',
};
const statusTextClass: Record<ResourceStatusFilter, string> = {
    all: 'text-blue-600', NORMAL: 'text-green-600', INVALID: 'text-red-600',
    SUSPECTED_INVALID: 'text-orange-600', UNKNOWN: 'text-slate-600',
};

function text(value: unknown, fallback = '—'): string {
    return value == null || value === '' ? fallback : String(value);
}

function statusLabel(status: unknown, t: (key: string, options?: Record<string, unknown>) => string): string {
    const normalized = normalizeResourceLinkStatus(status);
    return t(`monitoring.resources.statuses.${normalized}`);
}

function canRepair(record: ResourceMonitorRecord): boolean {
    const provider = String(record.provider || '').trim().toUpperCase();
    const status = normalizeResourceLinkStatus(record.linkStatus);
    return provider === 'QUARK' && Boolean(record.gyingMovieKey?.trim())
        && (status === 'INVALID' || status === 'SUSPECTED_INVALID');
}

export default function MonitoringResources({ refreshToken = 0 }: { refreshToken?: number }) {
    const { t } = useTranslation();
    const [query, setQuery] = useState(INITIAL_QUERY);
    const [keywordDraft, setKeywordDraft] = useState('');
    const [snapshot, setSnapshot] = useState<{ url: string; data: ResourceMonitorPage | null; loading: boolean; error: string | null }>({
        url: '', data: null, loading: true, error: null,
    });
    const [refresh, setRefresh] = useState(0);
    const [selectedRows, setSelectedRows] = useState<ResourceMonitorRecord[]>([]);
    const [runningJob, setRunningJob] = useState<string | null>(null);
    const [activeJobId, setActiveJobId] = useState<string | null>(null);
    const [repairError, setRepairError] = useState<string | null>(null);
    const [repairResult, setRepairResult] = useState<{ checked: number; repaired: number; failed: number } | null>(null);

    const url = resourceMonitorUrl(query);
    useEffect(() => {
        const controller = new AbortController();
        let active = true;
        setSnapshot(previous => ({ url, data: previous.url === url ? previous.data : null, loading: true, error: null }));
        void apiJson<unknown>(url, { signal: controller.signal, cache: 'no-store' })
            .then(value => {
                if (!active) return;
                const parsed = parseResourceMonitorPage(value);
                const effectivePage = parsed.pages === 0 ? 1 : Math.min(parsed.page, parsed.pages);
                if (effectivePage !== parsed.page) {
                    setQuery(previous => previous.page === parsed.page ? { ...previous, page: effectivePage } : previous);
                    return;
                }
                setSnapshot({ url, data: parsed, loading: false, error: null });
            })
            .catch(error => {
                if (active && !(error instanceof DOMException && error.name === 'AbortError')) {
                    setSnapshot(previous => ({ ...previous, url, loading: false, error: error instanceof Error ? error.message : t('monitoring.resources.loadError') }));
                }
            });
        return () => { active = false; controller.abort(); };
    }, [refresh, refreshToken, t, url]);

    useEffect(() => { setSelectedRows([]); }, [url]);

    const data = snapshot.url === url ? snapshot.data : null;
    const busy = snapshot.loading || Boolean(runningJob || activeJobId);
    const selectedKeys = useMemo(() => selectedRows.map(record => String(record.id)), [selectedRows]);
    const selectedRepairKeys = useMemo(() => resourceRepairKeys(selectedRows), [selectedRows]);

    const submitKeyword = (value: string) => {
        const keyword = value.trim();
        setKeywordDraft(keyword);
        setQuery(previous => ({ ...previous, keyword, page: 1 }));
    };
    const setStatus = (linkStatus: ResourceStatusFilter) => setQuery(previous => ({ ...previous, linkStatus, page: 1 }));

    const waitForJob = async (jobId: string): Promise<WorkflowJob> => {
        for (let attempt = 0; attempt < 180; attempt += 1) {
            const job = await apiJson<WorkflowJob>(`/api/admin/gying-source/jobs/${encodeURIComponent(jobId)}`);
            const status = String(job.status || '').toUpperCase();
            if (status === 'SUCCEEDED') return job;
            if (status === 'FAILED') throw new WorkflowFailedError(job.errors?.join('; ') || job.error || t('monitoring.resources.repairFailed'));
            await new Promise(resolve => setTimeout(resolve, 1500));
        }
        throw new Error(t('monitoring.resources.jobTimeout'));
    };

    const repair = async (records: ResourceMonitorRecord[]) => {
        if (runningJob || activeJobId) return;
        const keys = resourceRepairKeys(records.filter(canRepair));
        if (!keys.length) {
            setRepairError(t('monitoring.resources.noGyingKey'));
            return;
        }
        if (keys.length > 100) {
            setRepairError(t('monitoring.resources.tooManyKeys'));
            return;
        }
        const runKey = records.length === 1 ? `resource-${records[0].id}` : 'selected-resources';
        setRunningJob(runKey);
        setActiveJobId(null);
        setRepairError(null);
        setRepairResult(null);
        try {
            const started = await apiJson<WorkflowJob>('/api/admin/gying-source/published-resources/repair-by-ids', {
                method: 'POST', body: JSON.stringify(keys),
            });
            if (!started.jobId) throw new Error(t('monitoring.resources.repairStartFailed'));
            setActiveJobId(started.jobId);
            const completed = await waitForJob(started.jobId);
            setRepairResult({ checked: count(completed.result?.checked as Numeric),
                repaired: count(completed.result?.repaired as Numeric), failed: count(completed.result?.failed as Numeric) });
            setActiveJobId(null);
            setSelectedRows([]);
            setRefresh(value => value + 1);
        } catch (error) {
            if (error instanceof WorkflowFailedError) setActiveJobId(null);
            setRepairError(error instanceof Error ? error.message : t('monitoring.resources.repairFailed'));
        } finally {
            setRunningJob(null);
        }
    };

    const resumeJob = async () => {
        if (!activeJobId || runningJob) return;
        const jobId = activeJobId;
        setRunningJob(jobId);
        setRepairError(null);
        try {
            const completed = await waitForJob(jobId);
            setRepairResult({ checked: count(completed.result?.checked as Numeric),
                repaired: count(completed.result?.repaired as Numeric), failed: count(completed.result?.failed as Numeric) });
            setActiveJobId(null);
            setSelectedRows([]);
            setRefresh(value => value + 1);
        } catch (error) {
            if (error instanceof WorkflowFailedError) setActiveJobId(null);
            setRepairError(error instanceof Error ? error.message : t('monitoring.resources.repairFailed'));
        } finally {
            setRunningJob(null);
        }
    };

    const columns: ColumnsType<ResourceMonitorRecord> = [
        { title: t('monitoring.resources.columns.movie'), key: 'movie', width: 210, render: (_value, row) => <div className="min-w-0"><div className="truncate font-medium">{text(row.movieTitle)}</div><Text type="secondary" className="text-xs">{text(row.gyingMovieKey || row.movieId)}</Text></div> },
        { title: t('monitoring.resources.columns.resource'), key: 'resource', width: 230, render: (_value, row) => <Tooltip title={text(row.name)}><span className="block truncate">{text(row.name)}</span></Tooltip> },
        { title: t('monitoring.resources.columns.provider'), dataIndex: 'provider', key: 'provider', width: 110, render: value => text(value) },
        { title: t('monitoring.resources.columns.type'), dataIndex: 'type', key: 'type', width: 110, render: value => text(value) },
        { title: t('monitoring.resources.columns.linkStatus'), dataIndex: 'linkStatus', key: 'linkStatus', width: 145, render: value => { const status = normalizeResourceLinkStatus(value); return <Tag color={statusColor[status]}>{statusLabel(status, t)}</Tag>; } },
        { title: t('monitoring.resources.columns.lastChecked'), dataIndex: 'validatedAt', key: 'validatedAt', width: 175, render: value => <span className="whitespace-nowrap text-xs">{formatMonitoringTime(value)}</span> },
        { title: t('monitoring.resources.columns.error'), dataIndex: 'lastCheckError', key: 'lastCheckError', width: 220, render: value => <Tooltip title={text(value)}><span className="block max-w-[13rem] truncate text-rose-500">{text(value)}</span></Tooltip> },
        { title: t('monitoring.resources.columns.action'), key: 'action', fixed: 'right', width: 110, render: (_value, row) => <Tooltip title={canRepair(row) ? t('monitoring.resources.repair') : row.provider?.toUpperCase() !== 'QUARK' ? t('monitoring.resources.quarkOnly') : !row.gyingMovieKey ? t('monitoring.resources.noGyingKey') : t('monitoring.resources.invalidOnly')}><Button type="text" icon={<ToolOutlined />} aria-label={t('monitoring.resources.repair')} disabled={!canRepair(row) || busy} loading={runningJob === `resource-${row.id}`} onClick={() => void repair([row])} /></Tooltip> },
    ];

    const rowSelection: TableRowSelection<ResourceMonitorRecord> = {
        selectedRowKeys: selectedKeys,
        onChange: (_keys, rows) => setSelectedRows(rows),
        getCheckboxProps: record => ({ disabled: !canRepair(record) || busy }),
    };
    const cards: Array<{ key: ResourceStatusFilter; value: number }> = data ? [
        { key: 'all', value: data.summary.total },
        { key: 'NORMAL', value: data.summary.normal },
        { key: 'INVALID', value: data.summary.invalid },
        { key: 'SUSPECTED_INVALID', value: data.summary.suspectedInvalid },
        { key: 'UNKNOWN', value: data.summary.unknown },
    ] : [];

    return <Card id="monitoring-resources" data-monitoring-resources className="min-w-0 !rounded-2xl" styles={{ body: { padding: 20 } }}>
        <div className="mb-4 flex flex-wrap items-start justify-between gap-3">
            <div><h2 className="text-base font-semibold">{t('monitoring.resources.title')}</h2><p className="mt-1 text-xs leading-5 text-slate-500 dark:text-zinc-400">{t('monitoring.resources.subtitle')}</p></div>
            <Button icon={<ReloadOutlined />} loading={snapshot.loading} disabled={Boolean(runningJob)} onClick={() => setRefresh(value => value + 1)}>{t('monitoring.resources.refresh')}</Button>
        </div>
        <div className="mb-4 flex min-w-0 flex-col gap-3 lg:flex-row">
            <Select aria-label={t('monitoring.resources.provider')} value={query.provider} disabled={busy} showSearch optionFilterProp="label" options={[{ value: 'all', label: t('monitoring.resources.allProviders') }, ...PROVIDERS.map(provider => ({ value: provider, label: provider }))]} onChange={provider => setQuery(previous => ({ ...previous, provider, page: 1 }))} className="w-full lg:w-44" />
            <Input.Search aria-label={t('monitoring.resources.keyword')} value={keywordDraft} onChange={event => setKeywordDraft(event.target.value)} onSearch={submitKeyword} allowClear enterButton={<SearchOutlined />} placeholder={t('monitoring.resources.keywordPlaceholder')} className="w-full lg:max-w-md" size="large" />
            <Select aria-label={t('monitoring.resources.linkStatus')} value={query.linkStatus} disabled={busy} options={[
                { value: 'all', label: t('monitoring.resources.statuses.all') }, ...(['NORMAL', 'INVALID', 'SUSPECTED_INVALID', 'UNKNOWN'] as ResourceLinkStatus[]).map(value => ({ value, label: statusLabel(value, t) })),
            ]} onChange={setStatus} className="w-full lg:w-48" />
        </div>
        <div className="mb-5 grid grid-cols-2 gap-3 md:grid-cols-5" aria-label={t('monitoring.resources.summary')}>
            {cards.map(card => <button key={card.key} type="button" data-resource-summary={card.key} aria-pressed={query.linkStatus === card.key} disabled={snapshot.loading || Boolean(runningJob)} onClick={() => setStatus(card.key)} className={`rounded-xl border p-3 text-left transition hover:border-blue-400 disabled:cursor-wait ${query.linkStatus === card.key ? 'border-blue-500 ring-2 ring-blue-100 dark:ring-blue-900' : 'border-slate-200 dark:border-zinc-700'}`}>
                <span className="block text-xs text-slate-500 dark:text-zinc-400">{t(`monitoring.resources.statuses.${card.key}`)}</span><strong className={`mt-1 block text-2xl ${statusTextClass[card.key]}`}>{card.value.toLocaleString()}</strong>
            </button>)}
        </div>
        {!data && snapshot.loading && <Skeleton active paragraph={{ rows: 5 }} />}
        {snapshot.error && <Alert className="mb-4" type="error" showIcon title={t('monitoring.resources.loadError')} description={snapshot.error} action={<Button onClick={() => setRefresh(value => value + 1)}>{t('monitoring.retry')}</Button>} />}
        {repairError && <Alert className="mb-4" type="error" showIcon closable onClose={() => setRepairError(null)} title={t('monitoring.resources.repairFailed')} description={repairError} />}
        {repairResult && <Alert className="mb-4" type={repairResult.failed > 0 ? 'warning' : 'success'} showIcon closable onClose={() => setRepairResult(null)} title={t('monitoring.resources.repairDone')} description={t('monitoring.resources.repairDoneSummary', repairResult)} />}
        {(runningJob || activeJobId) && <Alert className="mb-4" type="info" showIcon title={t('monitoring.resources.repairProgress')} action={activeJobId && !runningJob ? <Button onClick={() => void resumeJob()}>{t('monitoring.resources.checkJob')}</Button> : undefined} />}
        {selectedRows.length > 0 && <div className="mb-3 flex flex-wrap items-center justify-between gap-2 rounded-lg bg-slate-50 p-3 dark:bg-zinc-900"><Text>{t('monitoring.resources.selected', { count: selectedRepairKeys.length })}</Text><Button type="primary" icon={<ToolOutlined />} loading={runningJob === 'selected-resources'} disabled={busy || selectedRepairKeys.length === 0} onClick={() => void repair(selectedRows)}>{t('monitoring.resources.repairSelected')}</Button></div>}
        {data && <Table<ResourceMonitorRecord> rowKey={record => String(record.id)} rowSelection={rowSelection} loading={snapshot.loading} dataSource={data.records} columns={columns} scroll={{ x: 1320 }} pagination={false} locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('monitoring.resources.empty')} /> }} />}
        {data && data.total > 0 && <div className="mt-5 flex flex-wrap items-center justify-between gap-3"><span className="text-xs text-slate-400">{t('monitoring.resources.pageSummary', { page: data.page, pages: data.pages, count: data.records.length, total: data.total })}</span><Space wrap><Select aria-label={t('monitoring.resources.pageSize')} value={query.size} disabled={busy} options={PAGE_SIZE_OPTIONS.map(size => ({ value: size, label: `${size} / ${t('monitoring.resources.page')}` }))} onChange={size => setQuery(previous => ({ ...previous, size, page: 1 }))} /><Pagination current={data.page} total={data.total} pageSize={query.size} showSizeChanger={false} responsive disabled={busy} onChange={page => setQuery(previous => ({ ...previous, page }))} /></Space></div>}
    </Card>;
}
