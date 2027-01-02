'use client';

import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import {
    Alert,
    App,
    Button,
    Card,
    Col,
    Descriptions,
    Empty,
    Form,
    Grid,
    Input,
    InputNumber,
    Row,
    Select,
    Space,
    Statistic,
    Switch,
    Table,
    Tabs,
    Tag,
    Tooltip,
    Typography,
} from 'antd';
import {
    ApiOutlined,
    CloudSyncOutlined,
    DatabaseOutlined,
    PlayCircleOutlined,
    ReloadOutlined,
    SaveOutlined,
    SearchOutlined,
    ShareAltOutlined,
    QuestionCircleOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';
import LibraryTable from '@/components/admin/LibraryTable';
import { readMovieId } from '@/components/admin/MovieShortcuts';
import useAdminPage from '@/components/admin/useAdminPage';
import type { MovieMetadata } from '@/types';
import MovieDiscoveryPanel, { type DiscoveryCandidate, type DiscoveryFormValues, type DiscoverySummary, type SaveOutcome } from './MovieDiscoveryPanel';
import CopyableError from '@/components/admin/CopyableError';
import MetadataCrawlRanges from '@/components/admin/MetadataCrawlRanges';
import DriveWorkflowSettings from '@/components/admin/DriveWorkflowSettings';
import DriveBackupAccounts from '@/components/admin/DriveBackupAccounts';
import DuplicateMovieScanner from '@/components/admin/DuplicateMovieScanner';
import {
    baiduBackfillSettings, baiduBackfillStatus, baiduSessionStatus, canConfigureCloudDrive, cloudDriveWorkflowUpdate,
    type BaiduBackfillDeferRequest, type BaiduBackfillSettings, type BaiduBackfillStatus, type BaiduSessionStatus, type CloudDriveProvider,
    type CloudDriveTransferResult, type CloudDriveWorkflow, type CloudDriveWorkflowUpdate,
} from '@/lib/cloudDriveWorkflows';

const { Title, Text } = Typography;
const MISSING_RESOURCE_BATCH_LIMIT = 20;
const subscribeToHydration = () => () => {};

interface ApiEnvelope<T> {
    code?: string;
    message?: string;
    data?: T;
}

interface MetadataCrawlProgress {
    provider: string;
    source: string;
    startPage: number;
    endPage: number;
    nextPage: number;
    nextItem: number;
    status: string;
    taskId?: number | null;
    observedTotalPages?: number | null;
    availability?: 'EMPTY_RANGE' | 'RANGE_EXHAUSTED' | 'AVAILABLE';
    nextCheckAt?: string | null;
}

interface WeeklyTransferSchedule {
    typeCode: 'mv' | 'tv' | 'ac';
    enabled: boolean;
    intervalDays: number;
    maxItems: number;
    nextRunAt?: string;
    lastRunAt?: string;
    lastStatus?: string;
    lastTaskId?: number;
}

interface ResourceHubConfig {
    driveWorkflows?: CloudDriveWorkflow[];
    weeklyTransferSchedules?: WeeklyTransferSchedule[];
    metadataCrawlProgress?: MetadataCrawlProgress[];
    xunleiAuthorizationConfigured: boolean;
    xunleiAuthorizationExpiresAt?: string | null;
    xunleiAuthorizationExpired?: boolean;
    xunleiCaptchaConfigured: boolean;
    enabled: boolean;
    autoApprove: boolean;
    tmdbConfigured: boolean;
    tmdbAutoSyncEnabled: boolean;
    tmdbAutoSyncUpdatesOnly?: boolean;
    tmdbAutoSyncSources: string;
    tmdbAutoSyncRanges?: Record<string, { startPage: number; endPage: number }>;
    tmdbAutoSyncPage: number;
    tmdbAutoSyncEndPage: number;
    tmdbAutoSyncMaxItems: number;
    tmdbAutoSyncIntervalHours: number;
    tmdbAutoDiscoveryEnabled: boolean;
    tmdbDiscoveryMaxResults: number;
    tmdbDiscoveryCooldownHours: number;
    gyingDiscoveryEnabled: boolean;
    gyingAutoSyncEnabled: boolean;
    gyingAutoSyncUpdatesOnly?: boolean;
    gyingAutoSyncSources: string;
    gyingAutoSyncPausedSources?: Record<string, boolean>;
    gyingAutoSyncRanges?: Record<string, { startPage: number; endPage: number }>;
    gyingAutoSyncPage: number;
    gyingAutoSyncEndPage: number;
    gyingAutoSyncMaxItems: number;
    gyingAutoSyncIntervalHours: number;
    tvmazeAutoSyncEnabled?: boolean;
    tvmazeAutoSyncMaxItems?: number;
    tvmazeAutoSyncIntervalHours?: number;
    tvmazeSyncProgress?: {
        taskId: number; status: string; checkedAt?: string; window?: string;
        attempted: number; processed: number; skipped: number; pending: number;
        deferred: number; exhausted: number; coverageGap: boolean;
        failed?: number; yearReview?: number;
    } | null;
    workerEnabled: boolean;
    workerFixedDelayMs: number;
    workerTaskLimit: number;
    workerQuarkLimit: number;
    workerPublishLimit: number;
    discoveredRetryEnabled: boolean;
    discoveredRetryLimit: number;
    discoveredRetryDelayMs: number;
    discoveredRetryCron: string;
}

type ResourceHubConfigFormValues = Omit<ResourceHubConfig, 'tmdbAutoSyncSources' | 'gyingAutoSyncSources' | 'driveWorkflows'> & {
    tmdbAutoSyncSources: string[];
    gyingAutoSyncSources: string[];
};

interface XunleiCredentialFormValues {
    xunleiAuthorization?: string;
    xunleiCaptchaToken?: string;
}

interface WorkerStatus {
    enabled: boolean;
    running: boolean;
    fixedDelayMs: number;
    taskLimit: number;
    quarkLimit: number;
    publishLimit: number;
}

interface Overview {
    enabled: boolean;
    autoApprove: boolean;
    tmdbConfigured: boolean;
    pansouBaseUrl: string;
    pansouApiBaseUrl: string;
    pansouApiConfigured: boolean;
    quarkBaseUrl: string;
    config: ResourceHubConfig;
    worker: WorkerStatus;
    taskStatusCounts: Record<string, number>;
    discoveredCount: number;
    savedDiscoveryCount: number;
    pendingQuarkTransfers: number;
    collectionStats: {
        tmdbMovies: number;
        tmdbSyncedLast24Hours: number;
        tmdbCreatedLast24Hours: number;
        tmdbTasksLast24Hours: number;
        tmdbSucceededLast24Hours: number;
        tmdbFailedLast24Hours: number;
        discoveriesLast24Hours: number;
        savedDiscoveriesLast24Hours: number;
        resourcesSavedLast24Hours: number;
        latestTmdbTaskAt?: string;
        latestTmdbTaskSource?: string;
        latestTmdbTaskStatus?: string;
        nextTmdbRunAt?: string;
    };
}

interface PageResult<T> {
    records: T[];
    total: number;
    current: number;
    size: number;
}

interface ResourceHubTask {
    id: number;
    taskType: string;
    movieId?: string;
    keyword?: string;
    source?: string;
    status: string;
    attempts?: number;
    lastError?: string;
    scheduledAt?: string;
    createdAt?: string;
    payload?: string | null;
}

interface DiscoveryResult {
    id: number;
    movieId: string;
    source: string;
    title?: string;
    provider?: string;
    quality?: string;
    fileSize?: string;
    status: string;
    failureReason?: string;
    originalUrl?: string;
    shareUrl?: string;
    resourceLinkId?: number;
    createdAt?: string;
}

interface TmdbSyncResult {
    status: string;
    requested: number;
    processed: number;
    inserted: number;
    updated: number;
    failed: number;
    errors?: string[];
}

interface MissingResourceMovie {
    id: string;
    title: string;
    category?: string;
    year?: number;
    resourceStatus?: string;
    updatedAt?: string;
}

interface InvalidResourceCheck {
    id: number;
    movieId?: string;
    movieTitle?: string;
    status?: string;
    linkStatus?: string;
    transferStatus?: string;
    folderState?: string;
    folderItemCount?: number;
    savedPath?: string;
    lastCheckError?: string;
    nextAction?: string;
    validatedAt?: string;
}

interface RepairInvalidJob {
    jobId?: string;
    status?: string;
    checked?: number;
    restored?: number;
    reshared?: number;
    rediscovered?: number;
    invalid?: number;
    skipped?: number;
}

interface DiscoveryPipelineJob {
    jobId?: string;
    status?: string;
    taskId?: number;
    result?: Record<string, unknown>;
    errors?: string[];
}

interface TmdbFormValues {
    source: string;
    page: number;
    maxItems: number;
    runNow: boolean;
}

const TMDB_SOURCE_KEYS = [
    'TRENDING_MOVIE_DAY',
    'TRENDING_TV_DAY',
    'POPULAR_MOVIE',
    'POPULAR_TV',
    'TOP_RATED_MOVIE',
    'TOP_RATED_TV',
    'UPCOMING_MOVIE',
];

const GYING_SOURCE_KEYS = [
    'HITS_MOVIE', 'HITS_TV', 'HITS_ANIME', 'CSCORE_MOVIE', 'CSCORE_TV', 'CSCORE_ANIME',
    'TIME_MOVIE', 'TIME_TV', 'TIME_ANIME', 'SCORE_MOVIE', 'SCORE_TV', 'SCORE_ANIME',
];

const TASK_TYPE_OPTIONS = ['METADATA_SYNC', 'RESOURCE_DISCOVERY', 'WEEKLY_TRANSFER'];
const TASK_STATUS_OPTIONS = ['PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED'];

const DISCOVERY_STATUS_OPTIONS = ['DISCOVERED', 'SAVED', 'DUPLICATE', 'IGNORED', 'FAILED'];

function unwrap<T>(payload: ApiEnvelope<T> | T): T {
    if (payload && typeof payload === 'object' && 'data' in payload) {
        return (payload as ApiEnvelope<T>).data as T;
    }
    return payload as T;
}

function formatDate(value?: string) {
    return value ? new Date(value).toLocaleString() : '-';
}

function formatCrawlCheckDate(value?: string | null) {
    if (!value) return '-';
    const date = new Date(value);
    return Number.isNaN(date.getTime()) ? '-' : date.toLocaleString(undefined, { timeZone: 'Asia/Shanghai' });
}

function completedCrawlAvailability(task: ResourceHubTask) {
    if (task.taskType !== 'METADATA_SYNC' || task.source !== 'TMDB' || task.status !== 'SUCCEEDED' || task.lastError || !task.payload) return undefined;
    try {
        const payload: unknown = JSON.parse(task.payload);
        if (!payload || typeof payload !== 'object' || Array.isArray(payload) || !('crawl' in payload)) return undefined;
        const crawl = payload.crawl;
        if (!crawl || typeof crawl !== 'object' || Array.isArray(crawl)
            || !('mode' in crawl) || crawl.mode !== 'RANGE' || !('availability' in crawl)) return undefined;
        return crawl.availability === 'EMPTY_RANGE' || crawl.availability === 'RANGE_EXHAUSTED' ? crawl.availability : undefined;
    } catch {
        return undefined;
    }
}

function MetadataUpdatesOnlySettings({ provider }: { provider: 'tmdb' | 'gying' }) {
    const { t } = useTranslation();
    const updatesOnly = Boolean(Form.useWatch(`${provider}AutoSyncUpdatesOnly`));
    const enabled = Boolean(Form.useWatch(`${provider}AutoSyncEnabled`));
    const hours = Math.max(24, Number(Form.useWatch(`${provider}AutoSyncIntervalHours`)) || 24);
    const limit = Math.min(10, Math.max(1, Number(Form.useWatch(`${provider}AutoSyncMaxItems`)) || 10));
    return <div data-testid={`${provider}-updates-only-settings`}>
        <Form.Item name={`${provider}AutoSyncUpdatesOnly`} valuePropName="checked"
            label={t('resourceHubUpdatesOnlySwitch', { provider: provider.toUpperCase() })}
            extra={t('resourceHubUpdatesOnlyHelp')}>
            <Switch data-testid={`${provider}-updates-only-switch`}
                aria-label={t('resourceHubUpdatesOnlySwitch', { provider: provider.toUpperCase() })} />
        </Form.Item>
        {updatesOnly && <Alert className="mb-4" type={enabled ? 'info' : 'warning'} showIcon
            title={t(enabled ? 'resourceHubUpdatesOnlyMode' : 'resourceHubUpdatesOnlyPaused')}
            description={<>
                <div>{enabled ? t('resourceHubUpdatesOnlySchedule', { hours, limit }) : t('resourceHubUpdatesOnlyPausedHelp')}</div>
                <div>{t('resourceHubFullCrawlRangesRetainedHelp')}</div>
            </>} />}
    </div>;
}

function MetadataSyncIntervalHelp({ provider }: { provider: 'tmdb' | 'gying' }) {
    const { t } = useTranslation();
    const updatesOnly = Boolean(Form.useWatch(`${provider}AutoSyncUpdatesOnly`));
    return <Text type="secondary">{t(updatesOnly ? 'resourceHubUpdatesOnlyIntervalHelp'
        : provider === 'tmdb' ? 'resourceHubSyncIntervalHelp' : 'resourceHubGyingSyncHelp')}</Text>;
}

function providerUpdatesOnly(config: ResourceHubConfig | undefined, provider: string) {
    return provider === 'TMDB' ? Boolean(config?.tmdbAutoSyncUpdatesOnly)
        : provider === 'GYING' && Boolean(config?.gyingAutoSyncUpdatesOnly);
}

type Review = { tab: 'tasks' | 'discoveries'; key: 'taskId' | 'discoveryId' | 'resourceLinkId'; id: string; movieId: string; invalid: boolean };

function readReview(): Review | null {
    const params = new URLSearchParams(window.location.search);
    const tab = params.get('review');
    if (tab !== 'tasks' && tab !== 'discoveries') return null;
    const key = tab === 'tasks' ? 'taskId' : params.has('resourceLinkId') ? 'resourceLinkId' : 'discoveryId';
    const movieId = (params.get('movieId') || '').trim();
    const id = params.get(key) || '';
    const identifiers = ['taskId', 'discoveryId', 'resourceLinkId'].flatMap(k => params.getAll(k));
    const validId = /^[1-9]\d{0,18}$/.test(id) && (id.length < 19 || id <= '9223372036854775807');
    const invalid = params.getAll('review').length !== 1 || movieId.length > 128 || params.getAll('movieId').length > 1 ||
        (identifiers.length > 0 ? identifiers.length !== 1 || !validId : tab !== 'discoveries' || !movieId);
    return { tab, key, id, movieId, invalid };
}

export default function ResourceHubAdminPage() {
    const screens = Grid.useBreakpoint();
    const hydrated = useSyncExternalStore(subscribeToHydration, () => true, () => false);
    const { user, token } = useAuthStore();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const tRef = useRef(t);
    useEffect(() => { tRef.current = t; }, [t]);
    const [configForm] = Form.useForm<ResourceHubConfigFormValues>();
    const [xunleiCredentialForm] = Form.useForm<XunleiCredentialFormValues>();
    const [tmdbForm] = Form.useForm<TmdbFormValues>();
    const [discoveryForm] = Form.useForm<DiscoveryFormValues>();
    const [manualMovieId, setManualMovieId] = useState<string | null>();
    const scoped = manualMovieId !== undefined;
    const lookup = useAdminPage<MovieMetadata>(manualMovieId ? '/api/admin/movies/' + encodeURIComponent(manualMovieId) : '',
        manualMovieId ? token : null, true);
    const selectedMovie = lookup.records.find(movie => movie?.id === manualMovieId && movie?.status === 'ACTIVE' && !movie.deletedAt);
    const [found, setFound] = useState<DiscoverySummary>();

    const [overview, setOverview] = useState<Overview | null>(null);
    const [loading, setLoading] = useState(true);
    const [savingConfig, setSavingConfig] = useState(false);
    const [pausingGyingSource, setPausingGyingSource] = useState<string | null>(null);
    const gyingPausePending = useRef(false);
    const [runningAction, setRunningAction] = useState<string | null>(null);
    const actionPending = useRef(false);
    // The worker, bulk commands and individual rows can target the same resources.
    const beginAction = (key: string) => {
        if (actionPending.current) {
            message.info(t('filmTools.progress'));
            return false;
        }
        actionPending.current = true;
        setRunningAction(key);
        return true;
    };
    const endAction = () => {
        actionPending.current = false;
        setRunningAction(null);
    };
    const [tasks, setTasks] = useState<ResourceHubTask[]>([]);
    const [tasksLoading, setTasksLoading] = useState(false);
    const [taskPage, setTaskPage] = useState(1);
    const [taskTotal, setTaskTotal] = useState(0);
    const [taskType, setTaskType] = useState<string | undefined>();
    const [taskStatus, setTaskStatus] = useState<string | undefined>();
    const [taskMovieId, setTaskMovieId] = useState('');
    const [discoveries, setDiscoveries] = useState<DiscoveryResult[]>([]);
    const [discoveriesLoading, setDiscoveriesLoading] = useState(false);
    const [discoveryPage, setDiscoveryPage] = useState(1);
    const [discoveryTotal, setDiscoveryTotal] = useState(0);
    const [discoveryMovieId, setDiscoveryMovieId] = useState('');
    const [discoveryKeyword, setDiscoveryKeyword] = useState('');
    const [discoveryStatus, setDiscoveryStatus] = useState<string | undefined>();
    const [discoverySortOrder, setDiscoverySortOrder] = useState<'asc' | 'desc'>('desc');
    const [selectedDiscoveryIds, setSelectedDiscoveryIds] = useState<React.Key[]>([]);
    const [retryDiscoveredItems, setRetryDiscoveredItems] = useState<Record<string, unknown>[]>([]);
    const [missingResources, setMissingResources] = useState<MissingResourceMovie[]>([]);
    const [duplicateMovieId, setDuplicateMovieId] = useState('');
    const [activeTab, setActiveTab] = useState('dashboard');
    const [visitedTabs, setVisitedTabs] = useState<Record<string, boolean>>({ dashboard: true });
    const [review, setReview] = useState<Review | null>(null);
    const [reviewLink, setReviewLink] = useState<(InvalidResourceCheck & { name?: string }) | null>();
    const [reviewFailed, setReviewFailed] = useState(false);
    const taskRequest = useRef(0);
    const discoveryRequest = useRef(0);
    const missingRequest = useRef(0);
    useEffect(() => {
        const target = readReview();
        const params = new URLSearchParams(window.location.search);
        const tab = params.get('tab');
        if (!target && tab && ['dashboard', 'automation', 'manual', 'drive-workflows', 'discoveries', 'missing-resources'].includes(tab)) {
            setActiveTab(tab);
            setVisitedTabs(previous => ({ ...previous, [tab]: true }));
            if (tab === 'manual') {
                const movieId = readMovieId(params);
                // Older bookmarks opened a transfer wizard for an existing admin share.
                const original = params.get('source') === 'ADMIN_MANUAL';
                if (original && movieId) {
                    window.location.replace('/admin/automation?movieId=' + encodeURIComponent(movieId));
                    return;
                }
                setManualMovieId(original ? null : movieId);
            }
            if (tab === 'discoveries') setDiscoveryMovieId((params.get('movieId') || '').trim().slice(0, 128));
        }
        if (!target && params.get('tab') === 'duplicates') {
            setDuplicateMovieId((params.get('movieId') || '').trim());
            setActiveTab('duplicates');
        }
        if (!target && params.get('tab') === 'tasks') {
            setActiveTab('tasks');
            setVisitedTabs(previous => ({ ...previous, tasks: true }));
            const requestedMovieId = (params.get('movieId') || '').trim();
            if (requestedMovieId.length <= 128 && params.getAll('movieId').length === 1) setTaskMovieId(requestedMovieId);
            const requestedStatus = params.get('status') || undefined;
            if (requestedStatus && TASK_STATUS_OPTIONS.includes(requestedStatus)) setTaskStatus(requestedStatus);
        }
        setReview(target);
        if (!target) return;
        if (target.tab === 'discoveries' && !target.invalid) {
            setDiscoveryMovieId(target.movieId);
            // Preserve existing movie-only review bookmarks. Exact links must also find recovered records.
            if (!target.id) setDiscoveryStatus('FAILED');
        }
        setActiveTab(target.tab);
        setVisitedTabs(previous => ({ ...previous, [target.tab]: true }));
    }, []);
    const clearReview = (keepMovie = false) => {
        if (!review) return;
        const movieId = keepMovie && !review.invalid ? review.movieId : '';
        const url = new URL(window.location.href);
        for (const key of ['review', 'taskId', 'discoveryId', 'resourceLinkId', 'movieId']) url.searchParams.delete(key);
        url.searchParams.set('tab', review.tab);
        if (movieId) url.searchParams.set('movieId', movieId);
        window.history.replaceState(null, '', url);
        setReview(null);
        setReviewLink(undefined);
        if (review.tab === 'tasks') {
            setTaskStatus(undefined);
            setTaskType(undefined);
            setTaskMovieId('');
            setTaskPage(1);
        } else {
            setDiscoveryStatus(undefined);
            setDiscoveryKeyword('');
            setDiscoveryMovieId(movieId);
            setDiscoveryPage(1);
            setSelectedDiscoveryIds([]);
        }
    };
    const updateLocation = (tab: string, movieId?: string, status?: string) => {
        const query = new URLSearchParams({ tab });
        if (movieId?.trim()) query.set('movieId', movieId.trim());
        if (tab === 'tasks' && status) query.set('status', status);
        window.history.replaceState(null, '', window.location.pathname + '?' + query);
    };
    const taskReview = review?.tab === 'tasks' ? review : null;
    const discoveryReview = review?.tab === 'discoveries' ? review : null;
    const discoveriesVisited = Boolean(visitedTabs.discoveries);
    const missingVisited = Boolean(visitedTabs['missing-resources']);
    const [missingLoading, setMissingLoading] = useState(false);
    const [missingPage, setMissingPage] = useState(1);
    const [missingTotal, setMissingTotal] = useState(0);
    const [missingKeyword, setMissingKeyword] = useState('');
    const [missingSortOrder, setMissingSortOrder] = useState<'asc' | 'desc'>('desc');
    const [selectedMissingIds, setSelectedMissingIds] = useState<React.Key[]>([]);
    const [publishLimit, setPublishLimit] = useState(20);
    const [invalidChecks, setInvalidChecks] = useState<InvalidResourceCheck[]>([]);
    const [invalidChecksLoading, setInvalidChecksLoading] = useState(false);

    const tvmaze = overview?.config.tvmazeSyncProgress;
    const authHeaders = useMemo(() => ({
        Authorization: `Bearer ${token}`,
    }), [token]);

    const tmdbSourceOptions = useMemo(() => TMDB_SOURCE_KEYS.map((value) => ({
        value,
        label: t(`resourceHubSource.${value}`),
    })), [t]);

    const gyingSourceOptions = useMemo(() => GYING_SOURCE_KEYS.map((value) => ({
        value,
        label: t(`resourceHubGyingSource.${value}`),
    })), [t]);

    const requestJson = useCallback(async <T,>(path: string, options: RequestInit = {}): Promise<T> => {
        const res = await api(path, {
            ...options,
            headers: {
                ...authHeaders,
                ...(options.headers as Record<string, string> | undefined),
            },
        });
        if (!res.ok) {
            throw new Error(await readApiError(res, tRef.current('operationFailed')));
        }
        return unwrap<T>(await res.json());
    }, [authHeaders]);

    const normalizeConfigForm = (config: ResourceHubConfig): ResourceHubConfigFormValues => {
        const fields = { ...config };
        delete fields.driveWorkflows;
        return {
            ...fields,
            tmdbAutoSyncUpdatesOnly: config.tmdbAutoSyncUpdatesOnly ?? false,
            gyingAutoSyncUpdatesOnly: config.gyingAutoSyncUpdatesOnly ?? false,
            tvmazeAutoSyncEnabled: config.tvmazeAutoSyncEnabled ?? false,
            tvmazeAutoSyncMaxItems: config.tvmazeAutoSyncMaxItems ?? 10,
            tvmazeAutoSyncIntervalHours: config.tvmazeAutoSyncIntervalHours ?? 24,
            weeklyTransferSchedules: config.weeklyTransferSchedules || ['mv', 'tv', 'ac'].map(typeCode => ({
                typeCode: typeCode as WeeklyTransferSchedule['typeCode'], enabled: false, intervalDays: 1, maxItems: 5,
            })),
            tmdbAutoSyncEndPage: config.tmdbAutoSyncEndPage ?? config.tmdbAutoSyncPage,
            tmdbAutoSyncRanges: Object.fromEntries(TMDB_SOURCE_KEYS.map(source => [source,
                config.tmdbAutoSyncRanges?.[source] || {
                    startPage: config.tmdbAutoSyncPage,
                    endPage: config.tmdbAutoSyncEndPage ?? config.tmdbAutoSyncPage,
                }])),
            gyingAutoSyncEndPage: config.gyingAutoSyncEndPage ?? config.gyingAutoSyncPage,
            gyingAutoSyncRanges: Object.fromEntries(GYING_SOURCE_KEYS.map(source => [source,
                config.gyingAutoSyncRanges?.[source] || {
                    startPage: config.gyingAutoSyncPage,
                    endPage: config.gyingAutoSyncEndPage ?? config.gyingAutoSyncPage,
                }])),
            tmdbAutoSyncSources: config.tmdbAutoSyncSources
                ? config.tmdbAutoSyncSources.split(',').map((item) => item.trim()).filter(Boolean)
                : [],
            gyingAutoSyncSources: config.gyingAutoSyncSources
                ? config.gyingAutoSyncSources.split(',').map((item) => item.trim()).filter(Boolean)
                : [],
        };
    };

    const fetchOverview = useCallback(async () => {
        if (!token) {
            setLoading(false);
            return;
        }
        setLoading(true);
        try {
            const data = await requestJson<Overview>('/api/admin/resource-hub/overview');
            setOverview(data);
            configForm.setFieldsValue(normalizeConfigForm(data.config));
            setPublishLimit(data.worker.publishLimit || 20);
        } catch (error) {
            message.error(error instanceof Error ? error.message : tRef.current('resourceHubLoadFailed'));
        } finally {
            setLoading(false);
        }
    }, [configForm, message, requestJson, token]);

    const tasksVisited = Boolean(visitedTabs.tasks);
    const fetchTasks = useCallback(async () => {
        if (!token || !tasksVisited || taskReview?.invalid) return;
        if (taskReview) setReviewFailed(false);
        const request = ++taskRequest.current;
        setTasksLoading(true);
        try {
            const query = new URLSearchParams({ page: String(taskPage), size: '20' });
            const requestedMovieId = taskReview?.movieId || taskMovieId.trim();
            if (requestedMovieId) query.set('movieId', requestedMovieId);
            if (taskReview?.id) query.set('taskId', taskReview.id);
            if (taskType) query.set('taskType', taskType);
            if (taskStatus) query.set('status', taskStatus);
            const data = await requestJson<PageResult<ResourceHubTask>>(`/api/admin/resource-hub/tasks?${query.toString()}`);
            if (request !== taskRequest.current) return;
            setTasks(data.records || []);
            setTaskTotal(data.total || 0);
        } catch (error) {
            if (request !== taskRequest.current) return;
            setTasks([]); setTaskTotal(0);
            if (taskReview) setReviewFailed(true);
            message.error(error instanceof Error ? error.message : tRef.current('resourceHubTasksLoadFailed'));
        } finally {
            if (request === taskRequest.current) setTasksLoading(false);
        }
    }, [message, requestJson, taskMovieId, taskPage, taskStatus, taskType, token, taskReview, tasksVisited]);

    const fetchDiscoveries = useCallback(async () => {
        if (!token || discoveryReview?.invalid) return;
        if (discoveryReview) setReviewFailed(false);
        const request = ++discoveryRequest.current;
        setDiscoveriesLoading(true);
        try {
            const query = new URLSearchParams({ page: String(discoveryPage), size: '20' });
            if (discoveryReview?.id) query.set(discoveryReview.key, discoveryReview.id);
            if (discoveryMovieId.trim()) query.set('movieId', discoveryMovieId.trim());
            if (discoveryKeyword.trim()) query.set('keyword', discoveryKeyword.trim());
            if (discoveryStatus) query.set('status', discoveryStatus);
            query.set('sortOrder', discoverySortOrder);
            const [data, link] = await Promise.all([
                requestJson<PageResult<DiscoveryResult>>(`/api/admin/resource-hub/discoveries?${query}`),
                discoveryReview?.key === 'resourceLinkId'
                    ? requestJson<InvalidResourceCheck & { name?: string }>(
                        `/api/admin/resource-hub/links/${discoveryReview.id}/review?movieId=${encodeURIComponent(discoveryMovieId)}`)
                    : undefined,
            ]);
            if (request !== discoveryRequest.current) return;
            setReviewLink(link);
            setDiscoveries(data.records || []);
            setDiscoveryTotal(data.total || 0);
        } catch (error) {
            if (request !== discoveryRequest.current) return;
            setDiscoveries([]); setDiscoveryTotal(0); setSelectedDiscoveryIds([]);
            if (discoveryReview) setReviewFailed(true);
            message.error(error instanceof Error ? error.message : tRef.current('resourceHubDiscoveriesLoadFailed'));
        } finally {
            if (request === discoveryRequest.current) setDiscoveriesLoading(false);
        }
    }, [discoveryReview, discoveryKeyword, discoveryMovieId, discoveryPage, discoverySortOrder, discoveryStatus, message, requestJson, token]);

    const fetchMissingResources = useCallback(async () => {
        if (!token) return;
        const request = ++missingRequest.current;
        setMissingLoading(true);
        try {
            const query = new URLSearchParams({
                page: String(missingPage),
                size: '20',
                sortOrder: missingSortOrder,
            });
            if (missingKeyword.trim()) query.set('keyword', missingKeyword.trim());
            const data = await requestJson<PageResult<MissingResourceMovie>>(
                `/api/admin/resource-hub/missing-resources?${query.toString()}`,
            );
            if (request !== missingRequest.current) return;
            setMissingResources(data.records || []);
            setMissingTotal(data.total || 0);
        } catch (error) {
            if (request !== missingRequest.current) return;
            setMissingResources([]);
            setMissingTotal(0);
            setSelectedMissingIds([]);
            message.error(error instanceof Error ? error.message : tRef.current('operationFailed'));
        } finally {
            if (request === missingRequest.current) setMissingLoading(false);
        }
    }, [message, missingKeyword, missingPage, missingSortOrder, requestJson, token]);

    useEffect(() => {
        if (!user || user.role !== 'ADMIN') return;
        fetchOverview();
    }, [fetchOverview, user]);

    useEffect(() => {
        fetchTasks();
    }, [fetchTasks]);

    useEffect(() => {
        if (!discoveriesVisited) return;
        fetchDiscoveries();
    }, [discoveriesVisited, fetchDiscoveries]);

    useEffect(() => {
        if (!missingVisited) return;
        fetchMissingResources();
    }, [fetchMissingResources, missingVisited]);

    const refreshAll = useCallback(async () => {
        const requests: Promise<void>[] = [fetchOverview(), fetchTasks()];
        if (discoveriesVisited) requests.push(fetchDiscoveries());
        if (missingVisited) requests.push(fetchMissingResources());
        await Promise.all(requests);
    }, [discoveriesVisited, fetchDiscoveries, fetchMissingResources, fetchOverview, fetchTasks, missingVisited]);

    // Jobs may finish after the operator changes filters or opens another tab.
    const refreshCurrent = useRef(refreshAll);
    useEffect(() => { refreshCurrent.current = refreshAll; }, [refreshAll]);

    const saveConfig = async (values: ResourceHubConfigFormValues) => {
        if (gyingPausePending.current) return;
        setSavingConfig(true);
        try {
            const settings: Partial<ResourceHubConfigFormValues> = { ...values };
            delete settings.tmdbAutoSyncPage;
            delete settings.tmdbAutoSyncEndPage;
            delete settings.gyingAutoSyncPage;
            delete settings.gyingAutoSyncEndPage;
            delete settings.gyingAutoSyncPausedSources;
            delete settings.tvmazeSyncProgress;
            const data = await requestJson<ResourceHubConfig>('/api/admin/resource-hub/config', {
                method: 'PUT',
                body: JSON.stringify({
                    ...settings,
                    tmdbAutoSyncSources: values.tmdbAutoSyncSources.join(','),
                    gyingAutoSyncSources: values.gyingAutoSyncSources.join(','),
                }),
            });
            configForm.setFieldsValue(normalizeConfigForm(data));
            message.success(t('resourceHubConfigSaved'));
            await fetchOverview();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubConfigSaveFailed'));
        } finally {
            setSavingConfig(false);
        }
    };

    const changeGyingSourcePause = async (source: string, paused: boolean) => {
        if (gyingPausePending.current || savingConfig) return;
        gyingPausePending.current = true;
        setPausingGyingSource(source);
        try {
            const result = await requestJson<{ source: string; paused: boolean }>(
                `/api/admin/resource-hub/gying/sources/${encodeURIComponent(source)}/pause`, {
                    method: 'PUT', body: JSON.stringify({ paused }),
                });
            if (result?.source !== source || result.paused !== paused) {
                throw new Error('Invalid source pause response');
            }
            setOverview(current => current ? { ...current, config: { ...current.config,
                gyingAutoSyncPausedSources: { ...current.config.gyingAutoSyncPausedSources, [source]: paused },
            } } : current);
            message.success(t(paused ? 'resourceHubGyingPauseSaved' : 'resourceHubGyingResumeSaved'));
            try {
                const config = await requestJson<ResourceHubConfig>('/api/admin/resource-hub/config');
                // Refresh progress without replacing unsaved form values.
                setOverview(current => current ? { ...current, config } : current);
            } catch {
                message.warning(t('resourceHubGyingPauseRefreshFailed'));
            }
        } catch {
            message.error(t('resourceHubGyingPauseFailed'));
        } finally {
            gyingPausePending.current = false;
            setPausingGyingSource(null);
        }
    };

    const saveXunleiCredentials = async (values: XunleiCredentialFormValues) => {
        const authorization = values.xunleiAuthorization?.trim();
        const captchaToken = values.xunleiCaptchaToken?.trim();
        if (!authorization && !captchaToken) {
            message.info(t('resourceHubCredentialEnterOne'));
            return;
        }
        setSavingConfig(true);
        try {
            await requestJson<ResourceHubConfig>('/api/admin/resource-hub/config', {
                method: 'PUT',
                body: JSON.stringify({
                    xunleiAuthorization: authorization || undefined,
                    xunleiCaptchaToken: captchaToken || undefined,
                }),
            });
            xunleiCredentialForm.resetFields();
            message.success(t('resourceHubXunleiCredentialsUpdated'));
            await fetchOverview();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubConfigSaveFailed'));
        } finally {
            setSavingConfig(false);
        }
    };

    const saveDriveWorkflow = async (update: CloudDriveWorkflowUpdate): Promise<CloudDriveWorkflow> => {
        const workflow = overview?.config.driveWorkflows?.find(item => item.provider === update.provider);
        if (!workflow || !canConfigureCloudDrive(workflow)) throw new Error(t('cloudDriveWorkflows.unavailable'));
        const config = await requestJson<ResourceHubConfig>('/api/admin/resource-hub/config', {
            method: 'PUT', body: JSON.stringify({ driveWorkflows: [cloudDriveWorkflowUpdate(update)] }),
        });
        const saved = config.driveWorkflows?.find(item => item.provider === update.provider);
        if (!saved) throw new Error(t('cloudDriveWorkflows.invalidResponse'));
        setOverview(current => current ? { ...current, config: { ...current.config,
            driveWorkflows: current.config.driveWorkflows?.map(item => item.provider === saved.provider ? saved : item),
        } } : current);
        return saved;
    };

    const runDriveTransfers = async (provider: CloudDriveProvider, limit: number): Promise<CloudDriveTransferResult> => {
        const workflow = overview?.config.driveWorkflows?.find(item => item.provider === provider);
        if (!workflow || !canConfigureCloudDrive(workflow) || !workflow.transferEnabled
            || (provider === 'BAIDU' && !workflow.credentialConfigured)
            || (!workflow.videoEnabled && !workflow.torrentEnabled)) {
            throw new Error(t('cloudDriveWorkflows.transferDisabled'));
        }
        return requestJson<CloudDriveTransferResult>('/api/admin/resource-hub/transfers/run', {
            method: 'POST', body: JSON.stringify({ provider, limit }),
        });
    };

    const readBaiduSession = useCallback(async (signal: AbortSignal): Promise<BaiduSessionStatus> =>
        baiduSessionStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/session', { signal })), [requestJson]);

    const startBaiduLogin = useCallback(async (signal: AbortSignal): Promise<BaiduSessionStatus> =>
        baiduSessionStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/login', {
            method: 'POST', body: '{}', signal,
        })), [requestJson]);

    const readBaiduBackfill = useCallback(async (signal: AbortSignal): Promise<BaiduBackfillStatus> =>
        baiduBackfillStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/backfill', { signal })), [requestJson]);

    const saveBaiduBackfill = useCallback(async (settings: BaiduBackfillSettings, signal: AbortSignal): Promise<BaiduBackfillStatus> =>
        baiduBackfillStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/backfill', {
            method: 'PUT', body: JSON.stringify(baiduBackfillSettings(settings)), signal,
        })), [requestJson]);

    const runBaiduBackfill = useCallback(async (signal: AbortSignal): Promise<BaiduBackfillStatus> =>
        baiduBackfillStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/backfill/run', {
            method: 'POST', body: '{}', signal,
        })), [requestJson]);

    const deferBaiduUnknown = useCallback(async (request: BaiduBackfillDeferRequest, signal: AbortSignal): Promise<BaiduBackfillStatus> =>
        baiduBackfillStatus(await requestJson<unknown>('/api/admin/resource-hub/baidu/backfill/defer-unknown', {
            method: 'POST', body: JSON.stringify({ taskId: request.taskId, childId: request.childId, revision: request.revision }), signal,
        })), [requestJson]);

    const refreshBaiduConnection = useCallback(async (signal: AbortSignal): Promise<void> => {
        const config = await requestJson<ResourceHubConfig>('/api/admin/resource-hub/config', { signal });
        const baidu = config.driveWorkflows?.find(item => item.provider === 'BAIDU');
        if (!baidu) throw new Error('Missing Baidu workflow');
        if (signal.aborted) return;
        // Account refresh must not restore an old path, stage or a different drive's saved state.
        setOverview(current => current ? { ...current, config: { ...current.config,
            driveWorkflows: current.config.driveWorkflows?.map(item => item.provider === 'BAIDU'
                ? { ...item, credentialConfigured: baidu.credentialConfigured } : item),
        } } : current);
    }, [requestJson]);

    const runAction = async (key: string, path: string) => {
        if (!beginAction(key)) return;
        try {
            const data = await requestJson<Record<string, unknown>>(path, { method: 'POST' });
            if (key.startsWith('discovery-task-') && data.status !== 'SUCCEEDED') {
                message.error(t('resourceHubDiscoveryFailed'));
            } else {
                message.success(formatActionResult(key, data));
            }
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const runResultAction = async (key: string, path: string, successText: (data: Record<string, unknown>) => string) => {
        if (!beginAction(key)) return;
        try {
            const data = await requestJson<Record<string, unknown>>(path, { method: 'POST' });
            if (key === 'retry-discovered' && Array.isArray(data.items)) {
                setRetryDiscoveredItems(data.items.filter((item): item is Record<string, unknown> => !!item && typeof item === 'object'));
            }
            message.success(successText(data));
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const countValue = (data: Record<string, unknown> | undefined, key: string) => {
        const value = data?.[key];
        return typeof value === 'number' ? value : 0;
    };

    const nestedRecord = (data: Record<string, unknown> | undefined, key: string) => {
        const value = data?.[key];
        return value && typeof value === 'object' ? value as Record<string, unknown> : {};
    };

    const formatActionResult = (key: string, data: Record<string, unknown>) => {
        if (key.startsWith('discovery-task-')) {
            return t('resourceHubDiscoveryTaskRunDone', {
                discovered: countValue(data, 'discovered'),
                duplicate: countValue(data, 'duplicate'),
                transfers: countValue(data, 'transferTasksCreated'),
            });
        }
        if (key === 'publish' || key.startsWith('publish-')) {
            return t('resourceHubPublishRunDone', {
                published: countValue(data, 'published'),
                updated: countValue(data, 'updated'),
                duplicate: countValue(data, 'duplicate'),
                skipped: countValue(data, 'skipped'),
                failed: countValue(data, 'failed'),
            });
        }
        if (key === 'quark') {
            return t('resourceHubTransferRunDone', {
                submitted: countValue(data, 'submitted'),
                skipped: countValue(data, 'skipped'),
                failed: countValue(data, 'failed'),
            });
        }
        if (key === 'worker') {
            const transfers = nestedRecord(data, 'quarkTransfers');
            const published = nestedRecord(data, 'publishedResources');
            return t('resourceHubWorkerRunDone', {
                tasks: countValue(data, 'tasksProcessed'),
                submitted: countValue(transfers, 'submitted'),
                published: countValue(published, 'published'),
                updated: countValue(published, 'updated'),
                failed: countValue(data, 'tasksFailed') + countValue(transfers, 'failed') + countValue(published, 'failed'),
            });
        }
        return t('operationCompleted');
    };

    const repairInvalidResources = async () => {
        if (!beginAction('repair-invalid')) return;
        try {
            let job = await requestJson<RepairInvalidJob>('/api/resources/admin/repair-invalid?limit=50', { method: 'POST' });
            if (!job.jobId) {
                throw new Error(t('operationFailed'));
            }
            message.info(t('resourceHubRepairInvalidStarted'));
            for (let attempt = 0; attempt < 240 && job.status === 'RUNNING'; attempt++) {
                await new Promise((resolve) => setTimeout(resolve, 2000));
                job = await requestJson<RepairInvalidJob>(`/api/resources/admin/repair-invalid/jobs/${job.jobId}`);
            }
            if (job.status === 'FAILED') {
                throw new Error(t('resourceHubRepairInvalidFailed'));
            }
            message.success(t('resourceHubRepairInvalidDone', {
                checked: job.checked || 0,
                reshared: job.reshared || 0,
                restored: job.restored || 0,
                rediscovered: job.rediscovered || 0,
                invalid: job.invalid || 0,
            }));
            await Promise.all([refreshCurrent.current(), fetchInvalidChecks()]);
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const fetchInvalidChecks = async () => {
        setInvalidChecksLoading(true);
        try {
            const data = await requestJson<{
                records: InvalidResourceCheck[];
                checked?: number;
                normal?: number;
                suspected?: number;
                unclear?: number;
            }>('/api/resources/admin/invalid-checks/scan?limit=100', { method: 'POST' });
            setInvalidChecks(data.records || []);
            message.success(t('resourceHubInvalidChecksLoaded', {
                count: data.records?.length || 0,
                checked: data.checked || 0,
                normal: data.normal || 0,
                suspected: data.suspected || 0,
                unclear: data.unclear || 0,
            }));
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setInvalidChecksLoading(false);
        }
    };

    const submitTmdbSync = async (values: TmdbFormValues) => {
        if (!beginAction('tmdb')) return;
        try {
            const data = await requestJson<TmdbSyncResult | ResourceHubTask>('/api/admin/resource-hub/tmdb/metadata-sync', {
                method: 'POST',
                body: JSON.stringify(values),
            });
            if (values.runNow && 'processed' in data) {
                if (data.status === 'FAILED' || data.processed === 0 && data.failed > 0) {
                    throw new Error(data.errors?.join('; ') || t('resourceHubTmdbTaskFailed'));
                }
                message.success(t('resourceHubTmdbRunDoneWithCounts', {
                    processed: data.processed,
                    inserted: data.inserted,
                    updated: data.updated,
                    failed: data.failed,
                }));
            } else {
                message.success(t('resourceHubTmdbTaskCreated'));
            }
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubTmdbTaskFailed'));
        } finally {
            endAction();
        }
    };

    const runDiscoveryBatch = async (key: string, path: string) => {
        if (selectedDiscoveryIds.length === 0) {
            message.warning(t('resourceHubSelectDiscoveries'));
            return;
        }
        if (!beginAction(key)) return;
        try {
            const data = await requestJson<{ selected: number; succeeded: number; failed: number }>(path, {
                method: 'POST',
                body: JSON.stringify(selectedDiscoveryIds),
            });
            if (data.failed > 0) {
                message.warning(t('resourceHubBatchPartialDone', data));
            } else {
                message.success(t('resourceHubBatchDone', data));
            }
            setSelectedDiscoveryIds([]);
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const postDiscoveryToQq = async (discoveryResultId: number) => {
        if (!beginAction(`qq-post-${discoveryResultId}`)) return;
        try {
            const data = await requestJson<{ status?: string; immediate?: boolean; error?: string }>(
                `/api/admin/resource-hub/discoveries/${discoveryResultId}/qq-channel-post?runNow=true`,
                { method: 'POST' },
            );
            if (data.immediate) {
                message.success(t('resourceHubQqPostedNow'));
            } else {
                message.warning(data.error || t('resourceHubQqQueuedFallback'));
            }
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const waitForDiscoveryJob = async (started: DiscoveryPipelineJob, maxAttempts = 1800) => {
        if (!started.jobId) throw new Error(t('operationFailed'));
        let job = started;
        for (let attempt = 0; attempt < maxAttempts && job.status === 'RUNNING'; attempt += 1) {
            await new Promise((resolve) => setTimeout(resolve, 2000));
            job = await requestJson<DiscoveryPipelineJob>(`/api/admin/resource-hub/discover/jobs/${started.jobId}`);
        }
        return job;
    };

    const resolveMissingResource = async (movieId: string, source: 'GYING' | 'PANSOU') => {
        const key = `missing-${source}-${movieId}`;
        if (!beginAction(key)) return;
        try {
            const started = await requestJson<DiscoveryPipelineJob>(
                `/api/admin/resource-hub/missing-resources/${encodeURIComponent(movieId)}/resolve?source=${source}`,
                { method: 'POST' },
            );
            const job = await waitForDiscoveryJob(started, 240);
            if (job.status !== 'SUCCEEDED') {
                throw new Error(job.errors?.[0] || t('resourceHubMissingResolveFailed'));
            }
            const resolvedSource = typeof job.result?.fallbackSource === 'string'
                ? `${source} -> ${job.result.fallbackSource}`
                : source;
            message.success(t('resourceHubMissingResolved', { source: resolvedSource }));
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubMissingResolveFailed'));
        } finally {
            endAction();
        }
    };

    const resolveMissingResourcesBatch = async (source: 'GYING' | 'PANSOU') => {
        if (selectedMissingIds.length === 0) {
            message.warning(t('resourceHubSelectMissingResources'));
            return;
        }
        if (selectedMissingIds.length > MISSING_RESOURCE_BATCH_LIMIT) {
            message.warning(t('resourceHubMissingBatchLimit', {
                limit: MISSING_RESOURCE_BATCH_LIMIT,
            }));
            return;
        }
        const key = `missing-batch-${source}`;
        if (!beginAction(key)) return;
        try {
            const started = await requestJson<DiscoveryPipelineJob>(
                `/api/admin/resource-hub/missing-resources/batch/resolve?source=${source}`,
                {
                    method: 'POST',
                    body: JSON.stringify(selectedMissingIds),
                },
            );
            const job = await waitForDiscoveryJob(started);
            if (job.status !== 'SUCCEEDED') {
                throw new Error(job.errors?.[0] || t('resourceHubMissingResolveFailed'));
            }
            const result = job.result as { selected?: number; succeeded?: number; failed?: number };
            const counts = {
                selected: result.selected || selectedMissingIds.length,
                succeeded: result.succeeded || 0,
                failed: result.failed || 0,
            };
            if (counts.failed > 0) {
                message.warning(t('resourceHubMissingBatchPartialDone', counts));
            } else {
                message.success(t('resourceHubMissingBatchDone', counts));
            }
            setSelectedMissingIds([]);
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubMissingResolveFailed'));
        } finally {
            endAction();
        }
    };

    const reconcileDiscoveries = async () => {
        if (!beginAction('reconcile-discoveries')) return;
        try {
            type ReconcileResult = {
                titleRestored: number;
                taskConflictRestored: number;
                failedSynced: number;
                staleReasonCleared: number;
            };
            const preview = await requestJson<ReconcileResult>(
                '/api/admin/resource-hub/discoveries/reconcile?dryRun=true&limit=2000',
                { method: 'POST' },
            );
            const changes = preview.titleRestored
                + preview.taskConflictRestored
                + preview.failedSynced
                + preview.staleReasonCleared;
            const result = changes === 0 ? preview : await requestJson<ReconcileResult>(
                '/api/admin/resource-hub/discoveries/reconcile?dryRun=false&limit=2000',
                { method: 'POST' },
            );
            message.success(t('resourceHubReconcileDone', result));
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            endAction();
        }
    };

    const submitDiscovery = async (values: DiscoveryFormValues) => {
        if (scoped && (!selectedMovie || selectedMovie.id !== values.movieTitle)) return;
        if (!beginAction('discover')) return;
        setFound(undefined);
        try {
            const body = scoped ? {
                movieId: manualMovieId, keyword: values.keyword,
                maxResults: values.maxResults,
                source: values.source, deferTransfer: true, runNow: true,
            } : { ...values, source: 'PANSOU' };
            const data = await requestJson<DiscoveryPipelineJob>('/api/admin/resource-hub/discover', {
                method: 'POST', body: JSON.stringify(body),
            });
            if (body.runNow) {
                if (data.status === 'RUNNING') message.info(t('resourceHubDiscoveryStarted'));
                const job = await waitForDiscoveryJob(data, 240);
                if (job.status === 'RUNNING') {
                    message.info(t('resourceHubScopedPending'));
                    return;
                }
                if (job.status !== 'SUCCEEDED') throw new Error(t('resourceHubDiscoveryFailed'));
                const discovery = (job.result?.discovery || {}) as Record<string, number>;
                if (scoped) {
                    if (!job.taskId || !Number.isSafeInteger(job.taskId)) throw new Error(t('resourceHubDiscoveryFailed'));
                    setFound({ taskId: job.taskId, discovered: discovery.discovered || 0, duplicate: discovery.duplicate || 0 });
                    return;
                }
                const published = (job.result?.published || {}) as Record<string, number>;
                message.success(t('resourceHubDiscoveryRunDoneWithCounts', {
                    discovered: discovery.discovered || 0,
                    duplicate: discovery.duplicate || 0,
                    transfers: discovery.transferTasksCreated || 0,
                    published: published.published || 0,
                    skipped: published.skipped || 0,
                }));
            } else {
                message.success(t('resourceHubDiscoveryTaskCreated'));
            }
            await refreshCurrent.current();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceHubDiscoveryTaskFailed'));
        } finally {
            endAction();
        }
    };

    const saveSelected = async ({ id, movieId, taskId, provider }: DiscoveryCandidate): Promise<SaveOutcome> => {
        if (movieId !== selectedMovie?.id || taskId !== found?.taskId || !beginAction('save-' + id)) return 'failed';
        try {
            const started = await requestJson<DiscoveryPipelineJob>('/api/admin/resource-hub/discoveries/' + id + '/save-selected', {
                method: 'POST', body: JSON.stringify({ movieId, taskId, provider, confirmed: true }),
            });
            const job = await waitForDiscoveryJob(started, 240);
            if (job.taskId !== taskId || job.result?.discoveryResultId !== id) return 'pending';
            if (job.status === 'FAILED') {
                if (job.errors?.[0]) message.error(job.errors[0]);
                return 'failed';
            }
            const saved = job.result.published as Record<string, number> | undefined;
            if (job.status !== 'SUCCEEDED' || !saved || saved.discoveryResultId !== id || saved.failed
                || !(saved.published || saved.updated)) return 'pending';
            await refreshCurrent.current();
            return job.result.requiresReview ? 'review' : 'saved';
        } catch (error) {
            if (error instanceof Error) message.error(error.message);
            return 'pending';
        } finally {
            endAction();
        }
    };

    const statusTag = (value?: string) => {
        const status = value || 'UNKNOWN';
        const colorMap: Record<string, string> = {
            PENDING: 'orange',
            RUNNING: 'blue',
            SUCCEEDED: 'green',
            FAILED: 'red',
            CANCELED: 'default',
            DISCOVERED: 'cyan',
            SAVED: 'green',
            DUPLICATE: 'default',
            IGNORED: 'default',
        };
        return <Tag color={colorMap[status] || 'default'}>{t(`resourceHubStatus.${status}`, { defaultValue: status })}</Tag>;
    };

    const boolTag = (value: boolean, yes = t('enabled'), no = t('disabled')) => (
        <Tag color={value ? 'green' : 'default'}>{value ? yes : no}</Tag>
    );

    const formatDelay = (ms?: number) => {
        if (!ms) return '-';
        if (ms < 60000) return t('resourceHubSeconds', { count: Math.round(ms / 1000) });
        return t('resourceHubMinutes', { count: Math.round(ms / 60000) });
    };

    const movieLinks = (id?: string) => id ? (
        <div className="break-all">
            {id}
            <div className="flex flex-wrap gap-x-4 text-sm text-[var(--accent)]">
                <a className="inline-flex min-h-10 items-center" href={'/admin/audit?movieId=' + encodeURIComponent(id)}>{t('filmTools.resources')}</a>
                <a className="inline-flex min-h-10 items-center" href={'/admin/automation?movieId=' + encodeURIComponent(id)}>{t('filmTools.workflow')}</a>
            </div>
        </div>
    ) : '-';
    const openFlow = (id?: string) => id
        ? <Button size="small" href={'/admin/automation?movieId=' + encodeURIComponent(id)}>{t('automation.flow')}</Button>
        : '-';
    const sourceLabel = (source?: string) => source === 'ADMIN_MANUAL' ? t('resourceManualSource') : source || '-';
    const taskColumns: ColumnsType<ResourceHubTask> = [
        { title: 'ID', dataIndex: 'id', width: 90 },
        { title: t('type'), dataIndex: 'taskType', width: 160, render: (value: string) => <Tag>{t(`resourceHubTaskType.${value}`, { defaultValue: value })}</Tag> },
        { title: t('movieId'), dataIndex: 'movieId', width: 190, render: movieLinks },
        { title: t('resourceHubKeyword'), dataIndex: 'keyword', width: 240, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('resourceHubSourceLabel'), dataIndex: 'source', width: 110, render: sourceLabel },
        { title: t('status'), dataIndex: 'status', width: 150, render: (value: string, record) => {
            const availability = completedCrawlAvailability(record);
            if (!availability) return statusTag(value);
            return <Tooltip title={t(`resourceHubCrawlAvailabilityHelp.${availability}`)}>
                <Tag color="default">
                    {t(`resourceHubCrawlAvailability.${availability}`)}
                </Tag>
            </Tooltip>;
        } },
        { title: t('resourceHubAttempts'), dataIndex: 'attempts', width: 90, render: (value?: number) => value ?? 0 },
        { title: t('resourceHubScheduledAt'), dataIndex: 'scheduledAt', width: 180, render: formatDate },
        { title: t('createdAt'), dataIndex: 'createdAt', width: 180, render: formatDate },
        { title: t('resourceHubError'), dataIndex: 'lastError', width: 300, render: (value?: string) => value ? <CopyableError text={value} /> : '-' },
        {
            title: t('actions'),
            key: 'actions',
            fixed: screens.md ? 'right' : false,
            width: 120,
            render: (_: unknown, record) => {
                if (record.source === 'ADMIN_MANUAL') return openFlow(record.movieId);
                const discovery = record.taskType === 'RESOURCE_DISCOVERY';
                if (record.status !== 'PENDING' || (!discovery && record.taskType !== 'METADATA_SYNC')) return '-';
                const action = (discovery ? 'discovery-task-' : 'task-') + record.id;
                const endpoint = discovery
                    ? `/api/admin/resource-hub/discover/${record.id}/run`
                    : `/api/admin/resource-hub/${record.source === 'TVMAZE' ? 'tvmaze' : 'tmdb'}/metadata-sync/${record.id}/run`;
                return <Button size="small" icon={<PlayCircleOutlined />} disabled={tasksLoading || !!runningAction}
                    loading={runningAction === action} onClick={() => runAction(action, endpoint)}>
                    {t('resourceHubRun')}
                </Button>;
            },
        },
    ];

    const discoveryColumns: ColumnsType<DiscoveryResult> = [
        { title: 'ID', dataIndex: 'id', width: 90 },
        { title: t('movieId'), dataIndex: 'movieId', width: 190, render: movieLinks },
        { title: t('movieTitle'), dataIndex: 'title', width: 280, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('resourceHubSourceLabel'), dataIndex: 'source', width: 110, render: sourceLabel },
        { title: t('provider'), dataIndex: 'provider', width: 100, render: (value?: string) => value || '-' },
        { title: t('quality'), dataIndex: 'quality', width: 100, render: (value?: string) => value || '-' },
        { title: t('fileSize'), dataIndex: 'fileSize', width: 100, render: (value?: string) => value || '-' },
        { title: t('status'), dataIndex: 'status', width: 120, render: statusTag },
        {
            title: t('resourceHubResourceLink'),
            key: 'resourceUrl',
            width: 260,
            ellipsis: true,
            render: (_: unknown, record) => {
                const url = record.shareUrl || record.originalUrl;
                return url ? (
                    <a href={url} target="_blank" rel="noreferrer" title={url}>
                        {record.shareUrl ? t('resourceHubOwnShareLink') : t('resourceHubSourceLink')}
                    </a>
                ) : '-';
            },
        },
        { title: t('resourceHubPublishedResource'), dataIndex: 'resourceLinkId', width: 130, render: (value?: number) => value || '-' },
        { title: t('createdAt'), dataIndex: 'createdAt', width: 180, render: formatDate },
        { title: t('resourceHubFailureReason'), dataIndex: 'failureReason', width: 320, render: (value?: string) => value ? <CopyableError text={value} /> : '-' },
        {
            title: t('actions'),
            key: 'actions',
            fixed: screens.md ? 'right' : false,
            width: 260,
            render: (_: unknown, record) => {
                if (record.source === 'ADMIN_MANUAL') return openFlow(record.movieId);
                const canPublish = record.status === 'DISCOVERED' || record.status === 'FAILED';
                const shouldRetryTransfer = !record.shareUrl
                    || record.status === 'FAILED';
                return (
                    <Space size={6}>
                    {canPublish && (
                        <Button
                            size="small"
                            icon={record.shareUrl ? <ShareAltOutlined /> : <CloudSyncOutlined />}
                            disabled={discoveriesLoading || !!runningAction}
                            loading={runningAction === `publish-${record.id}`}
                            onClick={() => runAction(
                                `publish-${record.id}`,
                                shouldRetryTransfer
                                    ? `/api/admin/resource-hub/discoveries/${record.id}/retry-share-publish`
                                    : `/api/admin/resource-hub/discoveries/${record.id}/publish`,
                            )}
                        >
                            {shouldRetryTransfer ? t('resourceHubRetrySharePublish') : t('resourceHubPublish')}
                        </Button>
                    )}
                    {(record.resourceLinkId || record.shareUrl || record.status === 'SAVED') && (
                        <Button
                            size="small"
                            icon={<ShareAltOutlined />}
                            disabled={discoveriesLoading || !!runningAction}
                            loading={runningAction === `qq-post-${record.id}`}
                            onClick={() => postDiscoveryToQq(record.id)}
                        >
                            {t('resourceHubQqChannelPost')}
                        </Button>
                    )}
                </Space>
                );
            },
        },
    ];

    const missingResourceColumns: ColumnsType<MissingResourceMovie> = [
        { title: t('movieId'), dataIndex: 'id', width: 200 },
        { title: t('movieTitle'), dataIndex: 'title', width: 300, ellipsis: true },
        { title: t('category'), dataIndex: 'category', width: 100, render: (value?: string) => <Tag>{value || '-'}</Tag> },
        { title: t('year'), dataIndex: 'year', width: 90, render: (value?: number) => value || '-' },
        { title: t('resourceStatus'), dataIndex: 'resourceStatus', width: 140, render: (value?: string) => <Tag>{value || '-'}</Tag> },
        { title: t('updatedAt'), dataIndex: 'updatedAt', width: 180, render: formatDate },
        {
            title: t('actions'),
            key: 'actions',
            fixed: screens.md ? 'right' : false,
            width: 290,
            render: (_: unknown, record) => (
                <Space size={6}>
                    <Button
                        size="small"
                        icon={<CloudSyncOutlined />}
                        loading={runningAction === `missing-GYING-${record.id}`}
                        disabled={Boolean(runningAction && runningAction !== `missing-GYING-${record.id}`)}
                        onClick={() => resolveMissingResource(record.id, 'GYING')}
                    >
                        {t('resourceHubResolveFromGying')}
                    </Button>
                    <Button
                        type="primary"
                        size="small"
                        icon={<SearchOutlined />}
                        loading={runningAction === `missing-PANSOU-${record.id}`}
                        disabled={Boolean(runningAction && runningAction !== `missing-PANSOU-${record.id}`)}
                        onClick={() => resolveMissingResource(record.id, 'PANSOU')}
                    >
                        {t('resourceHubResolveFromPanSou')}
                    </Button>
                </Space>
            ),
        },
    ];

    const invalidCheckColumns: ColumnsType<InvalidResourceCheck> = [
        { title: 'ID', dataIndex: 'id', width: 90 },
        { title: t('movieTitle'), dataIndex: 'movieTitle', width: 180, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('movieId'), dataIndex: 'movieId', width: 140, ellipsis: true },
        { title: t('status'), dataIndex: 'status', width: 110, render: (value?: string) => <Tag>{value || '-'}</Tag> },
        { title: t('resourceHubLinkStatus'), dataIndex: 'linkStatus', width: 140, render: (value?: string) => <Tag>{value || '-'}</Tag> },
        { title: t('resourceHubTransferStatus'), dataIndex: 'transferStatus', width: 140, render: (value?: string) => value || '-' },
        { title: t('resourceHubFolderState'), dataIndex: 'folderState', width: 140, render: (value?: string) => <Tag color={value === 'HAS_CONTENT' ? 'green' : value === 'EMPTY' ? 'red' : 'orange'}>{value || '-'}</Tag> },
        { title: t('resourceHubFolderItems'), dataIndex: 'folderItemCount', width: 100, render: (value?: number) => value ?? '-' },
        { title: t('resourceHubNextAction'), dataIndex: 'nextAction', width: 180, render: (value?: string) => value || '-' },
        { title: t('resourceHubError'), dataIndex: 'lastCheckError', render: (value?: string) => value ? <CopyableError text={value} /> : '-' },
    ];

    const reviewPanel = (target: Review | null) => {
        if (!target || (!target.invalid && !target.id)) return null;
        const isTask = target.tab === 'tasks';
        const isLink = target.key === 'resourceLinkId';
        const busy = isTask ? tasksLoading : discoveriesLoading;
        const task = tasks.find(row => String(row.id) === target.id);
        const discovery = discoveries.find(row => String(row.id) === target.id);
        const row = isTask ? task : isLink
            ? (String(reviewLink?.id) === target.id ? reviewLink : undefined)
            : discovery;
        const error = isTask ? task?.lastError : isLink ? reviewLink?.lastCheckError : discovery?.failureReason;
        const name = isTask ? task?.taskType : isLink ? reviewLink?.name : discovery?.title;
        const failure = reviewFailed
            ? t(isTask ? 'resourceHubTasksLoadFailed' : 'resourceHubDiscoveriesLoadFailed')
            : t('resourceHubReviewMissing');
        const type = t(isTask ? 'resourceHubTasks' : isLink ? 'resourceHubReviewLink' : 'resourceHubDiscoveries');
        return <div data-hub-review="" className="mb-4" style={{ overflowWrap: 'anywhere' }}>
            <Alert type={error || target.invalid || (!busy && (reviewFailed || !row)) ? 'warning' : 'info'} showIcon
                title={target.invalid ? t('resourceHubReviewInvalid') : t('resourceHubReviewRecord', { type, id: target.id })}
                description={<Space orientation="vertical" size={8} style={{ width: '100%', minWidth: 0 }}>
                    {busy && <span role="status">{t('loading')}</span>}
                    {!target.invalid && !busy && (row && !reviewFailed ? <>
                        <div>{[name, row.movieId, isLink ? reviewLink?.linkStatus : row.status].filter(Boolean).join(' · ')}</div>
                        {error && <CopyableError text={error} expanded />}
                        {'source' in row && row.source === 'ADMIN_MANUAL' && <Space wrap>
                            {t('resourceManualHelp')}{openFlow(row.movieId)}
                        </Space>}
                    </> : <span>{failure}</span>)}
                    <Space wrap>
                        {!isTask && !target.invalid && target.movieId &&
                            <Button size="small" onClick={() => clearReview(true)}>{t('resourceHubReviewMovie')}</Button>}
                        <Button size="small" onClick={() => clearReview()}>{t('resourceHubReviewClear')}</Button>
                    </Space>
                </Space>} />
        </div>;
    };

    const counts = overview?.taskStatusCounts || {};
    const collectionStats = overview?.collectionStats;
    const workerEffective = Boolean(overview?.enabled && overview?.worker.enabled);

    // Locale and admin session are client-side; keep the first render identical to SSR.
    if (!hydrated) return <div className="container mx-auto px-4 py-8" aria-busy="true" />;

    const filmSearch = selectedMovie
        ? <MovieDiscoveryPanel key={selectedMovie.id} movie={selectedMovie} found={found}
            runningAction={runningAction} onSearch={submitDiscovery}
            onChange={() => setFound(undefined)} onSave={saveSelected} />
        : lookup.loading ? <Card loading />
        : <Alert type="error" showIcon title={t(manualMovieId ? 'resourceHubScopedMissing' : 'filmTools.invalid')}
            action={<Space wrap>
                {manualMovieId && <Button onClick={lookup.refresh}>{t('retry')}</Button>}
                <Button href="/admin/resource-hub?tab=manual">{t('resourceHubManual')}</Button>
            </Space>} />;

    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="container mx-auto px-4 lg:px-8 py-8">
                <div className="mb-6 flex flex-col gap-4 md:flex-row md:items-center md:justify-between">
                    <div className="flex items-center gap-3">
                        <CloudSyncOutlined className="text-3xl text-blue-500" />
                        <div>
                            <Title level={1} className="!mb-1">{t('resourceHubTitle')}</Title>
                            <Text type="secondary">{t('resourceHubHint')}</Text>
                        </div>
                    </div>
                    <Button icon={<ReloadOutlined />} onClick={refreshAll} loading={loading || tasksLoading || discoveriesLoading || missingLoading}>
                        {t('resourceHubRefresh')}
                    </Button>
                </div>

                {overview && !overview.tmdbConfigured && (
                    <Alert
                        className="mb-4"
                        type="warning"
                        showIcon
                        message={t('resourceHubTmdbKeyMissingTitle')}
                        description={t('resourceHubTmdbKeyMissingDesc')}
                    />
                )}

                <Tabs className="adminSections"
                    activeKey={activeTab}
                    more={{ trigger: 'click' }}
                    onChange={(key) => {
                        if (review) clearReview();
                        updateLocation(key, key === 'tasks' && !taskReview ? taskMovieId : key === 'discoveries' && !discoveryReview
                            ? discoveryMovieId : key === 'duplicates' ? duplicateMovieId
                            : key === 'manual' ? manualMovieId || '' : '', taskReview ? undefined : taskStatus);
                        setActiveTab(key);
                        setVisitedTabs((prev) => (prev[key] ? prev : { ...prev, [key]: true }));
                    }}
                    items={[
                        {
                            key: 'dashboard',
                            label: t('resourceHubDashboard'),
                            children: (
                                <Row gutter={[16, 16]}>
                                    <Col xs={12} md={6}>
                                        <Card loading={loading}>
                                            <Statistic
                                                title={(
                                                    <Tooltip title={t('resourceHubPendingTasksHelp')}>
                                                        <span>{t('resourceHubPendingTasks')} <QuestionCircleOutlined /></span>
                                                    </Tooltip>
                                                )}
                                                value={counts.PENDING || 0}
                                                prefix={<DatabaseOutlined />}
                                            />
                                        </Card>
                                    </Col>
                                    <Col xs={12} md={6}>
                                        <Card loading={loading}>
                                            <Statistic title={t('resourceHubDiscovered')} value={overview?.discoveredCount || 0} />
                                        </Card>
                                    </Col>
                                    <Col xs={12} md={6}>
                                        <Card loading={loading}>
                                            <Statistic title={t('resourceHubPendingTransfers')} value={overview?.pendingQuarkTransfers || 0} />
                                        </Card>
                                    </Col>
                                    <Col xs={12} md={6}>
                                        <Card loading={loading}>
                                            <Statistic title={t('resourceHubPendingPublish')} value={overview?.savedDiscoveryCount || 0} />
                                        </Card>
                                    </Col>
                                    <Col xs={24}>
                                        <Card title={t('resourceHubCollectionStats')} loading={loading}>
                                            <Row gutter={[16, 16]}>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic title={t('resourceHubTmdbMovies')} value={collectionStats?.tmdbMovies || 0} />
                                                </Col>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic title={t('resourceHubTmdbSynced24h')} value={collectionStats?.tmdbSyncedLast24Hours || 0} />
                                                </Col>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic title={t('resourceHubTmdbCreated24h')} value={collectionStats?.tmdbCreatedLast24Hours || 0} />
                                                </Col>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic
                                                        title={t('resourceHubTmdbTasks24h')}
                                                        value={collectionStats?.tmdbTasksLast24Hours || 0}
                                                        suffix={`/ ${collectionStats?.tmdbFailedLast24Hours || 0} ${t('resourceHubFailedShort')}`}
                                                    />
                                                </Col>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic title={t('resourceHubDiscoveries24h')} value={collectionStats?.discoveriesLast24Hours || 0} />
                                                </Col>
                                                <Col xs={12} md={8} xl={4}>
                                                    <Statistic title={t('resourceHubResourcesSaved24h')} value={collectionStats?.resourcesSavedLast24Hours || 0} />
                                                </Col>
                                            </Row>
                                        </Card>
                                    </Col>
                                    <Col xs={24} xl={10}>
                                        <Card title={t('resourceHubRuntime')} loading={loading}>
                                            <Space direction="vertical" size="middle" className="w-full">
                                                <Descriptions column={1} size="small">
                                                    <Descriptions.Item label={t('resourceHubTitle')}>
                                                        {boolTag(Boolean(overview?.enabled))}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubWorkerEffective')}>
                                                        {boolTag(workerEffective)}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubWorkerRunning')}>
                                                        {boolTag(Boolean(overview?.worker.running), t('yes'), t('no'))}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubScheduleDelay')}>
                                                        {formatDelay(overview?.worker.fixedDelayMs)}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubLatestTmdbTask')}>
                                                        {collectionStats?.latestTmdbTaskAt
                                                            ? `${t(`resourceHubSource.${collectionStats.latestTmdbTaskSource}`, { defaultValue: collectionStats.latestTmdbTaskSource })} / ${t(`resourceHubStatus.${collectionStats.latestTmdbTaskStatus}`, { defaultValue: collectionStats.latestTmdbTaskStatus })} / ${formatDate(collectionStats.latestTmdbTaskAt)}`
                                                            : '-'}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubNextTmdbRun')}>
                                                        {formatDate(collectionStats?.nextTmdbRunAt)}
                                                    </Descriptions.Item>
                                                    <Descriptions.Item label={t('resourceHubAutoApprove')}>
                                                        {boolTag(Boolean(overview?.autoApprove), t('resourceHubAutoApproveOn'), t('resourceHubAutoApproveOff'))}
                                                    </Descriptions.Item>
                                                </Descriptions>
                                                <Alert
                                                    type={workerEffective ? 'success' : 'info'}
                                                    showIcon
                                                    message={workerEffective ? t('resourceHubWorkerReady') : t('resourceHubWorkerPaused')}
                                                    description={workerEffective ? t('resourceHubWorkerReadyDesc') : t('resourceHubWorkerPausedDesc')}
                                                />
                                            </Space>
                                        </Card>
                                    </Col>
                                    <Col xs={24} xl={14}>
                                        <Card title={t('resourceHubConnections')} loading={loading}>
                                            <Row gutter={[12, 12]}>
                                                <Col xs={24} md={8}>
                                                    <div className="rounded border border-gray-200 p-3 dark:border-zinc-700">
                                                        <Space direction="vertical" size={4}>
                                                            <Text strong>TMDB</Text>
                                                            {overview?.tmdbConfigured
                                                                ? <Tag color="green">{t('resourceHubConfigured')}</Tag>
                                                                : <Tag color="red">{t('resourceHubNotRead')}</Tag>}
                                                            <Text type="secondary">{t('resourceHubTmdbKeyHelp')}</Text>
                                                        </Space>
                                                    </div>
                                                </Col>
                                                <Col xs={24} md={8}>
                                                    <div className="rounded border border-gray-200 p-3 dark:border-zinc-700">
                                                        <Space direction="vertical" size={4}>
                                                            <Text strong>PanSou</Text>
                                                            <Tag icon={<ApiOutlined />}>{overview?.pansouBaseUrl || '-'}</Tag>
                                                            <Tag color={overview?.pansouApiConfigured ? 'green' : 'default'}>
                                                                {overview?.pansouApiBaseUrl || 'panso.best'}
                                                            </Tag>
                                                            <Text type="secondary">{t('resourceHubPanSouHelp')}</Text>
                                                        </Space>
                                                    </div>
                                                </Col>
                                                <Col xs={24} md={8}>
                                                    <div className="rounded border border-gray-200 p-3 dark:border-zinc-700">
                                                        <Space direction="vertical" size={4}>
                                                            <Text strong>Quark Auto Save</Text>
                                                            <Tag icon={<ApiOutlined />}>{overview?.quarkBaseUrl || '-'}</Tag>
                                                            <Text type="secondary">{t('resourceHubQuarkHelp')}</Text>
                                                        </Space>
                                                    </div>
                                                </Col>
                                            </Row>
                                        </Card>
                                    </Col>
                                </Row>
                            ),
                        },
                        {
                            key: 'duplicates',
                            label: t('resourceHubDuplicates.tab'),
                            children: <Card><DuplicateMovieScanner initialMovieId={duplicateMovieId} /></Card>,
                        },
                        {
                            key: 'automation',
                            label: t('resourceHubAutoSettings'),
                            children: (
                                <Row gutter={[16, 16]}>
                                    <Col xs={24}>
                                        <Card title={t('resourceHubAutoSettings')} loading={loading}>
                                            <Form form={configForm} layout="vertical" onFinish={saveConfig}>
                                                <Alert className="mb-4" type="info" showIcon
                                                    title={t('resourceHubMetadataOnlyHelp')} />
                                                <Row gutter={12}>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item name="enabled" label={t('resourceHubMasterSwitch')} valuePropName="checked">
                                                            <Switch />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item name="workerEnabled" label={t('resourceHubWorkerSwitch')} valuePropName="checked">
                                                            <Switch />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item name="tmdbAutoSyncEnabled" label={t('resourceHubTmdbAutoSync')} valuePropName="checked">
                                                            <Switch />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item name="gyingAutoSyncEnabled" label={t('resourceHubGyingAutoSync')} valuePropName="checked">
                                                            <Switch />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataUpdatesOnlySettings provider="tmdb" />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <Form.Item name="tmdbAutoSyncSources" label={t('resourceHubTmdbSources')}>
                                                            <Select mode="multiple" options={tmdbSourceOptions} />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="tmdbAutoSyncIntervalHours" label={t('resourceHubSyncInterval')}>
                                                            <InputNumber min={1} max={720} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="tmdbAutoSyncMaxItems" label={t('resourceHubSyncItems')}>
                                                            <InputNumber min={1} max={100} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataSyncIntervalHelp provider="tmdb" />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataCrawlRanges provider="tmdb" options={tmdbSourceOptions} />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataUpdatesOnlySettings provider="gying" />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <Form.Item name="gyingAutoSyncSources" label={t('resourceHubGyingSources')}>
                                                            <Select mode="multiple" options={gyingSourceOptions} />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="gyingAutoSyncIntervalHours" label={t('resourceHubGyingSyncInterval')}>
                                                            <InputNumber min={1} max={720} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="gyingAutoSyncMaxItems" label={t('resourceHubGyingSyncItems')}>
                                                            <InputNumber min={1} max={20} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataSyncIntervalHelp provider="gying" />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <MetadataCrawlRanges provider="gying" options={gyingSourceOptions}
                                                            pausedSources={overview?.config.gyingAutoSyncPausedSources}
                                                            pausingSource={pausingGyingSource} pauseDisabled={savingConfig}
                                                            onPauseChange={changeGyingSourcePause} />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <Card size="small" title={t('resourceHubTvmazeTitle')} data-testid="tvmaze-settings">
                                                            <Text type="secondary">{t('resourceHubTvmazeHelp')}</Text>
                                                            <Row gutter={12} className="mt-3">
                                                                <Col xs={24} md={8}>
                                                                    <Form.Item name="tvmazeAutoSyncEnabled" label={t('resourceHubTvmazeAutoSync')} valuePropName="checked">
                                                                        <Switch data-testid="tvmaze-auto-sync-switch" />
                                                                    </Form.Item>
                                                                </Col>
                                                                <Col xs={12} md={8}>
                                                                    <Form.Item name="tvmazeAutoSyncIntervalHours" label={t('resourceHubSyncInterval')}>
                                                                        <InputNumber min={1} max={720} className="w-full" />
                                                                    </Form.Item>
                                                                </Col>
                                                                <Col xs={12} md={8}>
                                                                    <Form.Item name="tvmazeAutoSyncMaxItems" label={t('resourceHubSyncItems')}>
                                                                        <InputNumber min={1} max={10} className="w-full" />
                                                                    </Form.Item>
                                                                </Col>
                                                            </Row>
                                                            <Text type="secondary">
                                                                {tvmaze ? t('resourceHubTvmazeProgress', {
                                                                    status: tvmaze.status,
                                                                    checkedAt: tvmaze.checkedAt ? new Date(tvmaze.checkedAt).toLocaleString() : '—',
                                                                    attempted: tvmaze.attempted,
                                                                    processed: tvmaze.processed,
                                                                    failed: tvmaze.failed ?? '—',
                                                                    pending: tvmaze.pending,
                                                                    deferred: tvmaze.deferred,
                                                                }) : t('resourceHubTvmazeNoChecks')}
                                                            </Text>
                                                            {tvmaze && (tvmaze.exhausted > 0 || (tvmaze.yearReview ?? 0) > 0) && (
                                                                <Alert className="mt-3" type="warning" showIcon title={t('resourceHubTvmazeReview', {
                                                                    exhausted: tvmaze.exhausted, years: tvmaze.yearReview ?? '—',
                                                                })} />
                                                            )}
                                                            {tvmaze?.coverageGap && (
                                                                <Alert className="mt-3" type="warning" showIcon title={t('resourceHubTvmazeGap')} />
                                                            )}
                                                        </Card>
                                                    </Col>
                                                    <Col xs={24}>
                                                        <Alert type="info" showIcon title={t('resourceHubCrawlHelp')} />
                                                    </Col>
                                                    <Col xs={24}>
                                                        <Title level={5}>{t('resourceHubCrawlProgress')}</Title>
                                                        <Text type="secondary">{t('resourceHubCrawlProgressHelp')}</Text>
                                                        <Table<MetadataCrawlProgress>
                                                            data-testid="metadata-crawl-progress"
                                                            size="small" pagination={false} scroll={{ x: 960 }}
                                                            rowKey={(row) => `${row.provider}:${row.source}`}
                                                            dataSource={overview?.config.metadataCrawlProgress || []}
                                                            columns={[
                                                                { title: t('resourceHubCrawlSource'), key: 'source', render: (_, row) => `${row.provider} / ${t(`${row.provider === 'GYING' ? 'resourceHubGyingSource' : 'resourceHubSource'}.${row.source}`, { defaultValue: row.source })}` },
                                                                { title: t('resourceHubCrawlRange'), key: 'range', width: 180, render: (_, row) => <div>
                                                                    <div>{`${row.startPage}–${row.endPage}`}</div>
                                                                    {providerUpdatesOnly(overview?.config, row.provider) && <Text type="secondary">
                                                                        {t('resourceHubFullProgressRetained')}
                                                                    </Text>}
                                                                    {Number.isInteger(row.observedTotalPages) && (row.observedTotalPages as number) >= 0
                                                                        && <Text type="secondary">{t('resourceHubCrawlObservedLastPage')}: {row.observedTotalPages}</Text>}
                                                                </div> },
                                                                { title: t('resourceHubCrawlNext'), key: 'next', render: (_, row) => {
                                                                    const position = t('resourceHubCrawlPosition', { page: row.nextPage, item: row.nextItem });
                                                                    return providerUpdatesOnly(overview?.config, row.provider)
                                                                        ? t('resourceHubFullProgressPositionRetained', { position }) : position;
                                                                 } },
                                                                { title: t('resourceHubCrawlState'), dataIndex: 'status', render: (value: string, row) => {
                                                                    if (providerUpdatesOnly(overview?.config, row.provider)) return t('resourceHubFullCollectionPausedForUpdates');
                                                                    const paused = overview?.config.gyingAutoSyncPausedSources?.[row.source];
                                                                    const status = row.provider === 'GYING' && paused ? 'PAUSED'
                                                                        : row.provider === 'GYING' && value === 'PAUSED' ? 'RESUMED' : value;
                                                                    return t(`resourceHubCrawlStatus.${status}`, { defaultValue: status });
                                                                } },
                                                                { title: t('resourceHubCrawlAvailabilityLabel'), key: 'availability', width: 280, render: (_, row) => {
                                                                    if (row.status !== 'SUCCEEDED' || !row.availability) return '-';
                                                                    const reason = row.availability === 'EMPTY_RANGE' && Number.isInteger(row.observedTotalPages)
                                                                        && (row.observedTotalPages as number) < row.startPage
                                                                        ? t('resourceHubCrawlRangeBeyondLastPage', { total: row.observedTotalPages, start: row.startPage, end: row.endPage })
                                                                        : row.availability !== 'AVAILABLE' ? t(`resourceHubCrawlAvailabilityHelp.${row.availability}`) : null;
                                                                    return <div>
                                                                        <Tag color={row.availability === 'AVAILABLE' ? 'green' : 'default'}>
                                                                            {t(`resourceHubCrawlAvailability.${row.availability}`)}
                                                                        </Tag>
                                                                        {reason && <div><Text type="secondary">{reason}</Text></div>}
                                                                        {row.availability === 'EMPTY_RANGE' && row.nextCheckAt && <div>
                                                                            <Text type="secondary">{t('resourceHubCrawlNextCheckAt')}: {formatCrawlCheckDate(row.nextCheckAt)}</Text>
                                                                        </div>}
                                                                    </div>;
                                                                } },
                                                            ]}
                                                        />
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="tmdbDiscoveryMaxResults" label={t('resourceHubDiscoveryLimit')}>
                                                            <InputNumber min={1} max={50} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col xs={12} md={8}>
                                                        <Form.Item name="workerTaskLimit" label={t('resourceHubTaskLimit')}>
                                                            <InputNumber min={1} max={20} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                </Row>
                                                <Card className="my-4" title={t('resourceHubWeeklyTitle')} data-testid="weekly-transfer-settings">
                                                    <Alert className="mb-4" type="warning" showIcon title={t('resourceHubWeeklyHelp')} />
                                                    <Form.List name="weeklyTransferSchedules">
                                                        {(fields) => fields.map(({ key, name, ...rest }) => {
                                                            const schedule = overview?.config.weeklyTransferSchedules?.[name];
                                                            const type = schedule?.typeCode || ['mv', 'tv', 'ac'][name];
                                                            return <Card key={key} size="small" className="mb-3" title={t(`resourceHubWeeklyType.${type}`)}>
                                                                <Form.Item {...rest} name={[name, 'typeCode']} hidden><Input /></Form.Item>
                                                                <Row gutter={12}>
                                                                    <Col xs={8}><Form.Item {...rest} name={[name, 'enabled']} label={t('resourceHubWeeklyEnabled')} valuePropName="checked"><Switch /></Form.Item></Col>
                                                                    <Col xs={8}><Form.Item {...rest} name={[name, 'intervalDays']} label={t('resourceHubWeeklyDays')}
                                                                        rules={[{ required: true, type: 'integer', min: 1, max: 365 }]}><InputNumber min={1} max={365} precision={0} className="w-full" /></Form.Item></Col>
                                                                    <Col xs={8}><Form.Item {...rest} name={[name, 'maxItems']} label={t('resourceHubWeeklyLimit')}
                                                                        rules={[{ required: true, type: 'integer', min: 1, max: 20 }]}><InputNumber min={1} max={20} precision={0} className="w-full" /></Form.Item></Col>
                                                                </Row>
                                                                <div>{t('resourceHubWeeklyNext')}: {formatDate(schedule?.nextRunAt)}</div>
                                                                <Text type="secondary">{t('resourceHubWeeklyLast')}: {formatDate(schedule?.lastRunAt)} / {t(`resourceHubCrawlStatus.${schedule?.lastStatus || 'NOT_STARTED'}`, { defaultValue: schedule?.lastStatus || '-' })}</Text>
                                                            </Card>;
                                                        })}
                                                    </Form.List>
                                                </Card>
                                                <Button type="primary" htmlType="submit" icon={<SaveOutlined />} loading={savingConfig}
                                                    disabled={Boolean(pausingGyingSource)}>
                                                    {t('resourceHubSaveSettings')}
                                                </Button>
                                            </Form>
                                        </Card>
                                    </Col>
                                </Row>
                            ),
                        },
                        {
                            key: 'manual',
                            label: t('resourceHubManual'),
                            children: scoped ? filmSearch : (
                                <Row gutter={[16, 16]}>
                                    <Col xs={24} lg={12}>
                                        <Card title={t('resourceHubTmdbManualTitle')}>
                                            <Form
                                                form={tmdbForm}
                                                layout="vertical"
                                                initialValues={{ source: 'TRENDING_MOVIE_DAY', page: 1, maxItems: 20, runNow: true }}
                                                onFinish={submitTmdbSync}
                                            >
                                                <Form.Item name="source" label={t('resourceHubSourceLabel')} rules={[{ required: true }]}>
                                                    <Select options={tmdbSourceOptions} />
                                                </Form.Item>
                                                <Row gutter={12}>
                                                    <Col span={12}>
                                                        <Form.Item name="page" label={t('resourceHubSyncPage')} rules={[{ required: true }]}>
                                                            <InputNumber min={1} max={20} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                    <Col span={12}>
                                                        <Form.Item name="maxItems" label={t('resourceHubSyncItems')} rules={[{ required: true }]}>
                                                            <InputNumber min={1} max={100} className="w-full" />
                                                        </Form.Item>
                                                    </Col>
                                                </Row>
                                                <Form.Item name="runNow" label={t('resourceHubRunNow')} valuePropName="checked">
                                                    <Switch />
                                                </Form.Item>
                                                <Button type="primary" htmlType="submit" icon={<CloudSyncOutlined />} loading={runningAction === 'tmdb'}>
                                                    {t('resourceHubCreateSync')}
                                                </Button>
                                            </Form>
                                        </Card>
                                    </Col>
                                    <Col xs={24} lg={12}>
                                        <Card title={t('resourceHubDiscoveryManualTitle')}>
                                            <Form
                                                form={discoveryForm}
                                                layout="vertical"
                                                initialValues={{ maxResults: 10, refresh: true, runNow: true }}
                                                onFinish={submitDiscovery}
                                            >
                                                <Form.Item name="movieTitle" label={t('resourceHubMovieLookup')} rules={[{ required: true }]}>
                                                    <Input placeholder={t('resourceHubMovieLookupPlaceholder')} />
                                                </Form.Item>
                                                <Form.Item name="keyword" label={t('resourceHubKeyword')}>
                                                    <Input placeholder={t('resourceHubKeywordPlaceholder')} />
                                                </Form.Item>
                                                <Form.Item name="maxResults" label={t('resourceHubDiscoveryLimit')} rules={[{ required: true }]}>
                                                    <InputNumber min={1} max={50} className="w-full" />
                                                </Form.Item>
                                                <Space size="large">
                                                    <Form.Item name="refresh" label={t('resourceHubIgnoreCooldown')} valuePropName="checked">
                                                        <Switch />
                                                    </Form.Item>
                                                    <Form.Item name="runNow" label={t('resourceHubRunNow')} valuePropName="checked">
                                                        <Switch />
                                                    </Form.Item>
                                                </Space>
                                                <div>
                                                    <Button type="primary" htmlType="submit" icon={<SearchOutlined />} loading={runningAction === 'discover'}>
                                                        {t('resourceHubCreateDiscovery')}
                                                    </Button>
                                                </div>
                                            </Form>
                                        </Card>
                                    </Col>
                                    <Col xs={24}>
                                        <Card title={t('resourceHubBatchActions')} loading={loading}>
                                            <Space direction="vertical" className="w-full">
                                                <Button
                                                    block
                                                    type="primary"
                                                    icon={<PlayCircleOutlined />}
                                                    loading={runningAction === 'worker'}
                                                    onClick={() => runAction('worker', '/api/admin/resource-hub/worker/run-once?force=true')}
                                                >
                                                    {t('resourceHubRunWorker')}
                                                </Button>
                                                <Text type="secondary">{t('resourceHubRunWorkerHelp')}</Text>
                                                <Space.Compact block className="[&>button]:h-auto [&>button]:min-h-11 [&>button]:min-w-0 [&>button]:flex-1 [&>button]:whitespace-normal">
                                                    <InputNumber min={1} max={100} value={publishLimit} onChange={(value) => setPublishLimit(value || 20)} />
                                                    <Button
                                                        icon={<ShareAltOutlined />}
                                                        loading={runningAction === 'publish'}
                                                        onClick={() => runAction('publish', `/api/admin/resource-hub/discoveries/publish?limit=${publishLimit}`)}
                                                    >
                                                        {t('resourceHubPublishPending')}
                                                    </Button>
                                                </Space.Compact>
                                                <Text type="secondary">{t('resourceHubPublishPendingHelp')}</Text>
                                                <Button
                                                    block
                                                    icon={<SearchOutlined />}
                                                    loading={invalidChecksLoading}
                                                    onClick={fetchInvalidChecks}
                                                >
                                                    {t('resourceHubDetectInvalid')}
                                                </Button>
                                                <Text type="secondary">{t('resourceHubDetectInvalidHelp')}</Text>
                                                <Button
                                                    block
                                                    icon={<CloudSyncOutlined />}
                                                    loading={runningAction === 'repair-invalid'}
                                                    onClick={repairInvalidResources}
                                                >
                                                    {t('resourceHubRepairInvalid')}
                                                </Button>
                                                <Text type="secondary">{t('resourceHubRepairInvalidHelp')}</Text>
                                                {invalidChecks.length > 0 && (
                                                    <LibraryTable<InvalidResourceCheck>
                                                        highlights={['movieTitle', 'id', 'status', 'linkStatus', 'folderState', 'nextAction', 'lastCheckError']}
                                                        size="small"
                                                        columns={invalidCheckColumns}
                                                        dataSource={invalidChecks}
                                                        rowKey="id"
                                                        pagination={{ pageSize: 5 }}
                                                        scroll={{ x: 1200 }}
                                                    />
                                                )}
                                                <Space.Compact block className="[&>button]:h-auto [&>button]:min-h-11 [&>button]:min-w-0 [&>button]:flex-1 [&>button]:whitespace-normal">
                                                    <Button
                                                        icon={<SearchOutlined />}
                                                        loading={runningAction === 'pollution-dry'}
                                                        onClick={() => runResultAction(
                                                            'pollution-dry',
                                                            '/api/admin/resource-hub/cleanup/mismatched-resources?dryRun=true&limit=500',
                                                            (data) => t('resourceHubPollutionDryRunDone', { count: data.candidates || 0 }),
                                                        )}
                                                    >
                                                        {t('resourceHubPollutionDryRun')}
                                                    </Button>
                                                    <Button
                                                        danger
                                                        loading={runningAction === 'pollution-execute'}
                                                        onClick={() => runResultAction(
                                                            'pollution-execute',
                                                            '/api/admin/resource-hub/cleanup/mismatched-resources?dryRun=false&limit=500',
                                                            (data) => t('resourceHubPollutionDone', { cleaned: data.cleaned || 0 }),
                                                        )}
                                                    >
                                                        {t('resourceHubPollutionExecute')}
                                                    </Button>
                                                </Space.Compact>
                                            </Space>
                                        </Card>
                                    </Col>
                                </Row>
                            ),
                        },
                        {
                            key: 'drive-workflows',
                            label: t('cloudDriveWorkflows.title'),
                            children: (
                                <Row gutter={[16, 16]}>
                                    <Col xs={24}>
                                        <DriveWorkflowSettings workflows={overview?.config.driveWorkflows} loading={loading} hubEnabled={overview?.config.enabled === true}
                                            onSave={saveDriveWorkflow} onRunTransfers={runDriveTransfers} onReadBaiduSession={readBaiduSession}
                                            onStartBaiduLogin={startBaiduLogin} onBaiduConnected={refreshBaiduConnection}
                                            onReadBaiduBackfill={readBaiduBackfill} onSaveBaiduBackfill={saveBaiduBackfill} onRunBaiduBackfill={runBaiduBackfill} onDeferBaiduUnknown={deferBaiduUnknown} />
                                        <DriveBackupAccounts request={requestJson} />
                                    </Col>
                                    <Col xs={24}>
                                        <Card title={t('resourceHubXunleiCredentials')} loading={loading}>
                                            <Form form={xunleiCredentialForm} layout="vertical" onFinish={saveXunleiCredentials}>
                                                <Alert
                                                    className="mb-4"
                                                    type="info"
                                                    showIcon
                                                    message={t('resourceHubXunleiCredentialsHelp')}
                                                />
                                                <Row gutter={12}>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item
                                                            name="xunleiAuthorization"
                                                            label={t('resourceHubXunleiAuthorization')}
                                                            extra={overview?.config.xunleiAuthorizationConfigured
                                                                ? t('resourceHubCredentialConfiguredKeepBlank')
                                                                : t('resourceHubCredentialNotConfigured')}
                                                        >
                                                            <Input.Password autoComplete="off" placeholder={t('resourceHubXunleiAuthorizationPlaceholder')} />
                                                        </Form.Item>
                                                        {overview?.config.xunleiAuthorizationExpiresAt && (
                                                            <Text type={overview.config.xunleiAuthorizationExpired ? 'danger' : 'secondary'}>
                                                                {t('resourceHubXunleiAuthorizationExpiresAt', {
                                                                    value: new Date(overview.config.xunleiAuthorizationExpiresAt).toLocaleString(),
                                                                })}
                                                            </Text>
                                                        )}
                                                    </Col>
                                                    <Col xs={24} md={12}>
                                                        <Form.Item
                                                            name="xunleiCaptchaToken"
                                                            label={t('resourceHubXunleiCaptchaToken')}
                                                            extra={overview?.config.xunleiCaptchaConfigured
                                                                ? t('resourceHubCredentialConfiguredKeepBlank')
                                                                : t('resourceHubCredentialNotConfigured')}
                                                        >
                                                            <Input.Password autoComplete="off" placeholder={t('resourceHubXunleiCaptchaPlaceholder')} />
                                                        </Form.Item>
                                                    </Col>
                                                </Row>
                                                <Button type="primary" htmlType="submit" icon={<SaveOutlined />} loading={savingConfig}>
                                                    {t('resourceHubUpdateXunleiCredentials')}
                                                </Button>
                                            </Form>
                                        </Card>
                                    </Col>
                                </Row>
                            ),
                        },
                        {
                            key: 'tasks',
                            label: t('resourceHubTasks'),
                            children: (
                                <Card>
                                    {reviewPanel(taskReview)}
                                    <Space className="mb-4" wrap>
                                        {!taskReview && <Input.Search
                                            key={taskMovieId} aria-label={t('movieId')}
                                            placeholder={t('movieId')} defaultValue={taskMovieId}
                                            maxLength={128} allowClear style={{ width: 240 }}
                                            onSearch={value => {
                                                setTaskMovieId(value.trim());
                                                setTaskPage(1);
                                                updateLocation('tasks', value, taskStatus);
                                            }}
                                        />}
                                        {!taskReview && (taskMovieId || taskType || taskStatus) && (
                                            <Button onClick={() => {
                                                setTaskType(undefined); setTaskStatus(undefined);
                                                setTaskMovieId(''); setTaskPage(1); updateLocation('tasks');
                                            }}>{t('filmTools.clearTasks')}</Button>
                                        )}
                                        <Select
                                            allowClear
                                            placeholder={t('resourceHubTaskTypeFilter')}
                                            options={TASK_TYPE_OPTIONS.map((value) => ({ value, label: t(`resourceHubTaskType.${value}`) }))}
                                            value={taskType}
                                            style={{ width: 180 }}
                                            onChange={(value) => {
                                                if (taskReview) clearReview();
                                                setTaskType(value);
                                                setTaskPage(1);
                                            }}
                                        />
                                        <Select
                                            allowClear
                                            placeholder={t('filterByStatus')}
                                            options={TASK_STATUS_OPTIONS.map((value) => ({ value, label: t(`resourceHubStatus.${value}`) }))}
                                            value={taskStatus}
                                            style={{ width: 160 }}
                                            onChange={(value) => {
                                                if (taskReview) clearReview();
                                                updateLocation('tasks', taskReview ? '' : taskMovieId, value);
                                                setTaskStatus(value);
                                                setTaskPage(1);
                                            }}
                                        />
                                        <Button icon={<ReloadOutlined />} loading={tasksLoading} onClick={fetchTasks}>{t('resourceHubRefreshTasks')}</Button>
                                    </Space>
                                    <LibraryTable<ResourceHubTask>
                                        highlights={['taskType', 'id', 'status', 'keyword', 'source', 'movieId', 'lastError']}
                                        columns={taskColumns}
                                        dataSource={tasks}
                                        rowKey="id"
                                        loading={tasksLoading}
                                        scroll={{ x: 1680 }}
                                        locale={{ emptyText: <Empty description={t('resourceHubNoTasks')} /> }}
                                        pagination={{
                                            current: taskPage,
                                            pageSize: 20,
                                            total: taskTotal,
                                            onChange: setTaskPage,
                                            showTotal: (total) => t('resourceHubTotalTasks', { count: total }),
                                        }}
                                    />
                                </Card>
                            ),
                        },
                        {
                            key: 'discoveries',
                            label: t('resourceHubDiscoveries'),
                            children: (
                                <Card>
                                    {reviewPanel(discoveryReview)}
                                    <Space className="mb-4" wrap>
                                        <Input.Search
                                            placeholder={t('resourceHubTitleSearch')}
                                            key={discoveryKeyword}
                                            defaultValue={discoveryKeyword}
                                            allowClear
                                            style={{ width: 300, maxWidth: 'calc(100vw - 92px)' }}
                                            onSearch={(value) => {
                                                if (discoveryReview?.id || discoveryReview?.invalid) clearReview(true);
                                                setDiscoveryKeyword(value);
                                                setSelectedDiscoveryIds([]);
                                                setDiscoveryPage(1);
                                            }}
                                        />
                                        <Input.Search
                                            placeholder={t('movieId')}
                                            maxLength={128}
                                            key={discoveryMovieId}
                                            defaultValue={discoveryMovieId}
                                            allowClear
                                            style={{ width: 240 }}
                                            onSearch={(value) => {
                                                if (discoveryReview) clearReview();
                                                updateLocation('discoveries', value);
                                                setDiscoveryMovieId(value.trim());
                                                setSelectedDiscoveryIds([]);
                                                setDiscoveryPage(1);
                                            }}
                                        />
                                        <Select
                                            allowClear
                                            placeholder={t('filterByStatus')}
                                            options={DISCOVERY_STATUS_OPTIONS.map((value) => ({ value, label: t(`resourceHubStatus.${value}`) }))}
                                            value={discoveryStatus}
                                            style={{ width: 160 }}
                                            onChange={(value) => {
                                                if (discoveryReview?.id || discoveryReview?.invalid) clearReview(true);
                                                setDiscoveryStatus(value);
                                                setSelectedDiscoveryIds([]);
                                                setDiscoveryPage(1);
                                            }}
                                        />
                                        <Select
                                            value={discoverySortOrder}
                                            style={{ width: 160 }}
                                            options={[
                                                { value: 'desc', label: t('resourceHubNewestFirst') },
                                                { value: 'asc', label: t('resourceHubOldestFirst') },
                                            ]}
                                            onChange={(value) => {
                                                setDiscoverySortOrder(value);
                                                setSelectedDiscoveryIds([]);
                                                setDiscoveryPage(1);
                                            }}
                                        />
                                        <Button icon={<ReloadOutlined />} loading={discoveriesLoading} onClick={fetchDiscoveries}>{t('resourceHubRefreshResults')}</Button>
                                        <Button
                                            icon={<CloudSyncOutlined />}
                                            loading={runningAction === 'reconcile-discoveries'}
                                            onClick={reconcileDiscoveries}
                                        >
                                            {t('resourceHubReconcileDiscoveries')}
                                        </Button>
                                    </Space>
                                    <Space className="mb-4" wrap>
                                        <Text type="secondary">
                                            {t('resourceHubSelectedCount', { count: selectedDiscoveryIds.length })}
                                        </Text>
                                        {selectedDiscoveryIds.length > 0 && <Button onClick={() => setSelectedDiscoveryIds([])}>
                                            {t('clearSelection')}
                                        </Button>}
                                        <Button
                                            icon={<ShareAltOutlined />}
                                            disabled={!selectedDiscoveryIds.length || discoveriesLoading || !!runningAction}
                                            loading={runningAction === 'batch-publish'}
                                            onClick={() => runDiscoveryBatch(
                                                'batch-publish',
                                                '/api/admin/resource-hub/discoveries/batch/publish',
                                            )}
                                        >
                                            {t('resourceHubBatchPublish')}
                                        </Button>
                                        <Button
                                            icon={<CloudSyncOutlined />}
                                            disabled={!selectedDiscoveryIds.length || discoveriesLoading || !!runningAction}
                                            loading={runningAction === 'batch-retry'}
                                            onClick={() => runDiscoveryBatch(
                                                'batch-retry',
                                                '/api/admin/resource-hub/discoveries/batch/retry-share-publish',
                                            )}
                                        >
                                            {t('resourceHubBatchRetryShare')}
                                        </Button>
                                        <Button
                                            icon={<CloudSyncOutlined />}
                                            loading={runningAction === 'retry-discovered'}
                                            onClick={() => runResultAction(
                                                'retry-discovered',
                                                '/api/admin/resource-hub/discoveries/retry-discovered',
                                                (data) => data.status === 'SKIPPED'
                                                    ? `${t('resourceHubRetryDiscoveredSkipped')}: ${String(data.reason || '')}`
                                                    : t('resourceHubRetryDiscoveredDone', {
                                                        checked: Number(data.checked || 0),
                                                        succeeded: Number(data.succeeded || 0),
                                                        failed: Number(data.failed || 0),
                                                        skipped: Number(data.skipped || 0),
                                                    }),
                                            )}
                                        >
                                            {t('resourceHubRetryDiscovered')}
                                        </Button>
                                        <Button
                                            type="primary"
                                            icon={<ShareAltOutlined />}
                                            disabled={!selectedDiscoveryIds.length || discoveriesLoading || !!runningAction}
                                            loading={runningAction === 'batch-qq'}
                                            onClick={() => runDiscoveryBatch(
                                                'batch-qq',
                                                '/api/admin/resource-hub/discoveries/batch/qq-channel-post?runNow=true',
                                            )}
                                        >
                                            {t('resourceHubBatchQqPost')}
                                        </Button>
                                    </Space>
                                    <LibraryTable<DiscoveryResult>
                                        highlights={['title', 'id', 'status', 'provider', 'quality', 'movieId', 'failureReason']}
                                        columns={discoveryColumns}
                                        dataSource={discoveries}
                                        rowKey="id"
                                        loading={discoveriesLoading}
                                        rowSelection={{
                                            selectedRowKeys: selectedDiscoveryIds,
                                            getCheckboxProps: record => ({ disabled: record.source === 'ADMIN_MANUAL' }),
                                            preserveSelectedRowKeys: true,
                                            onChange: setSelectedDiscoveryIds,
                                        }}
                                        scroll={{ x: 2260 }}
                                        locale={{ emptyText: <Empty description={t('resourceHubNoDiscoveries')} /> }}
                                        pagination={{
                                            current: discoveryPage,
                                            pageSize: 20,
                                            total: discoveryTotal,
                                            onChange: setDiscoveryPage,
                                            showTotal: (total) => t('resourceHubTotalDiscoveries', { count: total }),
                                        }}
                                    />
                                    {retryDiscoveredItems.length > 0 && (
                                        <Table
                                            className="mt-4"
                                            size="small"
                                            rowKey={(record) => String(record.discoveryResultId)}
                                            pagination={{ pageSize: 10 }}
                                            dataSource={retryDiscoveredItems}
                                            columns={[
                                                { title: 'ID', dataIndex: 'discoveryResultId', width: 100 },
                                                { title: t('resourceHubStatus'), dataIndex: 'status', width: 120 },
                                                { title: t('resourceHubError'), render: (_, record) => String(record.error || record.reason || '') },
                                            ]}
                                        />
                                    )}
                                </Card>
                            ),
                        },
                        {
                            key: 'missing-resources',
                            label: t('resourceHubMissingResources'),
                            children: (
                                <Card>
                                    <Space className="mb-4" wrap>
                                        <Input.Search
                                            placeholder={t('resourceHubMissingSearchPlaceholder')}
                                            allowClear
                                            style={{ width: 320 }}
                                            onSearch={(value) => {
                                                setSelectedMissingIds([]);
                                                setMissingKeyword(value);
                                                setMissingPage(1);
                                            }}
                                        />
                                        <Select
                                            value={missingSortOrder}
                                            style={{ width: 160 }}
                                            options={[
                                                { value: 'desc', label: t('resourceHubNewestFirst') },
                                                { value: 'asc', label: t('resourceHubOldestFirst') },
                                            ]}
                                            onChange={(value) => {
                                                setSelectedMissingIds([]);
                                                setMissingSortOrder(value);
                                                setMissingPage(1);
                                            }}
                                        />
                                        <Button icon={<ReloadOutlined />} loading={missingLoading} onClick={fetchMissingResources}>
                                            {t('refresh')}
                                        </Button>
                                    </Space>
                                    <Space className="mb-4" wrap>
                                        <Text type="secondary">
                                            {t('resourceHubSelectedCount', { count: selectedMissingIds.length })}
                                        </Text>
                                        {selectedMissingIds.length > 0 && (
                                            <Button onClick={() => setSelectedMissingIds([])}>{t('clearSelection')}</Button>
                                        )}
                                        <Button
                                            icon={<CloudSyncOutlined />}
                                            disabled={!selectedMissingIds.length || missingLoading || !!runningAction}
                                            loading={runningAction === 'missing-batch-GYING'}
                                            onClick={() => resolveMissingResourcesBatch('GYING')}
                                        >
                                            {t('resourceHubBatchResolveFromGying')}
                                        </Button>
                                        <Button
                                            type="primary"
                                            icon={<SearchOutlined />}
                                            disabled={!selectedMissingIds.length || missingLoading || !!runningAction}
                                            loading={runningAction === 'missing-batch-PANSOU'}
                                            onClick={() => resolveMissingResourcesBatch('PANSOU')}
                                        >
                                            {t('resourceHubBatchResolveFromPanSou')}
                                        </Button>
                                    </Space>
                                    <LibraryTable<MissingResourceMovie>
                                        highlights={['title', 'category', 'year', 'resourceStatus']}
                                        columns={missingResourceColumns}
                                        dataSource={missingResources}
                                        rowKey="id"
                                        loading={missingLoading}
                                        rowSelection={{
                                            selectedRowKeys: selectedMissingIds,
                                            preserveSelectedRowKeys: true,
                                            onChange: setSelectedMissingIds,
                                        }}
                                        scroll={{ x: 1300 }}
                                        locale={{ emptyText: <Empty description={t('resourceHubNoMissingResources')} /> }}
                                        pagination={{
                                            current: missingPage,
                                            pageSize: 20,
                                            total: missingTotal,
                                            onChange: setMissingPage,
                                            showTotal: (total) => t('resourceHubTotalMissingResources', { count: total }),
                                        }}
                                    />
                                </Card>
                            ),
                        },
                    ]}
                />
            </div>
        </div>
    );
}
