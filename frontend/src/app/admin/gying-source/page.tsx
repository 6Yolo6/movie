'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import type { Key } from 'react';
import {
    Alert,
    App,
    Button,
    Card,
    Collapse,
    Descriptions,
    Form,
    Input,
    InputNumber,
    Select,
    Space,
    Switch,
    Tabs,
    Tag,
    Typography,
} from 'antd';
import {
    CloudDownloadOutlined,
    CloudSyncOutlined,
    DatabaseOutlined,
    ReloadOutlined,
    SafetyCertificateOutlined,
    ToolOutlined,
} from '@ant-design/icons';
import LibraryTable from '@/components/admin/LibraryTable';
import MovieShortcuts from '@/components/admin/MovieShortcuts';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { apiJson } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';

const { Title } = Typography;

type Candidate = {
    typeCode: string;
    mid: string;
    title: string;
    year?: number;
    localMovie?: boolean;
    localMovieId?: string;
    resourceStatus?: string;
    activeResourceCount?: number;
    score?: number;
    seriesName?: string;
    season?: number;
};

type PublishedResource = {
    source_id: string;
    gyingResourceId?: string;
    mid: string;
    type_code: string;
    title: string;
    movie_title?: string;
    url: string;
    provider?: string;
    checkStatus?: string;
    checkMessage?: string;
    resourceId?: number;
    repairable?: boolean;
    repairStatus?: string;
    repairMode?: string;
};

type WorkflowJob = {
    jobId: string;
    type: string;
    status: string;
    result?: Record<string, unknown>;
    errors?: string[];
};

type HealthResult = {
    checked: number;
    valid: number;
    invalid: number;
    unclear: number;
    items: PublishedResource[];
};

type AccountStatus = {
    username: string;
    targetUser: string;
    passwordConfigured: boolean;
    cookieConfigured: boolean;
    source: string;
    updatedAt?: string;
};

type AccountFormValues = {
    username: string;
    targetUser: string;
    password?: string;
    cookie?: string;
    clearCookie?: boolean;
};

const delay = (milliseconds: number) => new Promise((resolve) => setTimeout(resolve, milliseconds));

const FAILURE_STATUSES = new Set(['FAILED', 'ERROR']);
const WARNING_STATUSES = new Set([
    'PARTIAL',
    'CHECK_REQUIRED',
    'NO_TRANSFERABLE_RESOURCE',
    'NO_CANDIDATE',
    'DISABLED',
    'SKIPPED',
    'UNAVAILABLE',
]);

const formatFailedItem = (entry: unknown): string | null => {
    if (!entry || typeof entry !== 'object') return null;
    const item = entry as Record<string, unknown>;
    const status = typeof item.status === 'string' ? item.status.toUpperCase() : '';
    const error = typeof item.error === 'string' ? item.error.trim() : '';
    const transferErrors = Array.isArray(item.transferErrors)
        ? item.transferErrors.map((err) => String(err ?? '').trim()).filter(Boolean)
        : [];
    const isIssue = FAILURE_STATUSES.has(status)
        || WARNING_STATUSES.has(status)
        || Boolean(error)
        || transferErrors.length > 0;
    if (!isIssue) return null;
    const labelParts = [
        typeof item.mid === 'string' && item.mid.trim() ? `[${item.mid.trim()}]` : '',
        typeof item.title === 'string' && item.title.trim() ? item.title.trim() : '',
        status ? `(${status})` : '',
    ].filter(Boolean);
    const detailParts = [
        error,
        transferErrors.length > 0 ? transferErrors.slice(0, 2).join('; ') : '',
    ].filter(Boolean);
    const prefix = labelParts.join(' ') || 'Item';
    return detailParts.length > 0 ? `${prefix}: ${detailParts.join(' | ')}` : prefix;
};

const summarizeResult = (value: Record<string, unknown>) => {
    const { items, ...summary } = value;
    if (!Array.isArray(items)) return summary;
    const failedItems = items
        .map(formatFailedItem)
        .filter((line): line is string => Boolean(line))
        .slice(0, 10);
    return failedItems.length > 0
        ? { ...summary, itemCount: items.length, failedItems }
        : { ...summary, itemCount: items.length };
};

const classifyResultOutcome = (summary: Record<string, unknown>): 'error' | 'warning' | 'success' => {
    const status = typeof summary.status === 'string' ? summary.status.toUpperCase() : '';
    if (FAILURE_STATUSES.has(status) || Number(summary.failed || 0) > 0) return 'error';
    if (
        WARNING_STATUSES.has(status)
        || Number(summary.partial || 0) > 0
        || (Array.isArray(summary.failedItems) && summary.failedItems.length > 0)
    ) {
        return 'warning';
    }
    return 'success';
};

const resultFieldKeys: Record<string, string> = {
    status: 'gyingResultStatus',
    checked: 'gyingResultChecked',
    valid: 'gyingResultValid',
    invalid: 'gyingResultInvalid',
    unclear: 'gyingResultUnclear',
    repaired: 'gyingResultRepaired',
    reshared: 'gyingResultReshared',
    retransferred: 'gyingResultRetransferred',
    skipped: 'gyingResultSkipped',
    imported: 'gyingResultImported',
    partial: 'gyingResultPartial',
    failed: 'gyingResultFailed',
    requested: 'gyingResultRequested',
    notFound: 'gyingResultNotFound',
    itemCount: 'gyingResultItemCount',
    failedItems: 'gyingResultFailedItems',
    errors: 'gyingResultErrors',
    transferErrors: 'gyingResultTransferErrors',
};

export default function GyingSourcePage() {
    const { token } = useAuthStore();
    const { message } = App.useApp();
    const { t } = useTranslation();
    // Language changes should translate feedback without refetching data over edits.
    const tRef = useRef(t);
    useEffect(() => { tRef.current = t; }, [t]);
    const [accountForm] = Form.useForm<AccountFormValues>();
    const [tab, setTab] = useState(() => {
        const key = new URLSearchParams(window.location.search).get('tab');
        return key && ['recent', 'catalog', 'metadata', 'trailers', 'health', 'account'].includes(key)
            ? key : window.location.hash === '#health' ? 'health' : 'recent';
    });
    const [catalogRevision, setCatalogRevision] = useState(0);
    const [catalogReady, setCatalogReady] = useState('');
    const [catalogError, setCatalogError] = useState(false);
    const candidatesRequest = useRef(0);
    const jobLock = useRef(false);
    const [recent, setRecent] = useState<Candidate[]>([]);
    const [catalog, setCatalog] = useState<Candidate[]>([]);
    const [catalogType, setCatalogType] = useState('mv');
    const [catalogPage, setCatalogPage] = useState(1);
    const [trailers, setTrailers] = useState<Candidate[]>([]);
    const [health, setHealth] = useState<HealthResult | null>(null);
    const [loadingLists, setLoadingLists] = useState(false);
    const [running, setRunning] = useState('');
    const [result, setResult] = useState<Record<string, unknown> | null>(null);
    const [trailerLimit, setTrailerLimit] = useState(10);
    const [healthLimit, setHealthLimit] = useState(200);
    const [account, setAccount] = useState<AccountStatus | null>(null);
    const [accountLoading, setAccountLoading] = useState(false);
    const [selectedRecentKeys, setSelectedRecentKeys] = useState<Key[]>([]);
    const [healthSourceIds, setHealthSourceIds] = useState('');
    const [metadataType, setMetadataType] = useState('mv');
    const [metadataIds, setMetadataIds] = useState('');

    const renderResultValue = (value: unknown) => {
        if (Array.isArray(value)) {
            return value.length > 0 ? value.map(String).join('\n') : t('gyingResultNone');
        }
        if (value && typeof value === 'object') return JSON.stringify(value);
        if (typeof value === 'boolean') return value ? t('yes') : t('no');
        return String(value ?? t('gyingResultNone'));
    };

    const requestJson = useCallback(async <T,>(path: string, options?: RequestInit): Promise<T> => {
        if (!token) throw new Error(tRef.current('adminAccessRequired'));
        return apiJson<T>(path, {
            ...options,
            headers: {
                Authorization: `Bearer ${token}`,
                ...(options?.headers || {}),
            },
        }, tRef.current('operationFailed'));
    }, [token]);

    const loadCandidates = useCallback(async () => {
        if (!token) return;
        const request = ++candidatesRequest.current;
        setLoadingLists(true);
        try {
            const [recentRows, trailerRows] = await Promise.all([
                requestJson<Candidate[]>('/api/admin/gying-source/candidates/recent?limit=36'),
                requestJson<Candidate[]>('/api/admin/gying-source/candidates/trailers?limit=50'),
            ]);
            if (request !== candidatesRequest.current) return;
            const currentIds = new Set(recentRows.map(item => item.typeCode + '-' + item.mid));
            setSelectedRecentKeys(keys => keys.filter(key => currentIds.has(String(key))));
            setRecent(recentRows);
            setTrailers(trailerRows);
        } catch (error) {
            message.error(error instanceof Error ? error.message : tRef.current('operationFailed'));
        } finally {
            if (request === candidatesRequest.current) setLoadingLists(false);
        }
    }, [message, requestJson, token]);

    const catalogQuery = new URLSearchParams({ typeCode: catalogType, sort: 'score', page: String(catalogPage), limit: '30' }).toString();
    const catalogKey = catalogQuery + ':' + catalogRevision;
    const catalogLoading = catalogKey !== catalogReady;
    const refreshCatalog = () => setCatalogRevision(value => value + 1);
    useEffect(() => {
        if (!token || tab !== 'catalog') return;
        const controller = new AbortController();
        requestJson<Candidate[]>('/api/admin/gying-source/candidates/catalog?' + catalogQuery, { signal: controller.signal })
            .then(rows => {
                if (controller.signal.aborted) return;
                setCatalog(rows); setCatalogError(false); setCatalogReady(catalogKey);
            }).catch(() => {
                if (controller.signal.aborted) return;
                setCatalog([]); setCatalogError(true); setCatalogReady(catalogKey);
            });
        return () => controller.abort();
    }, [catalogKey, catalogQuery, requestJson, tab, token]);

    const loadAccount = useCallback(async () => {
        if (!token) return;
        try {
            const data = await requestJson<AccountStatus>('/api/admin/gying-source/account');
            setAccount(data);
            accountForm.setFieldsValue({
                username: data.username,
                targetUser: data.targetUser,
                password: undefined,
                cookie: undefined,
                clearCookie: false,
            });
        } catch (error) {
            message.error(error instanceof Error ? error.message : tRef.current('operationFailed'));
        }
    }, [accountForm, message, requestJson, token]);

    useEffect(() => {
        if (!token) return;
        loadCandidates();
        loadAccount();
    }, [loadAccount, loadCandidates, token]);



    const saveAccount = async (values: AccountFormValues) => {
        setAccountLoading(true);
        try {
            const payload: Record<string, unknown> = {
                username: values.username,
                targetUser: values.targetUser,
                clearCookie: Boolean(values.clearCookie),
            };
            if (values.password) payload.password = values.password;
            if (values.cookie) payload.cookie = values.cookie;
            const data = await requestJson<AccountStatus>('/api/admin/gying-source/account', {
                method: 'PUT',
                body: JSON.stringify(payload),
            });
            setAccount(data);
            accountForm.setFieldsValue({ password: undefined, cookie: undefined, clearCookie: false });
            message.success(t('gyingSourceAccountSaved'));
            await loadCandidates();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setAccountLoading(false);
        }
    };

    const waitForJob = async (jobId: string) => {
        for (let attempt = 0; attempt < 180; attempt += 1) {
            const job = await requestJson<WorkflowJob>(`/api/admin/gying-source/jobs/${jobId}`);
            if (job.status === 'SUCCEEDED') return job;
            if (job.status === 'FAILED') {
                throw new Error(job.errors?.join('; ') || t('operationFailed'));
            }
            await delay(1500);
        }
        throw new Error(t('gyingSourceJobTimeout'));
    };

    const startJob = async (key: string, path: string, options?: RequestInit) => {
        if (jobLock.current || running) return null;
        jobLock.current = true;
        setRunning(key);
        setResult(null);
        try {
            const started = await requestJson<WorkflowJob>(path, { method: 'POST', ...options });
            const completed = await waitForJob(started.jobId);
            const summary = summarizeResult(completed.result || {});
            setResult(summary);
            const outcome = classifyResultOutcome(summary);
            if (outcome === 'error') {
                message.error(t('gyingSourceActionFailed'));
            } else if (outcome === 'warning') {
                message.warning(t('gyingSourceActionPartial'));
            } else {
                message.success(t('gyingSourceActionSucceeded'));
            }
            refreshCatalog();
            await loadCandidates();
            return completed;
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
            return null;
        } finally {
            jobLock.current = false;
            setRunning('');
        }
    };

    const ensureMetadataByIds = () => {
        const mids = Array.from(new Set(
            metadataIds.split(/[\s,，;；]+/).map((value) => value.trim()).filter(Boolean),
        )).slice(0, 60);
        if (!mids.length) {
            message.warning(t('gyingSourceMetadataIdsRequired'));
            return;
        }
        return startJob(
            'metadata-only-by-ids',
            '/api/admin/gying-source/metadata/ensure',
            { body: JSON.stringify({ typeCode: metadataType, mids }) },
        );
    };

    const ensureMovie = (candidate: Pick<Candidate, 'typeCode' | 'mid'>) => startJob(
        `ensure-${candidate.typeCode}-${candidate.mid}`,
        `/api/admin/gying-source/movies/${candidate.typeCode}/${candidate.mid}/ensure`,
    );

    const ensureSelectedRecent = async () => {
        const selected = new Set(selectedRecentKeys.map(String));
        const candidates = recent
            .filter((item) => selected.has(`${item.typeCode}-${item.mid}`))
            .map(({ typeCode, mid }) => ({ typeCode, mid }));
        if (!candidates.length) {
            message.warning(t('gyingSourceSelectRecentFirst'));
            return;
        }
        const completed = await startJob(
            'ensure-recent-batch',
            '/api/admin/gying-source/recent/ensure',
            { body: JSON.stringify(candidates) },
        );
        if (completed) setSelectedRecentKeys([]);
    };

    const ensureSeasons = (movieId: string) => startJob(
        `seasons-${movieId}`,
        `/api/admin/gying-source/movies/${movieId}/seasons/ensure?maxPages=20`,
    );

    const checkPublished = async () => {
        setRunning('check-published');
        setResult(null);
        try {
            const started = await requestJson<WorkflowJob>(
                `/api/admin/gying-source/published-resources/check?limit=${healthLimit}`,
                { method: 'POST' },
            );
            const completed = await waitForJob(started.jobId);
            const data = completed.result as unknown as HealthResult;
            setHealth(data);
            setResult(summarizeResult(completed.result || {}));
            message.success(t('gyingSourceCheckDone', data));
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setRunning('');
        }
    };

    const repairPublished = async () => {
        const completed = await startJob(
            'repair-published',
            `/api/admin/gying-source/published-resources/repair?limit=${healthLimit}`,
        );
        if (completed?.result) {
            const repair = completed.result as Record<string, unknown>;
            setHealth((current) => current ? {
                ...current,
                items: (repair.items as PublishedResource[]) || current.items,
            } : null);
        }
    };

    const syncPublished = () => startJob(
        'sync-published',
        `/api/admin/gying-source/published-resources/sync?limit=${healthLimit}`,
    );

    const parsedHealthSourceIds = Array.from(new Set(
        healthSourceIds.split(/[\s,，;；]+/).map((value) => value.trim()).filter(Boolean),
    ));

    const repairPublishedByIds = async (single: boolean) => {
        const sourceIds = parsedHealthSourceIds;
        if (!sourceIds.length || (single && sourceIds.length !== 1)) {
            message.warning(t(single ? 'gyingSourceSingleIdRequired' : 'gyingSourceIdsRequired'));
            return;
        }
        const key = single ? 'repair-published-single' : 'repair-published-batch';
        const completed = await startJob(
            key,
            '/api/admin/gying-source/published-resources/repair-by-ids',
            { body: JSON.stringify(sourceIds) },
        );
        if (completed?.result) {
            const repair = completed.result as Record<string, unknown>;
            const items = (repair.items as PublishedResource[]) || [];
            setHealth({
                checked: Number(repair.checked || items.length),
                valid: Number(repair.valid || 0),
                invalid: Number(repair.invalid || 0),
                unclear: Number(repair.unclear || 0),
                items,
            });
        }
    };

    const statusTag = (record: Candidate) => {
        if (!record.localMovie) return <Tag>{t('gyingSourceNotInLibrary')}</Tag>;
        if (record.resourceStatus === 'AVAILABLE') return <Tag color="green">{t('movieResourceStatus.AVAILABLE')}</Tag>;
        if (record.resourceStatus === 'TRAILER') return <Tag color="orange">{t('movieResourceStatus.TRAILER')}</Tag>;
        return <Tag>{record.resourceStatus || t('unknown')}</Tag>;
    };

    const candidateColumns: ColumnsType<Candidate> = [
        {
            title: t('movieTitle'),
            dataIndex: 'title',
            render: (value: string, record) => (
                <div><a href={`https://www.xn--wcv59z.com/${record.typeCode}/${record.mid}`} target="_blank" rel="noreferrer">
                    {value || record.mid}
                </a>
                {record.localMovieId && <MovieShortcuts from="source" movieId={record.localMovieId} />}
                </div>
            ),
        },
        {
            title: t('category'),
            dataIndex: 'typeCode',
            width: 90,
            render: (value: string) => <Tag>{value.toUpperCase()}</Tag>,
        },
        {
            title: t('resourceStatus'),
            key: 'resourceStatus',
            width: 140,
            render: (_: unknown, record) => statusTag(record),
        },
        {
            title: t('resourceCount'),
            dataIndex: 'activeResourceCount',
            width: 100,
            render: (value?: number) => value ?? 0,
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 260,
            render: (_: unknown, record) => {
                const key = `ensure-${record.typeCode}-${record.mid}`;
                const seasonKey = `seasons-${record.localMovieId}`;
                return (
                    <Space wrap size={4}>
                        <Button
                            type="primary"
                            size="small"
                            icon={<CloudSyncOutlined />}
                            loading={running === key}
                            disabled={Boolean(running && running !== key)}
                            onClick={() => ensureMovie(record)}
                        >
                            {t('gyingSourceEnsureAction')}
                        </Button>
                        {record.localMovieId && (
                            <Button
                                size="small"
                                icon={<DatabaseOutlined />}
                                loading={running === seasonKey}
                                disabled={Boolean(running && running !== seasonKey)}
                                onClick={() => ensureSeasons(record.localMovieId!)}
                            >
                                {t('gyingSourceEnsureSeasons')}
                            </Button>
                        )}
                    </Space>
                );
            },
        },
    ];

    const healthColumns: ColumnsType<PublishedResource> = [
        {
            title: t('gyingResourceId'),
            dataIndex: 'gyingResourceId',
            width: 150,
            render: (value: string | undefined, record) => {
                const resourceId = value || `${record.type_code}/${record.mid}`;
                return <Typography.Text copyable>{resourceId}</Typography.Text>;
            },
        },
        {
            title: t('movieTitle'),
            dataIndex: 'movie_title',
            width: 180,
            render: (value: string, record) => value || record.mid,
        },
        {
            title: t('resourceName'),
            dataIndex: 'title',
            ellipsis: true,
        },
        {
            title: t('provider'),
            dataIndex: 'provider',
            width: 110,
            render: (value?: string) => <Tag>{value || '-'}</Tag>,
        },
        {
            title: t('status'),
            dataIndex: 'checkStatus',
            width: 120,
            render: (value?: string) => {
                if (value === 'VALID') return <Tag color="green">{t('normal')}</Tag>;
                if (value === 'INVALID') return <Tag color="red">{t('invalid')}</Tag>;
                return <Tag color="orange">{t('unknown')}</Tag>;
            },
        },
        {
            title: t('gyingSourceRepairability'),
            dataIndex: 'repairable',
            width: 120,
            render: (value: boolean | undefined, record) => (
                <Tag color={record.repairStatus === 'REPAIRED' ? 'green' : value ? 'blue' : 'default'}>
                    {record.repairStatus === 'REPAIRED'
                        ? t('gyingSourceRepaired')
                        : record.repairMode === 'RESHARE'
                            ? t('gyingSourceRepairable')
                            : record.repairMode === 'RETRANSFER'
                                ? t('gyingSourceRetransferable')
                                : t('gyingSourceNotRepairable')}
                </Tag>
            ),
        },
    ];

    const recentTab = (
        <div>
            <Form
                layout="inline"
                initialValues={{ typeCode: 'mv' }}
                onFinish={(values: { typeCode: string; mid: string }) => ensureMovie(values)}
                className="mb-5"
            >
                <Form.Item name="typeCode" rules={[{ required: true }]}>
                    <Select
                        style={{ width: 110 }}
                        options={[
                            { value: 'mv', label: t('movies') },
                            { value: 'tv', label: t('tvShows') },
                            { value: 'ac', label: t('anime') },
                        ]}
                    />
                </Form.Item>
                <Form.Item name="mid" rules={[{ required: true }]}>
                    <Input placeholder={t('gyingMovieId')} maxLength={64} />
                </Form.Item>
                <Form.Item>
                    <Button type="primary" htmlType="submit" icon={<CloudSyncOutlined />} disabled={Boolean(running)}>
                        {t('gyingSourceEnsureAction')}
                    </Button>
                </Form.Item>
                <Button icon={<ReloadOutlined />} loading={loadingLists} onClick={loadCandidates}>
                    {t('refresh')}
                </Button>
            </Form>
            <Space className="mb-4" wrap>
                <Button
                    type="primary"
                    icon={<CloudSyncOutlined />}
                    loading={running === 'ensure-recent-batch'}
                    disabled={loadingLists || !selectedRecentKeys.length || Boolean(running && running !== 'ensure-recent-batch')}
                    onClick={ensureSelectedRecent}
                >
                    {t('gyingSourceEnsureSelectedRecent')}
                </Button>
                {selectedRecentKeys.length > 0 && <Button disabled={!!running} onClick={() => setSelectedRecentKeys([])}>{t('clearSelection')}</Button>}
                <Typography.Text type="secondary">
                    {t('selectedCount', { count: selectedRecentKeys.length })}
                </Typography.Text>
            </Space>
            <LibraryTable<Candidate>
                highlights={['title', 'typeCode', 'resourceStatus', 'activeResourceCount']}
                rowKey={(record) => `${record.typeCode}-${record.mid}`}
                columns={candidateColumns}
                dataSource={recent}
                loading={loadingLists}
                rowSelection={{
                    selectedRowKeys: selectedRecentKeys,
                    onChange: setSelectedRecentKeys,
                    preserveSelectedRowKeys: true,
                }}
                pagination={{ pageSize: 12 }}
                scroll={{ x: 760 }}
            />
        </div>
    );

    const catalogTab = (
        <div>
            <Space className="mb-5" wrap>
                <Select
                    value={catalogType}
                    style={{ width: 130 }}
                    options={[
                        { value: 'mv', label: t('movies') },
                        { value: 'tv', label: t('tvShows') },
                        { value: 'ac', label: t('anime') },
                    ]}
                    onChange={(value) => {
                        setCatalogType(value);
                        setCatalogPage(1);
                    }}
                />
                <InputNumber
                    min={1}
                    max={500}
                    aria-label={t('filmTools.catalogPage')}
                    precision={0}
                    value={catalogPage}
                    onChange={(value) => setCatalogPage(value || 1)}
                />
                <Button icon={<ReloadOutlined />} loading={catalogLoading} onClick={refreshCatalog}>
                    {t('refresh')}
                </Button>
                <Button
                    type="primary"
                    icon={<DatabaseOutlined />}
                    loading={running === 'ensure-catalog'}
                    disabled={catalogLoading || catalogError || !catalog.length || Boolean(running)}
                    onClick={() => startJob(
                        'ensure-catalog',
                        `/api/admin/gying-source/catalog/ensure?typeCode=${catalogType}&sort=score&page=${catalogPage}&limit=30`,
                    )}
                >
                    {t('gyingSourceIngestCatalogPage')}
                </Button>
            </Space>
            <LibraryTable<Candidate>
                highlights={['title', 'typeCode', 'resourceStatus', 'activeResourceCount']}
                rowKey={(record) => `${record.typeCode}-${record.mid}`}
                columns={candidateColumns}
                dataSource={catalogLoading ? [] : catalog}
                loading={catalogLoading}
                locale={catalogError && !catalogLoading ? { emptyText: <Alert type="error" showIcon title={t('moviesLoadFailed')}
                    action={<Button onClick={refreshCatalog}>{t('retry')}</Button>} /> } : undefined}
                pagination={false}
                scroll={{ x: 900 }}
            />
        </div>
    );

    const metadataTab = (
        <div className="max-w-3xl">
            <Alert
                className="mb-5"
                type="info"
                showIcon
                message={t('gyingSourceMetadataTitle')}
                description={t('gyingSourceMetadataDescription')}
            />
            <Space direction="vertical" size="middle" className="w-full">
                <Space wrap>
                    <Select
                        value={metadataType}
                        style={{ width: 130 }}
                        options={[
                            { value: 'mv', label: t('movies') },
                            { value: 'tv', label: t('tvShows') },
                            { value: 'ac', label: t('anime') },
                        ]}
                        onChange={setMetadataType}
                    />
                    <Button
                        type="primary"
                        icon={<DatabaseOutlined />}
                        loading={running === 'metadata-only-by-ids'}
                        disabled={Boolean(running && running !== 'metadata-only-by-ids')}
                        onClick={ensureMetadataByIds}
                    >
                        {t('gyingSourceMetadataSyncAction')}
                    </Button>
                </Space>
                <Input.TextArea
                    value={metadataIds}
                    onChange={(event) => setMetadataIds(event.target.value)}
                    rows={6}
                    maxLength={4000}
                    showCount
                    placeholder={t('gyingSourceMetadataIdsPlaceholder')}
                />
                <Typography.Text type="secondary">{t('gyingSourceMetadataLimit')}</Typography.Text>
            </Space>
        </div>
    );

    const trailerTab = (
        <div>
            <Space className="mb-5" wrap>
                <InputNumber min={1} max={30} value={trailerLimit} onChange={(value) => setTrailerLimit(value || 10)} />
                <Button
                    type="primary"
                    icon={<CloudDownloadOutlined />}
                    loading={running === 'ensure-trailers'}
                    disabled={Boolean(running && running !== 'ensure-trailers')}
                    onClick={() => startJob(
                        'ensure-trailers',
                        `/api/admin/gying-source/trailers/ensure?limit=${trailerLimit}`,
                    )}
                >
                    {t('gyingSourceEnsureTrailers')}
                </Button>
                <Button icon={<ReloadOutlined />} loading={loadingLists} onClick={loadCandidates}>
                    {t('refresh')}
                </Button>
            </Space>
            <LibraryTable<Candidate>
                highlights={['title', 'typeCode', 'resourceStatus', 'activeResourceCount']}
                rowKey={(record) => `${record.typeCode}-${record.mid}`}
                columns={candidateColumns}
                dataSource={trailers}
                loading={loadingLists}
                pagination={{ pageSize: 12 }}
                scroll={{ x: 760 }}
            />
        </div>
    );

    const healthTab = (
        <div>
            <Space className="mb-5" wrap>
                <InputNumber min={1} max={500} value={healthLimit} onChange={(value) => setHealthLimit(value || 200)} />
                <Button
                    type="primary"
                    icon={<SafetyCertificateOutlined />}
                    loading={running === 'check-published'}
                    disabled={Boolean(running && running !== 'check-published')}
                    onClick={checkPublished}
                >
                    {t('gyingSourceCheckPublished')}
                </Button>
                <Button
                    danger
                    icon={<ToolOutlined />}
                    loading={running === 'repair-published'}
                    disabled={Boolean(running && running !== 'repair-published')}
                    onClick={repairPublished}
                >
                    {t('gyingSourceRepairPublished')}
                </Button>
                <Button
                    icon={<CloudDownloadOutlined />}
                    loading={running === 'sync-published'}
                    disabled={Boolean(running && running !== 'sync-published')}
                    onClick={syncPublished}
                >
                    {t('gyingSourceSyncPublished')}
                </Button>
            </Space>
            <div className="mb-5 border-t border-gray-200 pt-4 dark:border-gray-800">
                <Typography.Title level={5}>{t('gyingSourceRepairByIdTitle')}</Typography.Title>
                <Space direction="vertical" className="w-full" size="middle">
                    <Input.TextArea
                        value={healthSourceIds}
                        rows={3}
                        maxLength={10000}
                        placeholder={t('gyingSourceRepairIdsPlaceholder')}
                        onChange={(event) => setHealthSourceIds(event.target.value)}
                    />
                    <Space wrap>
                        <Button
                            danger
                            icon={<ToolOutlined />}
                            loading={running === 'repair-published-single'}
                            disabled={parsedHealthSourceIds.length !== 1 || Boolean(running && running !== 'repair-published-single')}
                            onClick={() => repairPublishedByIds(true)}
                        >
                            {t('gyingSourceRepairSingleId')}
                        </Button>
                        <Button
                            danger
                            icon={<ToolOutlined />}
                            loading={running === 'repair-published-batch'}
                            disabled={!parsedHealthSourceIds.length || parsedHealthSourceIds.length > 100 || Boolean(running && running !== 'repair-published-batch')}
                            onClick={() => repairPublishedByIds(false)}
                        >
                            {t('gyingSourceRepairBatchIds', { count: parsedHealthSourceIds.length })}
                        </Button>
                    </Space>
                </Space>
            </div>
            {health && (
                <Space className="mb-4" wrap>
                    <Tag>{t('gyingSourceCheckedCount', { count: health.checked })}</Tag>
                    <Tag color="green">{t('normal')}: {health.valid}</Tag>
                    <Tag color="red">{t('invalid')}: {health.invalid}</Tag>
                    <Tag color="orange">{t('unknown')}: {health.unclear}</Tag>
                </Space>
            )}
            <LibraryTable<PublishedResource>
                highlights={['movie_title', 'title', 'provider', 'checkStatus', 'repairable']}
                rowKey="source_id"
                columns={healthColumns}
                dataSource={health?.items || []}
                loading={running === 'check-published'}
                pagination={{ pageSize: 20 }}
                scroll={{ x: 950 }}
            />
        </div>
    );

    const accountTab = (
        <div className="max-w-2xl">
            {account && (
                <Space className="mb-5" wrap>
                    <Tag color="blue">{account.username || '-'}</Tag>
                    <Tag>{account.targetUser || '-'}</Tag>
                    <Tag color={account.passwordConfigured ? 'green' : 'red'}>
                        {t(account.passwordConfigured ? 'gyingSourcePasswordConfigured' : 'gyingSourcePasswordMissing')}
                    </Tag>
                    <Tag color={account.cookieConfigured ? 'green' : 'default'}>
                        {t(account.cookieConfigured ? 'gyingSourceCookieConfigured' : 'gyingSourceCookieMissing')}
                    </Tag>
                    <Tag>{account.source}</Tag>
                </Space>
            )}
            <Form form={accountForm} layout="vertical" onFinish={saveAccount}>
                <Form.Item name="username" label={t('username')} rules={[{ required: true }]}>
                    <Input autoComplete="off" />
                </Form.Item>
                <Form.Item name="targetUser" label={t('gyingSourceTargetUser')} rules={[{ required: true }]}>
                    <Input autoComplete="off" />
                </Form.Item>
                <Form.Item name="password" label={t('password')}>
                    <Input.Password autoComplete="new-password" placeholder={t('gyingSourceKeepPassword')} />
                </Form.Item>
                <Form.Item name="cookie" label="Cookie">
                    <Input.TextArea rows={3} placeholder={t('gyingSourceKeepCookie')} />
                </Form.Item>
                <Form.Item name="clearCookie" label={t('gyingSourceClearCookie')} valuePropName="checked">
                    <Switch />
                </Form.Item>
                <Button type="primary" htmlType="submit" loading={accountLoading}>
                    {t('save')}
                </Button>
            </Form>
        </div>
    );

    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="container mx-auto max-w-6xl px-4 py-8 lg:px-8">
                <Card>
                    <Title level={2} className="!mb-6">{t('gyingSourceTitle')}</Title>
                    <div className="flex flex-wrap items-center gap-3" role="status">
                        {running && <Tag color="processing">{t('filmTools.progress')}</Tag>}
                        {result && <a className="mb-2 text-[var(--accent)]" href="#source-result">{t('filmTools.review')}</a>}
                    </div>
                    <Tabs className="adminSections"
                        activeKey={tab}
                        onChange={key => {
                            const url = new URL(window.location.href);
                            url.hash = '';
                            url.searchParams.set('tab', key);
                            window.history.replaceState(null, '', url);
                            setTab(key);
                        }}
                        items={[
                            { key: 'recent', label: t('gyingSourceRecentTab'), children: recentTab },
                            { key: 'catalog', label: t('gyingSourceCatalogTab'), children: catalogTab },
                            { key: 'metadata', label: t('gyingSourceMetadataTab'), children: metadataTab },
                            { key: 'trailers', label: t('gyingSourceTrailerTab'), children: trailerTab },
                            { key: 'health', label: t('gyingSourceHealthTab'), children: healthTab },
                            { key: 'account', label: t('gyingSourceAccountTab'), children: accountTab },
                        ]}
                    />
                    {result && (
                        <Alert id="source-result"
                            className="mt-6"
                            type={classifyResultOutcome(result)}
                            showIcon
                            message={t('gyingSourceLastResult')}
                            description={(
                                <div className="mt-3">
                                    <Descriptions
                                        size="small"
                                        bordered
                                        column={{ xs: 1, sm: 2, lg: 3 }}
                                        items={Object.entries(result).map(([key, value]) => ({
                                            key,
                                            label: resultFieldKeys[key] ? t(resultFieldKeys[key]) : key,
                                            children: <span className="whitespace-pre-wrap break-all">{renderResultValue(value)}</span>,
                                        }))}
                                    />
                                    <Collapse
                                        className="mt-3"
                                        ghost
                                        items={[{
                                            key: 'raw',
                                            label: t('gyingResultTechnicalDetails'),
                                            children: <pre className="m-0 max-h-72 overflow-auto text-xs">{JSON.stringify(result, null, 2)}</pre>,
                                        }]}
                                    />
                                </div>
                            )}
                        />
                    )}
                </Card>
            </div>
        </div>
    );
}
