'use client';

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    Alert,
    App,
    Button,
    Card,
    Checkbox,
    Col,
    Empty,
    Form,
    Grid,
    Input,
    InputNumber,
    Modal,
    QRCode,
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
    DeleteOutlined,
    LinkOutlined,
    MessageOutlined,
    NotificationOutlined,
    PlusOutlined,
    ReloadOutlined,
    SaveOutlined,
    SendOutlined,
    UserAddOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import LibraryTable from '@/components/admin/LibraryTable';
import useAdminPage from '@/components/admin/useAdminPage';
import CopyableError from '@/components/admin/CopyableError';
import AutomationOverviewPanel from '@/components/admin/AutomationOverviewPanel';
import { apiJson } from '@/lib/api';
import { formatDateTime } from '@/lib/formatters';
import { useAuthStore } from '@/store/authStore';
import {
    SOCIAL_POST_STATUSES, isTiebaShareBlocked, type SocialPublishTarget, type SocialPostLog, type SocialLogFilter,
    type PublishingControls,
} from '@/lib/socialPublishing';
import { useQueueOperation } from '@/components/admin/PublishingQueue';
import { SocialTargetMobileCards, SocialLogMobileCards, SocialPostRetryButton, SocialPostStatusTag } from '@/components/admin/SocialPublishingMobile';
import socialMobileStyles from '@/components/admin/SocialPublishingMobile.module.css';

const { Title, Text } = Typography;

function logUrl(path: string, page: number, filters: Record<string, string | undefined>) {
    const query = new URLSearchParams({ page: String(page), size: '20' });
    for (const [key, value] of Object.entries(filters)) {
        if (value?.trim()) query.set(key, value.trim());
    }
    return path + '?' + query.toString();
}

interface AutomationConfig {
    botMinKeywordLength: number;
    botRateLimitPerMinute: number;
    botMaxResults: number;
    botBlockedKeywords: string;
    botTransferCleanupEnabled: boolean;
    botTransferCleanupDelayMinutes: number;
    botGyingPushEnabled: boolean;
    botDailyRecommendationEnabled: boolean;
    botDailyRecommendationTime: string;
    botDailyRecommendationCount: number;
    botDailyRecommendationGroupIds: string;
    botDailyRecommendationTemplate: string;
    channelAutoPostEnabled: boolean;
    channelIntervalMinutes: number;
    channelMaxPostsPerRun: number;
    channelDailyTime: string;
    channelPostTotal: number;
    channelPostIntervalSeconds: number;
    channelPostTemplate: string;
    channelCandidateLimit: number;
    channelGuildId: string;
    channelMovieId: string;
    channelTvId: string;
}

interface AutomationOverview {
    config: AutomationConfig;
    botStatusCounts: Record<string, number>;
    botRecentStatusCounts: Record<string, number>;
    botSummary: {
        total: number;
        last24Hours: number;
        succeeded: number;
        successRate: number;
        noResult: number;
        ambiguous: number;
        blocked: number;
        failed: number;
    };
    channelStatusCounts: Record<string, number>;
    channelRecentStatusCounts: Record<string, number>;
}

interface BotSearchLog {
    id: number;
    userKey?: string;
    keyword?: string;
    status: string;
    movieId?: string;
    resourceCount?: number;
    replyPreview?: string;
    failureReason?: string;
    createdAt?: string;
}

interface ChannelPostLog {
    id: number;
    resourceLinkId?: number;
    movieId?: string;
    title?: string;
    linkUrl?: string;
    channelType?: string;
    channelId?: string;
    status: string;
    errorMessage?: string;
    postedAt?: string;
    createdAt?: string;
}


interface OwnedWeiboCandidate {
    resource_link_id: number;
    movie_id?: string;
    title?: string;
    release_year?: string | number;
    provider?: string;
    source?: string;
    share_host?: string;
}

interface OwnedWeiboPreview {
    available: number;
    candidate: OwnedWeiboCandidate | null;
    queued: number;
    unknown: number;
}

interface SocialPublishingActionResult {
    targetId?: number;
    status: string;
    logId?: number;
    message?: string;
}

interface SocialPublishingBatchResult {
    posted: number;
    pending: number;
    processing: number;
    failed: number;
    unknown: number;
    skipped: number;
    items: SocialPublishingActionResult[];
}

interface SocialPublishingOverview {
    targets: SocialPublishTarget[];
    posted: number;
    failed: number;
    pending: number;
    postedLast24Hours: number;
    processing?: number;
    unknown?: number;
    legacyQqPaused?: boolean;
    publisher?: {
        tieba?: { enabled?: boolean; ready?: boolean; forum?: string; status?: string; loginStatus?: string;
            forums?: { forum: string; ready: boolean; status: string }[] };
        ok?: boolean;
        qq?: {
            configured?: boolean;
            ready?: boolean;
            accounts?: QqPublishingAccount[];
            error?: string;
        };
        weibo?: {
            ready?: boolean;
            configured?: boolean;
            authenticated?: boolean;
            mode?: string;
            error?: string;
            loginStatus?: string;
        };
        error?: string;
    };
}

interface QqPublishingAccount {
    accountKey: string;
    status: 'AUTHORIZED' | 'UNAUTHORIZED' | 'WAITING' | 'FAILED' | 'EXPIRED';
    ready?: boolean;
    error?: string;
    targetCount?: number;
}

interface QqLoginAttempt extends QqPublishingAccount {
    verificationUri?: string;
    expiresInSeconds?: number;
    expiresAt?: string;
}

interface TiebaLoginAttempt {
    status: 'IDLE' | 'STARTING' | 'WAITING' | 'AUTHORIZED' | 'FAILED' | 'EXPIRED' | 'BUSY' | 'VERIFICATION_REQUIRED' | 'UNCONFIRMED' | 'NOT_LOGGED_IN';
    verificationImage?: string | null;
    expiresAt?: string | null;
    updatedAt?: string | null;
}

interface WeiboLoginAttempt {
    status: 'IDLE' | 'WAITING' | 'AUTHORIZED' | 'FAILED' | 'EXPIRED';
    verificationImage?: string | null;
    expiresAt?: string | null;
    error?: string | null;
    updatedAt?: string | null;
}

interface QqAccountFormValues {
    accountKey: string;
}


interface SocialTargetFormValues {
    platform: 'QQ_CHANNEL' | 'WEIBO' | 'TIEBA';
    accountKey: string;
    name: string;
    targetRef?: string;
    channelRef?: string;
    enabled: boolean;
    autoPostEnabled: boolean;
    scheduleTime: string;
    postsPerRun: number;
    postIntervalSeconds: number;
    template?: string;
}

const BOT_STATUSES = ['SUCCEEDED', 'NO_RESOURCE', 'NO_METADATA', 'TRAILER', 'AMBIGUOUS', 'BLOCKED', 'RATE_LIMITED', 'REJECTED', 'FAILED'];
const CHANNEL_STATUSES = ['POSTED', 'FAILED', 'SKIPPED'];

function formatDate(value?: string) {
    return formatDateTime(value);
}

export default function QqAutomationAdminPage() {
    const { token } = useAuthStore();
    const { message, modal } = App.useApp();
    const { t } = useTranslation();
    // Language changes should translate feedback without refetching data over edits.
    const tRef = useRef(t);
    useEffect(() => { tRef.current = t; }, [t]);
    const screens = Grid.useBreakpoint();
    const socialMobile = screens.md === false;
    const [form] = Form.useForm<AutomationConfig>();
    const [socialTargetForm] = Form.useForm<SocialTargetFormValues>();
    const [qqAccountForm] = Form.useForm<QqAccountFormValues>();
    const socialTargetPlatform = Form.useWatch('platform', socialTargetForm);
    const socialTargetForum = Form.useWatch('targetRef', socialTargetForm);
    const [overview, setOverview] = useState<AutomationOverview | null>(null);
    const [loading, setLoading] = useState(false);
    const [saving, setSaving] = useState(false);
    const configEdited = useRef(false);
    const [botPage, setBotPage] = useState(1);
    const [botStatus, setBotStatus] = useState<string | undefined>();
    const [botKeyword, setBotKeyword] = useState('');
    const [postPage, setPostPage] = useState(1);
    const [postStatus, setPostStatus] = useState<string | undefined>();
    const [postChannelType, setPostChannelType] = useState<string | undefined>();
    const [postKeyword, setPostKeyword] = useState('');
    const [socialOverview, setSocialOverview] = useState<SocialPublishingOverview | null>(null);
    const [socialLoading, setSocialLoading] = useState(false);
    const [lastPublishResult, setLastPublishResult] = useState<{ type: 'info' | 'warning' | 'success' | 'error'; text: string }>();
    const [socialBusyId, setSocialBusyId] = useState<number | 'all'>();
    const [activeTab, setActiveTab] = useState(() => {
        const key = new URLSearchParams(window.location.search).get('tab');
        return key && ['settings', 'bot', 'channel', 'social'].includes(key) ? key : 'center';
    });
    const [revision, setRevision] = useState(0);
    const [visitedTabs, setVisitedTabs] = useState<Record<string, boolean>>({ center: true, [activeTab]: true });
    const legacyVisited = Object.keys(visitedTabs).some(key => key !== 'center');
    const [socialLogPage, setSocialLogPage] = useState(1);
    const [socialFilter, setSocialFilter] = useState<SocialLogFilter>({});
    const tiebaInFlight = useRef(false);
    const [tiebaBusy, setTiebaBusy] = useState(false);
    const socialHistoryRef = useRef<HTMLDivElement>(null);
    const focusHistory = useRef(false);
    const [socialRetryId, setSocialRetryId] = useState<number>();
    const [socialCreateOpen, setSocialCreateOpen] = useState(false);
    const [socialCreating, setSocialCreating] = useState(false);
    const [qqAccountOpen, setQqAccountOpen] = useState(false);
    const [qqAccountBusy, setQqAccountBusy] = useState(false);
    const [qqAccountRemoving, setQqAccountRemoving] = useState<string>();
    const [qqLoginAttempt, setQqLoginAttempt] = useState<QqLoginAttempt | null>(null);
    const [weiboLoginOpen, setWeiboLoginOpen] = useState(false);
    const [weiboLoginBusy, setWeiboLoginBusy] = useState(false);
    const [weiboLoginAttempt, setWeiboLoginAttempt] = useState<WeiboLoginAttempt | null>(null);
    const [tiebaLoginOpen, setTiebaLoginOpen] = useState(false);
    const [tiebaLoginBusy, setTiebaLoginBusy] = useState(false);
    const [tiebaLoginAttempt, setTiebaLoginAttempt] = useState<TiebaLoginAttempt | null>(null);
    const [weiboFromEmptyQueue, setWeiboFromEmptyQueue] = useState(false);
    const [weiboPreviewOpen, setWeiboPreviewOpen] = useState(false);
    const [weiboPreviewBusy, setWeiboPreviewBusy] = useState(false);
    const [weiboPreviewTarget, setWeiboPreviewTarget] = useState<SocialPublishTarget | null>(null);
    const [weiboPreview, setWeiboPreview] = useState<OwnedWeiboPreview | null>(null);
    const [weiboPublishBusy, setWeiboPublishBusy] = useState(false);

    const authHeaders = useMemo(() => ({
        Authorization: `Bearer ${token}`,
    }), [token]);

    const qqAccounts = useMemo(() => {
        const accounts = new Map<string, QqPublishingAccount>();
        const targetCounts = new Map<string, number>();
        const activeTargetAccounts = new Set<string>();
        for (const account of socialOverview?.publisher?.qq?.accounts || []) {
            accounts.set(account.accountKey, { ...account });
        }
        for (const target of socialOverview?.targets || []) {
            if (target.platform !== 'QQ_CHANNEL' || !target.accountKey) continue;
            targetCounts.set(target.accountKey, (targetCounts.get(target.accountKey) || 0) + 1);
            if (target.enabled || target.autoPostEnabled) activeTargetAccounts.add(target.accountKey);
        }
        for (const [accountKey, targetCount] of targetCounts) {
            const account = accounts.get(accountKey);
            if (account) {
                account.targetCount = targetCount;
                continue;
            }
            if (!activeTargetAccounts.has(accountKey)) continue;
            accounts.set(accountKey, {
                accountKey,
                status: 'UNAUTHORIZED' as const,
                ready: false,
                targetCount,
            });
        }
        return Array.from(accounts.values()).sort((left, right) => left.accountKey.localeCompare(right.accountKey));
    }, [socialOverview]);

    const qqAccountOptions = qqAccounts
        .filter(account => account.ready || account.status === 'AUTHORIZED')
        .map(account => ({ value: account.accountKey, label: account.accountKey }));

    const requestJson = useCallback(async <T,>(path: string, options: RequestInit = {}): Promise<T> => {
        return apiJson<T>(path, {
            ...options,
            headers: {
                ...authHeaders,
                ...(options.headers as Record<string, string> | undefined),
            },
        }, tRef.current('operationFailed'));
    }, [authHeaders]);

    // Language initialization must not cancel a pending read or start a second overview query.
    const readCenter = useCallback(<T,>(path: string, options: RequestInit = {}) =>
        apiJson<T>(path, { ...options, headers: { ...authHeaders, ...(options.headers as Record<string, string>) } }), [authHeaders]);

    const statusTag = (value?: string) => {
        const status = value || 'UNKNOWN';
        const colorMap: Record<string, string> = {
            SUCCEEDED: 'green',
            POSTED: 'green',
            NO_RESOURCE: 'orange',
            NO_METADATA: 'orange',
            TRAILER: 'blue',
            BLOCKED: 'red',
            RATE_LIMITED: 'purple',
            REJECTED: 'default',
            FAILED: 'red',
            SKIPPED: 'default',
            PENDING: 'gold',
        };
        return <Tag color={colorMap[status] || 'default'}>{t(`qqAutomationStatus.${status}`, { defaultValue: status })}</Tag>;
    };

    const fetchOverview = useCallback(async (discardEdits = false) => {
        if (!token) {
            setLoading(false);
            return;
        }
        setLoading(true);
        try {
            const data = await requestJson<AutomationOverview>('/api/admin/qq-automation/overview');
            setOverview(data);
            if (!configEdited.current || discardEdits) {
                form.setFieldsValue(data.config);
                configEdited.current = false;
            }
        } catch (error) {
            message.error(error instanceof Error ? error.message : tRef.current('qqAutomationLoadFailed'));
        } finally {
            setLoading(false);
        }
    }, [form, message, requestJson, token]);

    const botLogs = useAdminPage<BotSearchLog>(
        logUrl('/api/admin/qq-automation/bot-searches', botPage, { status: botStatus, keyword: botKeyword }),
        activeTab === 'bot' ? token : null,
    );
    const postLogs = useAdminPage<ChannelPostLog>(
        logUrl('/api/admin/qq-automation/channel-posts', postPage, {
            status: postStatus, channelType: postChannelType, keyword: postKeyword,
        }),
        activeTab === 'channel' ? token : null,
    );
    const socialLogs = useAdminPage<SocialPostLog>(
        logUrl('/api/admin/social-publishing/logs', socialLogPage, {
            status: socialFilter.status, platform: socialFilter.platform, targetId: socialFilter.targetId?.toString(),
            logId: socialFilter.logId?.toString(), queue: socialFilter.queue ? 'true' : undefined,
        }),
        activeTab === 'social' ? token : null,
    );

    const fetchSocialOverview = useCallback(async () => {
        if (!token) return;
        setSocialLoading(true);
        try {
            setSocialOverview(await requestJson<SocialPublishingOverview>('/api/admin/social-publishing/overview'));
        } catch (error) {
            message.error(error instanceof Error ? error.message : tRef.current('socialPublishingLoadFailed'));
        } finally {
            setSocialLoading(false);
        }
    }, [message, requestJson, token]);

    const refreshSocial = () => {
        socialLogs.refresh();
        return fetchSocialOverview();
    };

    useEffect(() => {
        if (legacyVisited) fetchOverview();
    }, [fetchOverview, legacyVisited]);

    useEffect(() => {
        if (!visitedTabs.social) return;
        fetchSocialOverview();
    }, [fetchSocialOverview, visitedTabs.social]);

    const openTab = (key: string) => {
        const url = new URL(window.location.href);
        if (key === 'center') url.searchParams.delete('tab');
        else url.searchParams.set('tab', key);
        window.history.replaceState(null, '', url);
        setActiveTab(key);
        setVisitedTabs(prev => prev[key] ? prev : { ...prev, [key]: true });
    };

    const filterLogs = (filters: SocialLogFilter) => {
        setSocialLogPage(1);
        setSocialFilter(filters);
    };
    const operateQueue = useQueueOperation(requestJson);
    const runTieba = async (operation: () => Promise<void>) => {
        if (tiebaInFlight.current) return;
        tiebaInFlight.current = true;
        setTiebaBusy(true);
        try {
            await operation();
        } finally {
            tiebaInFlight.current = false;
            setTiebaBusy(false);
        }
    };
    const publishing: PublishingControls = {
        busy: tiebaBusy,
        runTieba,
        review: operation => runTieba(async () => {
            await operateQueue(operation);
            setRevision(value => value + 1);
            if (activeTab === 'social') await refreshSocial();
        }),
        showLogs: filters => {
            focusHistory.current = true;
            filterLogs(filters);
            openTab('social');
        },
    };
    useEffect(() => {
        if (activeTab !== 'social' || !focusHistory.current || socialLogs.loading || socialLoading || loading) return;
        const frame = requestAnimationFrame(() => {
            const history = socialHistoryRef.current;
            if (!history) return;
            focusHistory.current = false;
            history.focus({ preventScroll: true });
            history.scrollIntoView({ block: 'start' });
        });
        return () => cancelAnimationFrame(frame);
    }, [activeTab, socialLogs.loading, socialLoading, loading]);

    const refreshAll = () => {
        if (activeTab === 'center') {
            setRevision(value => value + 1);
            return;
        }
        const discardEdits = activeTab === 'settings' && configEdited.current;
        if (discardEdits && !window.confirm(t('filmTools.confirmRefresh'))) return;
        void fetchOverview(discardEdits);
        if (activeTab === 'bot') botLogs.refresh();
        if (activeTab === 'channel') postLogs.refresh();
        if (activeTab === 'social') void refreshSocial();
    };

    const saveConfig = (values: AutomationConfig) => {
        if (!overview || loading || saving) return;
        const saved = overview.config;
        if (values.botGyingPushEnabled && (!saved?.botGyingPushEnabled
                || saved.botDailyRecommendationGroupIds !== values.botDailyRecommendationGroupIds)) {
            modal.confirm({
                title: t('gyingPush.confirm'),
                content: <>
                    <p className="mb-2 break-all">{t('qqAutomationGroupDailyGroups')}　{values.botDailyRecommendationGroupIds}</p>
                    <p>{t('gyingPush.confirmNote')}</p>
                </>,
                okText: t('save'),
                cancelText: t('cancel'),
                onOk: () => persistConfig(values),
            });
            return;
        }
        return persistConfig(values);
    };

    const persistConfig = async (values: AutomationConfig) => {
        setSaving(true);
        try {
            const data = await requestJson<AutomationConfig>('/api/admin/qq-automation/config', {
                method: 'PUT',
                body: JSON.stringify(values),
            });
            form.setFieldsValue(data);
            configEdited.current = false;
            message.success(t('qqAutomationConfigSaved'));
            await fetchOverview();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setSaving(false);
        }
    };

    const botColumns: ColumnsType<BotSearchLog> = [
        { title: 'ID', dataIndex: 'id', width: 80 },
        { title: t('qqAutomationKeyword'), dataIndex: 'keyword', width: 180, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('qqAutomationUserKey'), dataIndex: 'userKey', width: 150, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('status'), dataIndex: 'status', width: 130, render: statusTag },
        { title: t('movieId'), dataIndex: 'movieId', width: 150, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('qqAutomationResourceCount'), dataIndex: 'resourceCount', width: 110, render: (value?: number) => value ?? 0 },
        { title: t('createdAt'), dataIndex: 'createdAt', width: 180, render: formatDate },
        { title: t('qqAutomationReason'), dataIndex: 'failureReason', width: 220, render: (value?: string) => value ? <CopyableError text={value} /> : '-' },
        { title: t('qqAutomationReplyPreview'), dataIndex: 'replyPreview', ellipsis: true, render: (value?: string) => value || '-' },
    ];

    const postColumns: ColumnsType<ChannelPostLog> = [
        { title: 'ID', dataIndex: 'id', width: 80 },
        { title: t('resourceId'), dataIndex: 'resourceLinkId', width: 110, render: (value?: number) => value || '-' },
        { title: t('movieTitle'), dataIndex: 'title', width: 220, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('type'), dataIndex: 'channelType', width: 110, render: (value?: string) => value ? <Tag>{value}</Tag> : '-' },
        { title: t('status'), dataIndex: 'status', width: 120, render: statusTag },
        { title: t('qqAutomationChannelId'), dataIndex: 'channelId', width: 140, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('qqAutomationPostedAt'), dataIndex: 'postedAt', width: 180, render: formatDate },
        { title: t('createdAt'), dataIndex: 'createdAt', width: 180, render: formatDate },
        { title: t('qqAutomationPostError'), dataIndex: 'errorMessage', width: 220, render: (value?: string) => value ? <CopyableError text={value} /> : '-' },
        { title: t('resourceLink'), dataIndex: 'linkUrl', ellipsis: true, render: (value?: string) => value || '-' },
    ];

    const updateSocialTargetValue = <K extends keyof SocialPublishTarget>(
        id: number,
        field: K,
        value: SocialPublishTarget[K],
    ) => {
        setSocialOverview(current => current ? {
            ...current,
            targets: current.targets.map(target => target.id === id ? { ...target, [field]: value } : target),
        } : current);
    };

    const [previewBusy, setPreviewBusy] = useState(false);
    const previewGyingPush = async () => {
        setPreviewBusy(true);
        try {
            const preview = await requestJson<{
                enabled: boolean;
                ready: boolean;
                groups: { lastStatus: string; text: string }[];
            }>('/api/admin/qq-automation/gying-push/preview');
            modal.info({
                title: t('gyingPush.preview'),
                width: 500,
                content: <div className="max-h-[60dvh] space-y-3 overflow-y-auto">
                    <Text>{t('gyingPush.saved')}</Text>
                    <Alert type={preview.ready ? 'info' : 'warning'} showIcon
                        title={t(preview.ready ? 'gyingPush.ready' : 'gyingPush.unavailable')} />
                    {preview.groups.map((group, index) => <div key={index}>
                        <Text strong>{t('gyingPush.group', { number: index + 1 })}</Text>
                        <div className="whitespace-pre-wrap [overflow-wrap:anywhere]">{group.text || t('gyingPush.empty')}</div>
                        <Text type={group.lastStatus === 'UNKNOWN' ? 'warning' : 'secondary'}>
                            {t('gyingPush.' + group.lastStatus)}
                        </Text>
                    </div>)}
                </div>,
            });
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setPreviewBusy(false);
        }
    };

    const runDailyRecommendation = async () => {
        try {
            await requestJson('/api/admin/qq-automation/daily-recommendation/run', { method: 'POST' });
            message.success(t('qqAutomationGroupDailyTriggered'));
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        }
    };

    const saveSocialTarget = async (target: SocialPublishTarget) => {
        if (target.platform === 'TIEBA' && target.enabled && !tiebaReady(target)) {
            message.warning(tiebaReason(target));
            return;
        }
        setSocialBusyId(target.id);
        try {
            await requestJson(`/api/admin/social-publishing/targets/${target.id}`, {
                method: 'PUT',
                body: JSON.stringify(target),
            });
            message.success(t('socialPublishingTargetSaved'));
            await fetchSocialOverview();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setSocialBusyId(undefined);
        }
    };

    const reportSocialResult = (type: 'info' | 'warning' | 'success' | 'error', text: string) => {
        setLastPublishResult({ type, text });
        message[type](text);
    };

    const reportSocialOutcome = (outcome: SocialPublishingActionResult) => {
        const { status, logId } = outcome;
        if (status === 'SKIPPED') {
            return reportSocialResult('info', outcome.message === 'No unposted resource candidate'
                ? t('socialPublishingNoCandidate') : t('socialPublishingSkipped'));
        }
        if (isTiebaShareBlocked(status)) return reportSocialResult('warning', t('automation.' + status));
        // A batch transport error can return UNKNOWN without a log ID.
        if (logId == null) return reportSocialResult('warning', t('socialPublishingUnconfirmed'));
        switch (status) {
            case 'POSTED': return reportSocialResult('success', t('socialPublishingPostConfirmed', { logId }));
            case 'PENDING': return reportSocialResult('warning', t('socialPublishingPendingExplain', { logId }));
            case 'PREPARING':
            case 'PUBLISHING': return reportSocialResult('info', t('socialPublishingProcessingExplain', { logId }));
            case 'PREPARE_FAILED': return reportSocialResult('error', t('socialPublishingPrepareFailedExplain', { logId }));
            default: return reportSocialResult('warning', t('socialPublishingUnknownExplain', { logId }));
        }
    };

    const previewOwnedWeibo = async (target: SocialPublishTarget, fromEmptyQueue = false) => {
        if (!target.enabled || weiboPreviewBusy || weiboPublishBusy || (socialBusyId && !fromEmptyQueue)) return;
        setWeiboFromEmptyQueue(fromEmptyQueue);
        setWeiboPreviewTarget(target);
        setWeiboPreview(null);
        setWeiboPreviewOpen(true);
        setWeiboPreviewBusy(true);
        try {
            setWeiboPreview(await requestJson<OwnedWeiboPreview>(
                '/api/admin/social-publishing/targets/' + target.id + '/weibo-owned-preview',
            ));
        } catch (error) {
            setWeiboPreviewOpen(false);
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setWeiboPreviewBusy(false);
        }
    };

    const publishOwnedWeibo = async () => {
        const target = weiboPreviewTarget;
        const resourceId = weiboPreview?.candidate?.resource_link_id;
        if (!target?.enabled || !resourceId || weiboPreview?.queued || weiboPreviewBusy || weiboPublishBusy) return;
        setWeiboPublishBusy(true);
        try {
            const result = await requestJson<SocialPublishingActionResult>(
                '/api/admin/social-publishing/targets/' + target.id + '/weibo-owned/' + resourceId,
                { method: 'POST' },
            );
            reportSocialOutcome(result);
            setWeiboPreviewOpen(false);
        } catch (error) {
            setWeiboPreviewOpen(false);
            reportSocialResult('warning', t('socialPublishingOwnedWeiboRequestUnconfirmed'));
            if (error instanceof Error) message.error(error.message);
        } finally {
            await refreshSocial();
            setWeiboPublishBusy(false);
        }
    };

    const removeSocialTarget = (target: SocialPublishTarget) => {
        modal.confirm({
            title: t('socialPublishingRemoveTargetTitle'),
            content: t('socialPublishingRemoveTargetHelp', { target: target.name }),
            okText: t('delete'),
            okButtonProps: { danger: true },
            cancelText: t('cancel'),
            onOk: async () => {
                setSocialBusyId(target.id);
                try {
                    await requestJson(`/api/admin/social-publishing/targets/${target.id}`, {
                        method: 'DELETE',
                    });
                    message.success(t('socialPublishingTargetRemoved'));
                    await refreshSocial();
                } catch (error) {
                    message.error(error instanceof Error ? error.message : t('operationFailed'));
                    throw error;
                } finally {
                    setSocialBusyId(undefined);
                }
            },
        });
    };

    const openQqAccountLogin = () => {
        qqAccountForm.resetFields();
        setQqLoginAttempt(null);
        setQqAccountOpen(true);
    };

    const startQqAccountLogin = async (values: QqAccountFormValues) => {
        setQqAccountBusy(true);
        try {
            const attempt = await requestJson<QqLoginAttempt>('/api/admin/social-publishing/qq-accounts/login', {
                method: 'POST',
                body: JSON.stringify(values),
            });
            setQqLoginAttempt(attempt);
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setQqAccountBusy(false);
        }
    };

    const startWeiboLogin = async () => {
        setWeiboLoginBusy(true);
        try {
            const attempt = await requestJson<WeiboLoginAttempt>('/api/admin/social-publishing/weibo/login', { method: 'POST', body: JSON.stringify({}) });
            setWeiboLoginAttempt(attempt);
            setWeiboLoginOpen(true);
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setWeiboLoginBusy(false);
        }
    };

    const weiboPolling = weiboLoginOpen && weiboLoginAttempt?.status === 'WAITING';

    const startTiebaLogin = async () => {
        setTiebaLoginBusy(true);
        try {
            const attempt = await requestJson<TiebaLoginAttempt>('/api/admin/social-publishing/tieba/login', {
                method: 'POST', body: JSON.stringify({}),
            });
            setTiebaLoginAttempt(attempt);
            setTiebaLoginOpen(true);
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setTiebaLoginBusy(false);
        }
    };

    const tiebaPolling = tiebaLoginOpen && ['STARTING', 'WAITING'].includes(tiebaLoginAttempt?.status || '');

    useEffect(() => {
        if (!tiebaPolling) return;
        let cancelled = false;
        let inFlight = false;
        const timer = window.setInterval(async () => {
            if (inFlight) return;
            inFlight = true;
            try {
                const status = await requestJson<TiebaLoginAttempt>('/api/admin/social-publishing/tieba/login-status');
                if (cancelled) return;
                setTiebaLoginAttempt(status);
                if (!['STARTING', 'WAITING'].includes(status.status)) {
                    if (status.status === 'AUTHORIZED') message.success(tRef.current('socialPublishingTiebaAuthorized'));
                    await fetchSocialOverview();
                }
            } catch {
                // Retry on the next interval.
            } finally {
                inFlight = false;
            }
        }, 3000);
        return () => { cancelled = true; window.clearInterval(timer); };
    }, [fetchSocialOverview, message, requestJson, tiebaPolling]);

    useEffect(() => {
        if (!weiboPolling) return;
        let cancelled = false;
        const timer = window.setInterval(async () => {
            try {
                const status = await requestJson<WeiboLoginAttempt>('/api/admin/social-publishing/weibo/login-status');
                if (cancelled) return;
                setWeiboLoginAttempt(status);
                if (status.status === 'AUTHORIZED') {
                    message.success(tRef.current('socialPublishingWeiboAuthorized'));
                    await fetchSocialOverview();
                }
            } catch {
                // Retry on the next interval.
            }
        }, 3000);
        return () => { cancelled = true; window.clearInterval(timer); };
    }, [fetchSocialOverview, message, requestJson, weiboPolling]);

    const removeQqAccount = (account: QqPublishingAccount) => {
        modal.confirm({
            title: t('socialPublishingRemoveQqAccountTitle'),
            content: t('socialPublishingRemoveQqAccountHelp', {
                account: account.accountKey,
                count: account.targetCount || 0,
            }),
            okText: t('delete'),
            okButtonProps: { danger: true },
            cancelText: t('cancel'),
            onOk: async () => {
                setQqAccountRemoving(account.accountKey);
                try {
                    await requestJson(`/api/admin/social-publishing/qq-accounts/${encodeURIComponent(account.accountKey)}`, {
                        method: 'DELETE',
                    });
                    message.success(t('socialPublishingQqAccountRemoved'));
                    await fetchSocialOverview();
                } catch (error) {
                    message.error(error instanceof Error ? error.message : t('operationFailed'));
                    throw error;
                } finally {
                    setQqAccountRemoving(undefined);
                }
            },
        });
    };

    const qqPollingAccountKey = qqAccountOpen && qqLoginAttempt?.status === 'WAITING'
        ? qqLoginAttempt.accountKey
        : null;

    useEffect(() => {
        if (!qqPollingAccountKey) return;
        let cancelled = false;
        const timer = window.setInterval(async () => {
            try {
                const status = await requestJson<QqLoginAttempt>(
                    `/api/admin/social-publishing/qq-accounts/${encodeURIComponent(qqPollingAccountKey)}/login-status`,
                );
                if (cancelled) return;
                setQqLoginAttempt(status);
                if (status.status === 'AUTHORIZED') {
                    message.success(tRef.current('socialPublishingQqAuthorized'));
                    await fetchSocialOverview();
                }
            } catch {
                // Keep the QR visible; the next interval can recover from a transient request failure.
            }
        }, 3000);
        return () => {
            cancelled = true;
            window.clearInterval(timer);
        };
    }, [fetchSocialOverview, message, qqPollingAccountKey, requestJson]);

    const openCreateSocialTarget = () => {
        socialTargetForm.resetFields();
        socialTargetForm.setFieldsValue({
            platform: 'QQ_CHANNEL',
            accountKey: qqAccountOptions[0]?.value,
            enabled: true,
            autoPostEnabled: false,
            scheduleTime: '10:00',
            postsPerRun: 1,
            postIntervalSeconds: 60,
            template: t('socialPublishingDefaultQqTemplate'),
        });
        setSocialCreateOpen(true);
    };

    const createSocialTarget = async (values: SocialTargetFormValues) => {
        if (values.platform === 'TIEBA' && values.enabled && !isTiebaForumReady(values.targetRef)) {
            socialTargetForm.setFieldValue('enabled', false);
            message.warning(forumReason(values.targetRef));
            return;
        }
        setSocialCreating(true);
        try {
            await requestJson('/api/admin/social-publishing/targets', {
                method: 'POST',
                body: JSON.stringify(values),
            });
            message.success(t('socialPublishingTargetCreated'));
            setSocialCreateOpen(false);
            await fetchSocialOverview();
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            setSocialCreating(false);
        }
    };

    const tieba = socialOverview?.publisher?.tieba;
    const forumChecks = tieba?.forums ?? (tieba?.forum ? [tieba] : []);
    const isTiebaForumReady = (forum?: string | null) => !!forum && tieba?.enabled !== false
        && forumChecks.some(check => check.forum === forum && check.ready);
    const forumReason = (forum?: string | null) => {
        const check = forumChecks.find(item => item.forum === forum);
        if (forum && !check && forumChecks.length) return t('socialPublishingTiebaNotListed');
        if (check?.status && !check.ready) return t('automation.' + check.status);
        return t('socialPublishingTiebaEnableUnavailable');
    };
    const tiebaReason = (target: SocialPublishTarget) => forumReason(target.targetRef);
    const tiebaReady = (target: SocialPublishTarget) => isTiebaForumReady(target.targetRef);
    const tiebaCreateReady = isTiebaForumReady(socialTargetForum);
    const updateSocialTargetEnabled = (target: SocialPublishTarget, enabled: boolean) => {
        if (enabled && target.platform === 'TIEBA' && !tiebaReady(target)) {
            message.warning(tiebaReason(target));
            return;
        }
        updateSocialTargetValue(target.id, 'enabled', enabled);
    };
    const publishSocialTarget = async (targetId?: number): Promise<void> => {
        if (socialBusyId || weiboPreviewBusy || weiboPublishBusy) return;
        const target = socialOverview?.targets.find(item => item.id === targetId);
        if (targetId && !target?.enabled) return;
        if (target?.platform === 'TIEBA') {
            if (!tiebaReady(target)) return;
            return runTieba(() => submitSocialTarget(target));
        }
        return submitSocialTarget(target);
    };

    const submitSocialTarget = async (target?: SocialPublishTarget) => {
        const targetId = target?.id;
        const confirmedForum = target?.platform === 'TIEBA' ? target.targetRef : undefined;
        setSocialBusyId(targetId || 'all');
        try {
            const path = confirmedForum ? '/api/admin/social-publishing/targets/' + targetId + '/confirm-tieba' : targetId
                ? `/api/admin/social-publishing/targets/${targetId}/publish-next?runNow=true`
                : '/api/admin/social-publishing/publish-next?runNow=true';
            setLastPublishResult(undefined);
            const result = await requestJson<SocialPublishingActionResult | SocialPublishingBatchResult>(path, {
                method: 'POST',
                body: confirmedForum ? JSON.stringify({ confirmedForum }) : targetId ? undefined : JSON.stringify([]),
            });
            if ('items' in result && result.items.length !== 1) {
                if (!result.items.length) return reportSocialResult('info', t('socialPublishingNoEnabledTargets'));
                const { posted, pending, processing, failed, unknown, skipped } = result;
                return reportSocialResult(failed || unknown ? 'warning' : 'info', t('socialPublishingBatchSummary', {
                    posted, pending, processing, failed, unknown, skipped,
                }));
            }
            // Only an explicit empty single-target response may open the read-only preview.
            if (target?.platform === 'WEIBO' && target.enabled && !confirmedForum && !('items' in result)
                && result.targetId === target.id && result.status === 'SKIPPED' && result.logId == null
                && result.message === 'No unposted resource candidate') {
                reportSocialResult('info', t('socialPublishingWeiboEmptyQueue'));
                return await previewOwnedWeibo(target, true);
            }
            const outcome = 'items' in result ? result.items[0] : result;
            reportSocialOutcome(outcome);
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            await refreshSocial();
            setSocialBusyId(undefined);
        }
    };

    const retrySocialLog = async (logId: number) => {
        setSocialRetryId(logId);
        try {
            await requestJson(`/api/admin/social-publishing/logs/${logId}/retry`, {
                method: 'POST',
            });
            message.info(t('socialPublishingResultRecorded'));
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('operationFailed'));
        } finally {
            await refreshSocial();
            setSocialRetryId(undefined);
        }
    };

    const qqAccountColumns: ColumnsType<QqPublishingAccount> = [
        {
            title: t('socialPublishingAccountKey'),
            dataIndex: 'accountKey',
            width: 180,
            render: (value: string) => <Text code>{value}</Text>,
        },
        {
            title: t('status'),
            dataIndex: 'status',
            width: 150,
            render: (value: QqPublishingAccount['status']) => (
                <Tag color={value === 'AUTHORIZED' ? 'green' : value === 'WAITING' ? 'blue' : value === 'FAILED' ? 'red' : 'default'}>
                    {t(`socialPublishingQqStatus.${value}`)}
                </Tag>
            ),
        },
        {
            title: t('socialPublishingTargets'),
            dataIndex: 'targetCount',
            width: 120,
            render: (value?: number) => value || 0,
        },
        {
            title: t('socialPublishingError'),
            dataIndex: 'error',
            ellipsis: true,
            render: (value?: string) => value || '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 100,
            fixed: 'right',
            render: (_, account) => (
                <Tooltip title={t('delete')}>
                    <Button
                        danger
                        type="text"
                        icon={<DeleteOutlined />}
                        aria-label={t('delete')}
                        loading={qqAccountRemoving === account.accountKey}
                        onClick={() => removeQqAccount(account)}
                    />
                </Tooltip>
            ),
        },
    ];

    const socialColumns: ColumnsType<SocialPublishTarget> = [
        {
            title: t('socialPublishingPlatform'),
            dataIndex: 'platform',
            width: 120,
            render: (value: string) => <Tag color={value === 'WEIBO' ? 'red' : 'blue'}>{value === 'WEIBO' ? t('socialPublishingWeibo') : value === 'TIEBA' ? t('automation.TIEBA') : 'QQ'}</Tag>,
        },
        {
            title: t('socialPublishingAccountKey'),
            dataIndex: 'accountKey',
            width: 130,
            render: (value: string) => <Text code>{value}</Text>,
        },
        {
            title: t('socialPublishingTarget'),
            dataIndex: 'name',
            width: 180,
            render: (value: string, target) => (
                <Input value={value} onChange={event => updateSocialTargetValue(target.id, 'name', event.target.value)} />
            ),
        },
        {
            title: t('socialPublishingDestination'),
            dataIndex: 'targetRef',
            width: 150,
            render: (value: string | undefined, target) => target.platform !== 'WEIBO'
                ? <Input value={value} onChange={event => updateSocialTargetValue(target.id, 'targetRef', event.target.value)} />
                : '-',
        },
        {
            title: t('socialPublishingBoardId'),
            dataIndex: 'channelRef',
            width: 150,
            render: (value: string | undefined, target) => target.platform === 'QQ_CHANNEL'
                ? <Input allowClear placeholder={t('socialPublishingDefaultBoard')} value={value} onChange={event => updateSocialTargetValue(target.id, 'channelRef', event.target.value)} />
                : '-',
        },
        {
            title: t('enabled'),
            dataIndex: 'enabled',
            width: 150,
            render: (value: boolean, target) => target.platform === 'TIEBA' ? (
                <Tooltip title={!tiebaReady(target) ? tiebaReason(target) : undefined}>
                    <Space size={6}>
                        <Switch aria-label={t('socialPublishingTiebaToggle')} checked={value}
                            disabled={!value && !tiebaReady(target)}
                            onChange={checked => updateSocialTargetEnabled(target, checked)} />
                        <Text>{t('socialPublishingTiebaToggle')}</Text>
                    </Space>
                </Tooltip>
            ) : <Switch aria-label={t('enabled')} checked={value}
                onChange={checked => updateSocialTargetEnabled(target, checked)} />,
        },
        {
            title: t('socialPublishingAutoPost'),
            dataIndex: 'autoPostEnabled',
            width: 100,
            render: (value: boolean, target) => (
                <Switch aria-label={t('socialPublishingAutoPost')} checked={value} onChange={checked => updateSocialTargetValue(target.id, 'autoPostEnabled', checked)} />
            ),
        },
        {
            title: t('socialPublishingTime'),
            dataIndex: 'scheduleTime',
            width: 110,
            render: (value: string, target) => (
                <Input aria-label={t('socialPublishingTime')} value={value} onChange={event => updateSocialTargetValue(target.id, 'scheduleTime', event.target.value)} />
            ),
        },
        {
            title: t('socialPublishingPosts'),
            dataIndex: 'postsPerRun',
            width: 100,
            render: (value: number, target) => (
                <InputNumber aria-label={t('socialPublishingPosts')} min={1} max={target.platform === 'TIEBA' ? 3 : 20} value={value} onChange={next => updateSocialTargetValue(target.id, 'postsPerRun', next || 1)} />
            ),
        },
        {
            title: t('socialPublishingInterval'),
            dataIndex: 'postIntervalSeconds',
            width: 120,
            render: (value: number, target) => (
                <InputNumber
                    aria-label={t('socialPublishingInterval')}
                    disabled={target.platform === 'TIEBA'} min={0}
                    max={86400}
                    value={value}
                    onChange={next => updateSocialTargetValue(target.id, 'postIntervalSeconds', next || 0)}
                />
            ),
        },
        {
            title: t('socialPublishingTemplate'),
            dataIndex: 'template',
            width: 320,
            render: (value: string | undefined, target) => (
                <Input.TextArea
                    rows={2}
                    value={value}
                    onChange={event => updateSocialTargetValue(target.id, 'template', event.target.value)}
                />
            ),
        },
        {
            title: t('actions'),
            key: 'actions',
            fixed: 'right',
            width: 280,
            render: (_, target) => (
                <Space>
                    <Button
                        aria-label={t('save')}
                        icon={<SaveOutlined />}
                        loading={socialBusyId === target.id}
                        onClick={() => saveSocialTarget(target)}
                    >
                        {t('save')}
                    </Button>
                    <Button
                        type="primary"
                        icon={<SendOutlined />}
                        loading={socialBusyId === target.id}
                        disabled={!target.enabled || (target.platform === 'TIEBA' && (!tiebaReady(target) || tiebaBusy))}
                        style={{ height: 'auto', minHeight: 32, whiteSpace: 'normal', maxWidth: 170 }}
                        onClick={() => publishSocialTarget(target.id)}
                    >
                        {target.platform === 'TIEBA' ? t('socialPublishingTiebaNext', { forum: target.targetRef }) : t('socialPublishingPublish')}
                    </Button>
                    {target.platform === 'WEIBO' && (
                        <Button
                            data-testid={"weibo-owned-preview-" + target.id}
                            disabled={!target.enabled || weiboPublishBusy}
                            loading={weiboPreviewBusy && weiboPreviewTarget?.id === target.id}
                            onClick={() => previewOwnedWeibo(target)}
                        >
                            {t('socialPublishingOwnedWeiboPreview')}
                        </Button>
                    )}
                    <Tooltip title={t('delete')}>
                        <Button
                            danger
                            type="text"
                            icon={<DeleteOutlined />}
                            loading={socialBusyId === target.id}
                            onClick={() => removeSocialTarget(target)}
                        />
                    </Tooltip>
                </Space>
            ),
        },
    ];

    const logTargetOptions = (socialOverview?.targets || [])
        .filter(target => !socialFilter.platform || target.platform === socialFilter.platform)
        .map(target => ({ value: target.id, label: target.name + ' #' + target.id }));
    if (socialFilter.targetId && !logTargetOptions.some(option => option.value === socialFilter.targetId)) {
        logTargetOptions.push({ value: socialFilter.targetId, label: t('automation.target') + ' #' + socialFilter.targetId });
    }

    const socialLogColumns: ColumnsType<SocialPostLog> = [
        { title: 'ID', dataIndex: 'id', width: 80 },
        {
            title: t('socialPublishingPlatform'),
            dataIndex: 'platform',
            width: 110,
            render: (value: string) => (
                <Tag color={value === 'WEIBO' ? 'red' : 'blue'}>
                    {value === 'WEIBO' ? t('socialPublishingWeibo') : value === 'TIEBA' ? t('automation.TIEBA') : 'QQ'}
                </Tag>
            ),
        },
        {
            title: t('socialPublishingTarget'),
            dataIndex: 'targetId',
            width: 180,
            render: (value: number) => socialOverview?.targets.find(target => target.id === value)?.name
                || t('socialPublishingDeletedTarget', { id: value }),
        },
        { title: t('movieTitle'), dataIndex: 'title', width: 220, ellipsis: true, render: (value?: string) => value || '-' },
        { title: t('status'), dataIndex: 'status', width: 180, render: (_, log) => <SocialPostStatusTag log={log} /> },
        { title: t('movieId'), dataIndex: 'movieId', width: 160, ellipsis: true },
        { title: t('resourceId'), dataIndex: 'resourceLinkId', width: 110 },
        {
            title: t('socialPublishingExternalUrl'),
            dataIndex: 'externalUrl',
            width: 180,
            render: (value?: string) => value ? (
                <Typography.Link href={value} target="_blank" rel="noreferrer">
                    <LinkOutlined /> {t('socialPublishingViewPost')}
                </Typography.Link>
            ) : '-',
        },
        { title: t('socialPublishingPostedAt'), dataIndex: 'postedAt', width: 180, render: formatDate },
        { title: t('createdAt'), dataIndex: 'createdAt', width: 180, render: formatDate },
        {
            title: t('socialPublishingError'),
            dataIndex: 'errorMessage',
            width: 260,
            render: (value?: string) => value ? <CopyableError text={value} /> : '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            fixed: 'right',
            width: 200,
            render: (_, log) => (
                <SocialPostRetryButton
                    log={log}
                    targetReady={Boolean(socialOverview?.targets.some(target => target.id === log.targetId
                        && target.platform === log.platform && target.enabled))}
                    publishing={publishing}
                    loading={socialRetryId === log.id}
                    onRetry={retrySocialLog}
                />
            ),
        },
    ];

    const socialTargetActions = (
        <div className={socialMobile ? 'grid grid-cols-1 gap-2' : 'flex items-center gap-2'}>
            <Button icon={<PlusOutlined />} onClick={openCreateSocialTarget} style={socialMobile ? { minHeight: 44 } : undefined}>
                {t('socialPublishingAddTarget')}
            </Button>
            <Button type="primary" icon={<SendOutlined />} loading={socialBusyId === 'all'}
                onClick={() => publishSocialTarget()} style={socialMobile ? { minHeight: 44 } : undefined}>
                {t('socialPublishingPublishAll')}
            </Button>
        </div>
    );

    const botSummary = overview?.botSummary;
    const channelCounts = overview?.channelStatusCounts || {};

    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="mx-auto max-w-[1600px] px-3 sm:px-5 xl:px-7 py-5">
                <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
                    <Title level={1} className="!m-0">{t('qqAutomationTitle')}</Title>
                    <Button icon={<ReloadOutlined />} onClick={refreshAll} disabled={saving} loading={activeTab !== 'center' && loading}>
                        {t('refresh')}
                    </Button>
                </div>

                {activeTab !== 'center' && <Row gutter={[16, 16]} className="mb-6">
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationSearchTotal')} value={botSummary?.total || 0} prefix={<MessageOutlined />} />
                        </Card>
                    </Col>
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationSearch24h')} value={botSummary?.last24Hours || 0} />
                        </Card>
                    </Col>
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationSearchSuccessRate')} value={botSummary?.successRate || 0} suffix="%" precision={1} />
                        </Card>
                    </Col>
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationSearchNoResult')} value={botSummary?.noResult || 0} />
                        </Card>
                    </Col>
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationPostsDone')} value={channelCounts.POSTED || 0} prefix={<NotificationOutlined />} />
                        </Card>
                    </Col>
                    <Col xs={12} md={8} xl={4}>
                        <Card loading={loading}>
                            <Statistic title={t('qqAutomationSearchFailed')} value={(botSummary?.failed || 0) + (botSummary?.ambiguous || 0)} />
                        </Card>
                    </Col>
                </Row>}

                <Tabs className="adminSections"
                    tabBarGutter={24}
                    activeKey={activeTab}
                    onChange={openTab}
                    items={[
                        {
                            key: 'center',
                            label: t('automation.overview'),
                            children: <AutomationOverviewPanel request={readCenter} revision={revision} openTab={openTab} publishing={publishing} />,
                        },
                        {
                            key: 'settings',
                            label: t('qqAutomationSettings'),
                            children: (
                                <Card title={t('qqAutomationSettings')}>
                                    <Form form={form} layout="vertical" onFinish={saveConfig}
                                        disabled={!overview || loading || saving} onValuesChange={() => { configEdited.current = true; }}>
                                        <Row gutter={16}>
                                            <Col xs={24} lg={12}>
                                                <Card size="small" title={t('qqAutomationBotSettings')}>
                                                    <Row gutter={12}>
                                                        <Col xs={24} md={8}>
                                                            <Form.Item name="botMinKeywordLength" label={t('qqAutomationMinKeywordLength')}>
                                                                <InputNumber min={1} max={20} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24} md={8}>
                                                            <Form.Item name="botRateLimitPerMinute" label={t('qqAutomationRateLimit')}>
                                                                <InputNumber min={0} max={100} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24} md={8}>
                                                            <Form.Item name="botMaxResults" label={t('qqAutomationMaxResults')}>
                                                                <InputNumber min={1} max={5} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                    </Row>
                                                    <Form.Item name="botBlockedKeywords" label={t('qqAutomationBlockedKeywords')}>
                                                        <Input.TextArea rows={5} placeholder={t('qqAutomationBlockedKeywordsPlaceholder')} />
                                                    </Form.Item>
                                                    <Row gutter={12}>
                                                        <Col xs={24} md={12}>
                                                            <Form.Item
                                                                name="botTransferCleanupEnabled"
                                                                label={t('qqAutomationTransferCleanupEnabled')}
                                                                valuePropName="checked"
                                                                extra={t('qqAutomationTransferCleanupHelp')}
                                                            >
                                                                <Switch />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24} md={12}>
                                                            <Form.Item
                                                                name="botTransferCleanupDelayMinutes"
                                                                label={t('qqAutomationTransferCleanupDelay')}
                                                                extra={t('qqAutomationTransferCleanupDelayHelp')}
                                                            >
                                                                <InputNumber min={1} max={10080} className="w-full" addonAfter={t('minutes')} />
                                                            </Form.Item>
                                                        </Col>
                                                    </Row>
                                                    <Row gutter={12}>
                                                        <Col xs={24} md={8}>
                                                            <Form.Item name="botDailyRecommendationEnabled" label={t('qqAutomationGroupDailyEnabled')} valuePropName="checked">
                                                                <Switch />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12} md={8}>
                                                            <Form.Item name="botDailyRecommendationTime" label={t('qqAutomationGroupDailyTime')}>
                                                                <Input placeholder="09:00" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12} md={8}>
                                                            <Form.Item name="botDailyRecommendationCount" label={t('qqAutomationGroupDailyCount')}>
                                                                <InputNumber min={1} max={10} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24}>
                                                            <Form.Item name="botDailyRecommendationGroupIds" label={t('qqAutomationGroupDailyGroups')}>
                                                                <Input placeholder="群号，多个用逗号分隔" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24}>
                                                            <Form.Item name="botDailyRecommendationTemplate" label={t('qqAutomationGroupDailyTemplate')}>
                                                                <Input.TextArea rows={8} />
                                                            </Form.Item>
                                                            <Text type="secondary">{t('qqAutomationGroupDailyTemplateHelp')}</Text>
                                                            <div className="mt-4 border-t border-[var(--line)] pt-4">
                                                                <div className="flex flex-wrap items-center justify-between gap-2">
                                                                    <Form.Item name="botGyingPushEnabled" label={t('gyingPush.title')}
                                                                        valuePropName="checked" className="!mb-0">
                                                                        <Switch aria-label={t('gyingPush.title')} />
                                                                    </Form.Item>
                                                                    <Button htmlType="button" loading={previewBusy} onClick={previewGyingPush}>
                                                                        {t('gyingPush.preview')}
                                                                    </Button>
                                                                </div>
                                                                <div className="mt-2"><Text type="secondary">{t('gyingPush.help')}</Text></div>
                                                            </div>
                                                        </Col>
                                                    </Row>
                                                </Card>
                                            </Col>
                                            <Col xs={24} lg={12}>
                                                <Card size="small" title={t('qqAutomationChannelSettings')}>
                                                    <Alert
                                                        className="mb-4"
                                                        type="info"
                                                        showIcon
                                                        message={t('qqAutomationReloginTitle')}
                                                        description={(
                                                            <Space direction="vertical" size={4}>
                                                                <Text>{t('qqAutomationReloginHelp')}</Text>
                                                                <Text code>tencent-channel-cli login --json</Text>
                                                                <Text code>tencent-channel-cli login poll-token --json</Text>
                                                            </Space>
                                                        )}
                                                    />
                                                    <Row gutter={12}>
                                                        <Col xs={24} md={8}>
                                                            <Form.Item name="channelAutoPostEnabled" label={t('qqAutomationAutoPost')} valuePropName="checked">
                                                                <Switch />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12} md={8}>
                                                            <Form.Item name="channelDailyTime" label={t('qqAutomationDailyTime')}>
                                                                <Input placeholder="09:00" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12} md={8}>
                                                            <Form.Item name="channelPostTotal" label={t('qqAutomationPostTotal')}>
                                                                <InputNumber min={1} max={100} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12} md={8}>
                                                            <Form.Item name="channelPostIntervalSeconds" label={t('qqAutomationPostIntervalSeconds')}>
                                                                <InputNumber min={0} max={86400} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12}>
                                                            <Form.Item name="channelCandidateLimit" label={t('qqAutomationCandidateLimit')}>
                                                                <InputNumber min={1} max={100} className="w-full" />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12}>
                                                            <Form.Item name="channelGuildId" label={t('qqAutomationGuildId')}>
                                                                <Input />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12}>
                                                            <Form.Item name="channelMovieId" label={t('qqAutomationMovieChannelId')}>
                                                                <Input />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={12}>
                                                            <Form.Item name="channelTvId" label={t('qqAutomationTvChannelId')}>
                                                                <Input />
                                                            </Form.Item>
                                                        </Col>
                                                        <Col xs={24}>
                                                            <Form.Item name="channelPostTemplate" label={t('qqAutomationPostTemplate')}>
                                                                <Input.TextArea rows={5} />
                                                            </Form.Item>
                                                            <Text type="secondary">{t('qqAutomationPostTemplateHelp')}</Text>
                                                        </Col>
                                                    </Row>
                                                    <Text type="secondary">{t('qqAutomationChannelIdHelp')}</Text>
                                                </Card>
                                            </Col>
                                        </Row>
                                        <Button type="primary" htmlType="submit" icon={<SaveOutlined />} loading={saving} className="mt-4">
                                            {t('save')}
                                        </Button>
                                        <Button className="mt-4 ml-2" icon={<SendOutlined />} onClick={runDailyRecommendation}>
                                            {t('qqAutomationGroupDailyTrigger')}
                                        </Button>
                                    </Form>
                                </Card>
                            ),
                        },
                        {
                            key: 'bot',
                            label: t('qqAutomationBotLogs'),
                            children: (
                                <Card>
                                    <Space className="mb-4" wrap>
                                        <Input.Search
                                            allowClear
                                            placeholder={t('qqAutomationSearchPlaceholder')}
                                            style={{ width: 260 }}
                                            onSearch={(value) => {
                                                setBotKeyword(value);
                                                setBotPage(1);
                                            }}
                                        />
                                        <Select
                                            allowClear
                                            placeholder={t('filterByStatus')}
                                            options={BOT_STATUSES.map((value) => ({ value, label: t(`qqAutomationStatus.${value}`) }))}
                                            value={botStatus}
                                            style={{ width: 180 }}
                                            onChange={(value) => {
                                                setBotStatus(value);
                                                setBotPage(1);
                                            }}
                                        />
                                        <Button icon={<ReloadOutlined />} loading={botLogs.loading} onClick={botLogs.refresh}>{t('refresh')}</Button>
                                    </Space>
                                    <LibraryTable<BotSearchLog>
                                        highlights={['keyword', 'status', 'resourceCount', 'createdAt', 'failureReason']}
                                        rowKey="id"
                                        columns={botColumns}
                                        dataSource={botLogs.records}
                                        loading={botLogs.loading}
                                        error={botLogs.failed ? t('qqAutomationBotLogsLoadFailed') : undefined}
                                        retry={botLogs.refresh}
                                        scroll={{ x: 1400 }}
                                        locale={{ emptyText: <Empty description={t('qqAutomationNoBotLogs')} /> }}
                                        pagination={{
                                            current: botPage,
                                            pageSize: 20,
                                            total: botLogs.total,
                                            showSizeChanger: false,
                                            onChange: setBotPage,
                                            showTotal: (total) => t('totalItems', { count: total }),
                                        }}
                                    />
                                </Card>
                            ),
                        },
                        {
                            key: 'channel',
                            label: t('qqAutomationPostLogs'),
                            children: (
                                <Card>
                                    <Space className="mb-4" wrap>
                                        <Input.Search
                                            allowClear
                                            placeholder={t('qqAutomationPostSearchPlaceholder')}
                                            style={{ width: 260 }}
                                            onSearch={(value) => {
                                                setPostKeyword(value);
                                                setPostPage(1);
                                            }}
                                        />
                                        <Select
                                            allowClear
                                            placeholder={t('filterByStatus')}
                                            options={CHANNEL_STATUSES.map((value) => ({ value, label: t(`qqAutomationStatus.${value}`) }))}
                                            value={postStatus}
                                            style={{ width: 160 }}
                                            onChange={(value) => {
                                                setPostStatus(value);
                                                setPostPage(1);
                                            }}
                                        />
                                        <Select
                                            allowClear
                                            placeholder={t('type')}
                                            options={[{ value: 'movie', label: t('movies') }, { value: 'tv', label: t('tvShows') }]}
                                            value={postChannelType}
                                            style={{ width: 140 }}
                                            onChange={(value) => {
                                                setPostChannelType(value);
                                                setPostPage(1);
                                            }}
                                        />
                                        <Button icon={<ReloadOutlined />} loading={postLogs.loading} onClick={postLogs.refresh}>{t('refresh')}</Button>
                                    </Space>
                                    <LibraryTable<ChannelPostLog>
                                        highlights={['title', 'channelType', 'status', 'createdAt', 'errorMessage']}
                                        rowKey="id"
                                        columns={postColumns}
                                        dataSource={postLogs.records}
                                        loading={postLogs.loading}
                                        error={postLogs.failed ? t('qqAutomationPostLogsLoadFailed') : undefined}
                                        retry={postLogs.refresh}
                                        scroll={{ x: 1500 }}
                                        locale={{ emptyText: <Empty description={t('qqAutomationNoPostLogs')} /> }}
                                        pagination={{
                                            current: postPage,
                                            pageSize: 20,
                                            total: postLogs.total,
                                            showSizeChanger: false,
                                            onChange: setPostPage,
                                            showTotal: (total) => t('totalItems', { count: total }),
                                        }}
                                    />
                                </Card>
                            ),
                        },
                        {
                            key: 'social',
                            label: t('socialPublishingTab'),
                            children: (
                                <Space direction="vertical" size={16} className={`w-full min-w-0 ${socialMobileStyles.layout}`}>
                                    <Row gutter={[16, 16]}>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingPosted')} value={socialOverview?.posted || 0} />
                                            </Card>
                                        </Col>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingPosted24h')} value={socialOverview?.postedLast24Hours || 0} />
                                            </Card>
                                        </Col>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingPending')} value={socialOverview?.pending || 0} />
                                            </Card>
                                        </Col>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingFailed')} value={socialOverview?.failed || 0} />
                                            </Card>
                                        </Col>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingProcessing')} value={socialOverview?.processing || 0} />
                                            </Card>
                                        </Col>
                                        <Col xs={12} md={8} xl={4}>
                                            <Card loading={socialLoading}>
                                                <Statistic title={t('socialPublishingUnknown')} value={socialOverview?.unknown || 0} />
                                            </Card>
                                        </Col>
                                    </Row>
                                    <Alert type="warning" showIcon title={t('socialPublishingRetryPolicy')} />
                                    <Alert
                                        type={socialOverview?.publisher?.qq?.ready && socialOverview?.publisher?.weibo?.ready ? 'success' : 'warning'}
                                        showIcon
                                        message={t('socialPublishingAuthStatus')}
                                        description={t('socialPublishingAuthHelp', {
                                            qq: socialOverview?.publisher?.qq?.ready ? t('socialPublishingReady') : t('socialPublishingNeedsAuth'),
                                            weibo: socialOverview?.publisher?.weibo?.ready
                                                ? t('socialPublishingWebSessionReady')
                                                : t('socialPublishingWebSessionNotReady', {
                                                    reason: socialOverview?.publisher?.weibo?.error || t('socialPublishingNeedsAuth'),
                                                }),
                                        })}
                                    />
                                    {socialOverview && !socialOverview.legacyQqPaused && (
                                        <Alert type="warning" showIcon title={t('socialPublishingLegacyGuard')} />
                                    )}
                                    <Alert type={forumChecks.length > 0 && forumChecks.every(item => item.ready) ? 'success' : 'info'} showIcon
                                        title={<Space wrap>
                                            {t('automation.TIEBA')}
                                            {forumChecks.length ? forumChecks.map(check =>
                                                <Tag key={check.forum} color={check.ready ? 'green' : 'orange'}>
                                                    {check.forum} · {t('automation.' + (check.status || 'NOT_CHECKED'))}
                                                </Tag>) : t('automation.' + (tieba?.status || 'NOT_CHECKED'))}
                                        </Space>}
                                        description={<Space direction="vertical" size={2}>
                                            <Text data-testid="tieba-login-summary">
                                                {t('socialPublishingTiebaLastCheck', { state: t('socialPublishingTiebaLoginState.' + (tieba?.loginStatus || 'IDLE')) })}
                                            </Text>
                                            <Text>{t('socialPublishingTiebaHelp')}</Text>
                                            {!forumChecks.some(item => item.ready || item.status === 'DENIED') && <Text type="secondary">{t('socialPublishingTiebaLoginUnavailable')}</Text>}
                                            <Button size="small" icon={<ReloadOutlined />} loading={tiebaLoginBusy} onClick={startTiebaLogin}>
                                                {t('socialPublishingTiebaLogin')}
                                            </Button>
                                        </Space>} />
                                    <Card
                                        title={t('socialPublishingWeiboLoginTitle')}
                                        extra={<Button type="primary" icon={<ReloadOutlined />} loading={weiboLoginBusy} onClick={startWeiboLogin}>{t('socialPublishingWeiboRefreshCookie')}</Button>}
                                    >
                                        <Text type="secondary">{t('socialPublishingWeiboLoginHelp')}</Text>
                                    </Card>
                                    <Card
                                        title={t('socialPublishingQqAccounts')}
                                        extra={(
                                            <Button type="primary" icon={<UserAddOutlined />} onClick={openQqAccountLogin}>
                                                {t('socialPublishingAddQqAccount')}
                                            </Button>
                                        )}
                                    >
                                        <LibraryTable<QqPublishingAccount>
                                            highlights={['accountKey', 'status', 'targetCount', 'error']}
                                            rowKey="accountKey"
                                            columns={qqAccountColumns}
                                            dataSource={qqAccounts}
                                            loading={socialLoading}
                                            pagination={false}
                                            scroll={{ x: 760 }}
                                            locale={{ emptyText: <Empty description={t('socialPublishingNoQqAccounts')} /> }}
                                        />
                                    </Card>
                                    <Card
                                        title={t('socialPublishingTargets')}
                                        extra={socialMobile ? undefined : socialTargetActions}
                                    >
                                        {socialMobile && <div className="mb-4">{socialTargetActions}</div>}
                                        <Alert className="mb-4" type="info" showIcon
                                            message={t('socialPublishingSelectionPolicy')} />
                                        {lastPublishResult && (
                                            <Alert className="mb-4" showIcon type={lastPublishResult.type} data-testid="social-publish-result"
                                                title={t('socialPublishingLastResult')} description={lastPublishResult.text} />
                                        )}
                                        {socialMobile ? (
                                            <SocialTargetMobileCards targets={socialOverview?.targets || []} busyId={socialBusyId} tiebaBusy={tiebaBusy}
                                                loading={socialLoading} onChange={updateSocialTargetValue} onSave={saveSocialTarget}
                                                onPublish={publishSocialTarget} onOwnedPreview={previewOwnedWeibo} tiebaReady={tiebaReady} tiebaReason={tiebaReason} onRemove={removeSocialTarget} />
                                        ) : (
                                            <Table
                                                rowKey="id"
                                                columns={socialColumns}
                                                dataSource={socialOverview?.targets || []}
                                                loading={socialLoading}
                                                pagination={false}
                                                scroll={{ x: 1900 }}
                                            />
                                        )}
                                    </Card>
                                    <Card title={t('socialPublishingHistory')}>
                                        <div ref={socialHistoryRef} tabIndex={-1} role="region" aria-label={t('socialPublishingHistory')}
                                            className="mb-4 grid scroll-mt-36 grid-cols-1 gap-3 md:flex md:flex-wrap md:items-center" data-testid="social-log-filters">
                                            <Select
                                                allowClear
                                                placeholder={t('socialPublishingPlatform')}
                                                aria-label={t('socialPublishingPlatform')}
                                                options={[
                                                    { value: 'QQ_CHANNEL', label: 'QQ' },
                                                    { value: 'WEIBO', label: t('socialPublishingWeibo') },
                                                    { value: 'TIEBA', label: t('automation.TIEBA') },
                                                ]}
                                                value={socialFilter.platform}
                                                style={{ width: socialMobile ? '100%' : 150 }}
                                                onChange={platform => filterLogs({ ...socialFilter, platform, targetId: undefined, logId: undefined })}
                                            />
                                            <Select allowClear placeholder={t('socialPublishingTarget')} aria-label={t('socialPublishingTarget')}
                                                options={logTargetOptions} value={socialFilter.targetId}
                                                style={{ width: socialMobile ? '100%' : 200 }}
                                                onChange={targetId => filterLogs({ ...socialFilter, targetId, logId: undefined })}
                                            />
                                            <Select
                                                allowClear
                                                placeholder={t('filterByStatus')}
                                                aria-label={t('filterByStatus')}
                                                options={SOCIAL_POST_STATUSES.map(value => ({
                                                    value,
                                                    label: t(`socialPublishingStatus.${value}`, { defaultValue: value }),
                                                }))}
                                                value={socialFilter.status}
                                                style={{ width: socialMobile ? '100%' : 180 }}
                                                onChange={status => filterLogs({ ...socialFilter, status, queue: undefined, logId: undefined })}
                                            />
                                            <Checkbox checked={!!socialFilter.queue} onChange={event => filterLogs({
                                                ...socialFilter, queue: event.target.checked, status: undefined, logId: undefined,
                                            })}>{t('automation.queueOnly')}</Checkbox>
                                            {socialFilter.logId && <Tag color="blue" closable data-log-id={socialFilter.logId}
                                                onClose={() => filterLogs({ ...socialFilter, logId: undefined })}>
                                                {t('automation.log')} #{socialFilter.logId}
                                            </Tag>}
                                            {Object.values(socialFilter).some(Boolean) &&
                                                <Button onClick={() => filterLogs({})}>{t('clearFilters')}</Button>}
                                            <Button icon={<ReloadOutlined />} loading={socialLogs.loading} onClick={socialLogs.refresh}>
                                                {t('refresh')}
                                            </Button>
                                        </div>
                                        {socialLogs.failed ? (
                                            <Alert type="error" showIcon title={t('socialPublishingLogsLoadFailed')}
                                                action={<Button onClick={socialLogs.refresh}>{t('retry')}</Button>} />
                                        ) : socialMobile ? (
                                            <SocialLogMobileCards logs={socialLogs.records} targets={socialOverview?.targets || []}
                                                loading={socialLogs.loading} retryId={socialRetryId} page={socialLogPage} total={socialLogs.total}
                                                publishing={publishing} onRetry={retrySocialLog} onPage={setSocialLogPage} formatDate={formatDate} />
                                        ) : (
                                            <Table
                                                rowKey="id"
                                                columns={socialLogColumns}
                                                dataSource={socialLogs.records}
                                                loading={socialLogs.loading}
                                                scroll={{ x: 1900 }}
                                                locale={{ emptyText: <Empty description={t('socialPublishingNoLogs')} /> }}
                                                pagination={{
                                                    current: socialLogPage,
                                                    pageSize: 20,
                                                    total: socialLogs.total,
                                                    showSizeChanger: false,
                                                    onChange: setSocialLogPage,
                                                    showTotal: total => t('totalItems', { count: total }),
                                                }}
                                            />
                                        )}
                                    </Card>
                                </Space>
                            ),
                        },
                    ]}
                />
                <Modal
                    title={t('socialPublishingOwnedWeiboPreviewTitle')}
                    open={weiboPreviewOpen}
                    confirmLoading={weiboPublishBusy}
                    okText={t('socialPublishingOwnedWeiboPublish')}
                    cancelText={t('cancel')}
                    okButtonProps={{ disabled: weiboPreviewBusy || !weiboPreview?.candidate?.resource_link_id || !!weiboPreview?.queued || !weiboPreviewTarget?.enabled }}
                    closable={!weiboPublishBusy}
                    keyboard={!weiboPublishBusy}
                    maskClosable={!weiboPublishBusy}
                    cancelButtonProps={{ disabled: weiboPublishBusy }}
                    onOk={publishOwnedWeibo}
                    onCancel={() => setWeiboPreviewOpen(false)}
                    destroyOnHidden
                >
                    {weiboPreviewBusy ? <Text>{t('loading')}</Text> : weiboPreview ? (
                        <Space direction="vertical" size={8}>
                            <Text strong>{weiboPreviewTarget?.name}</Text>
                            {weiboFromEmptyQueue && <Alert type="info" showIcon message={t('socialPublishingWeiboEmptyQueue')} />}
                            <Text>{t('socialPublishingOwnedWeiboAvailable', { count: weiboPreview.available })}</Text>
                            {!!weiboPreview.queued && <Alert type="warning" showIcon message={t('socialPublishingOwnedWeiboQueue', { count: weiboPreview.queued })} />}
                            {!!weiboPreview.unknown && <Alert type="info" showIcon message={t('socialPublishingOwnedWeiboUnknown', { count: weiboPreview.unknown })} />}
                            {weiboPreview.candidate ? (
                                <>
                                    <Text strong>{weiboPreview.candidate.title || '-'}</Text>
                                    <Text type="secondary">{[weiboPreview.candidate.release_year, weiboPreview.candidate.provider,
                                        weiboPreview.candidate.source === 'ADMIN_MANUAL' ? t('resourceManualSource') : weiboPreview.candidate.source,
                                        weiboPreview.candidate.share_host, '#' + weiboPreview.candidate.resource_link_id].filter(Boolean).join(' · ')}</Text>
                                    <Text type="secondary">{t('socialPublishingOwnedWeiboConfirmHelp')}</Text>
                                </>
                            ) : <Empty description={t('socialPublishingNoCandidate')} />}
                        </Space>
                    ) : null}
                </Modal>
                <Modal
                    title={t('socialPublishingWeiboLoginTitle')}
                    open={weiboLoginOpen}
                    footer={null}
                    onCancel={() => setWeiboLoginOpen(false)}
                    destroyOnHidden
                >
                    <Space direction="vertical" size={16} align="center" className="w-full">
                        <Tag color={weiboLoginAttempt?.status === 'AUTHORIZED' ? 'green' : weiboLoginAttempt?.status === 'WAITING' ? 'blue' : 'red'}>
                            {weiboLoginAttempt?.status || 'IDLE'}
                        </Tag>
                        {weiboLoginAttempt?.verificationImage && weiboLoginAttempt.status === 'WAITING' && (
                            <img src={weiboLoginAttempt.verificationImage} alt={t('socialPublishingWeiboQrAlt')} style={{ width: 420, maxWidth: '100%' }} />
                        )}
                        {weiboLoginAttempt?.status === 'WAITING' && <Text type="secondary">{t('socialPublishingWeiboScanHelp')}</Text>}
                        {weiboLoginAttempt?.error && <Alert type="error" showIcon message={weiboLoginAttempt.error} />}
                    </Space>
                </Modal>
                <Modal
                    title={t('socialPublishingTiebaLoginTitle')}
                    open={tiebaLoginOpen}
                    footer={null}
                    onCancel={() => setTiebaLoginOpen(false)}
                    destroyOnHidden
                >
                    <Space direction="vertical" size={16} align="center" className="w-full">
                        <Tag color={tiebaLoginAttempt?.status === 'AUTHORIZED' ? 'green' : tiebaLoginAttempt?.status === 'WAITING' ? 'blue' : 'red'}>
                            {t('socialPublishingTiebaLoginState.' + (tiebaLoginAttempt?.status || 'IDLE'))}
                        </Tag>
                        {tiebaLoginAttempt?.verificationImage && tiebaLoginAttempt.status === 'WAITING' && (
                            <img src={tiebaLoginAttempt.verificationImage} alt={t('socialPublishingTiebaQrAlt')} style={{ width: 420, maxWidth: '100%' }} />
                        )}
                        {tiebaLoginAttempt?.status === 'WAITING' && <Text type="secondary">{t('socialPublishingTiebaScanHelp')}</Text>}
                        {tiebaLoginAttempt?.status === 'AUTHORIZED' && <Text type="secondary">{t('socialPublishingTiebaLoginKeepDisabled')}</Text>}
                        {tiebaLoginAttempt?.status === 'VERIFICATION_REQUIRED' && <Alert type="warning" showIcon message={t('socialPublishingTiebaVerificationHelp')} />}
                        {tiebaLoginAttempt?.status === 'UNCONFIRMED' && <Text>{t('socialPublishingTiebaUnconfirmedHelp')}</Text>}
                        {tiebaLoginAttempt && ['FAILED', 'EXPIRED', 'BUSY', 'VERIFICATION_REQUIRED', 'NOT_LOGGED_IN', 'UNCONFIRMED'].includes(tiebaLoginAttempt.status) &&
                            <Button loading={tiebaLoginBusy} onClick={startTiebaLogin}>{t('socialPublishingTiebaLogin')}</Button>}
                    </Space>
                </Modal>
                <Modal
                    title={t('socialPublishingAddQqAccount')}
                    open={qqAccountOpen}
                    confirmLoading={qqAccountBusy}
                    okText={qqLoginAttempt ? t('close') : t('socialPublishingGenerateQr')}
                    cancelText={t('cancel')}
                    onOk={() => {
                        if (qqLoginAttempt) setQqAccountOpen(false);
                        else qqAccountForm.submit();
                    }}
                    onCancel={() => setQqAccountOpen(false)}
                    destroyOnHidden
                >
                    {!qqLoginAttempt ? (
                        <Form form={qqAccountForm} layout="vertical" onFinish={startQqAccountLogin}>
                            <Form.Item
                                name="accountKey"
                                label={t('socialPublishingAccountKey')}
                                extra={t('socialPublishingQqAccountKeyHelp')}
                                rules={[
                                    { required: true, whitespace: true },
                                    { pattern: /^[A-Za-z0-9][A-Za-z0-9_-]{1,31}$/, message: t('socialPublishingQqAccountKeyInvalid') },
                                ]}
                            >
                                <Input placeholder="qq-main" autoComplete="off" />
                            </Form.Item>
                        </Form>
                    ) : (
                        <Space direction="vertical" size={16} align="center" className="w-full">
                            <Tag color={qqLoginAttempt.status === 'AUTHORIZED' ? 'green' : qqLoginAttempt.status === 'WAITING' ? 'blue' : 'red'}>
                                {t(`socialPublishingQqStatus.${qqLoginAttempt.status}`)}
                            </Tag>
                            {qqLoginAttempt.verificationUri && qqLoginAttempt.status === 'WAITING' && (
                                <QRCode value={qqLoginAttempt.verificationUri} size={220} />
                            )}
                            <Text strong>{qqLoginAttempt.accountKey}</Text>
                            {qqLoginAttempt.status === 'WAITING' && (
                                <Text type="secondary">
                                    {t('socialPublishingQqQrExpires', { time: formatDate(qqLoginAttempt.expiresAt) })}
                                </Text>
                            )}
                            {qqLoginAttempt.verificationUri && qqLoginAttempt.status === 'WAITING' && (
                                <Typography.Link href={qqLoginAttempt.verificationUri} target="_blank" rel="noreferrer">
                                    {t('socialPublishingOpenAuthorizationLink')}
                                </Typography.Link>
                            )}
                            {qqLoginAttempt.error && <Alert type="error" showIcon message={qqLoginAttempt.error} />}
                        </Space>
                    )}
                </Modal>
                <Modal
                    title={t('socialPublishingAddTarget')}
                    open={socialCreateOpen}
                    confirmLoading={socialCreating}
                    okText={t('save')}
                    cancelText={t('cancel')}
                    onOk={() => socialTargetForm.submit()}
                    onCancel={() => setSocialCreateOpen(false)}
                    destroyOnHidden
                >
                    <Alert
                        className="mb-4"
                        type="info"
                        showIcon
                        message={t('socialPublishingAccountScope')}
                    />
                    <Form
                        form={socialTargetForm}
                        layout="vertical"
                        onFinish={createSocialTarget}
                    >
                        <Row gutter={12}>
                            <Col span={12}>
                                <Form.Item
                                    name="platform"
                                    label={t('socialPublishingPlatform')}
                                    rules={[{ required: true }]}
                                >
                                    <Select
                                        data-testid="social-create-platform"
                                        options={[
                                            { value: 'QQ_CHANNEL', label: 'QQ' },
                                            { value: 'WEIBO', label: t('socialPublishingWeibo') },
                                            { value: 'TIEBA', label: t('automation.TIEBA') },
                                        ]}
                                        onChange={(platform: 'QQ_CHANNEL' | 'WEIBO' | 'TIEBA') => {
                                            socialTargetForm.setFieldsValue({
                                                accountKey: platform === 'QQ_CHANNEL' ? qqAccountOptions[0]?.value : 'default',
                                                targetRef: platform === 'WEIBO' ? 'default' : platform === 'TIEBA' ? tieba?.forum : undefined,
                                                enabled: platform !== 'TIEBA', autoPostEnabled: false, postsPerRun: platform === 'TIEBA' ? 3 : 1,
                                                postIntervalSeconds: platform === 'TIEBA' ? 3600 : 60,
                                                channelRef: undefined,
                                                template: platform === 'QQ_CHANNEL'
                                                    ? t('socialPublishingDefaultQqTemplate')
                                                    : t('socialPublishingDefaultWeiboTemplate'),
                                            });
                                        }}
                                    />
                                </Form.Item>
                            </Col>
                            <Col span={12}>
                                <Form.Item
                                    name="accountKey"
                                    label={t('socialPublishingAccountKey')}
                                    rules={[{ required: true }]}
                                >
                                    <Select
                                        options={socialTargetPlatform !== 'QQ_CHANNEL'
                                            ? [{ value: 'default', label: 'default' }]
                                            : qqAccountOptions}
                                        notFoundContent={t('socialPublishingNoAuthorizedQqAccounts')}
                                    />
                                </Form.Item>
                            </Col>
                        </Row>
                        <Form.Item
                            name="name"
                            label={t('socialPublishingTarget')}
                            rules={[{ required: true, whitespace: true }]}
                        >
                            <Input />
                        </Form.Item>
                        {socialTargetPlatform === 'TIEBA' && (
                            <Form.Item name="targetRef" label={t('socialPublishingTiebaForum')}
                                extra={t('socialPublishingTiebaHelp')}
                                rules={[{ required: true, pattern: /^[\p{L}\p{N}_-]{1,30}$/u }]}>
                                <Input maxLength={30} onChange={event => {
                                    if (!isTiebaForumReady(event.target.value)) socialTargetForm.setFieldValue('enabled', false);
                                }} />
                            </Form.Item>
                        )}
                        {socialTargetPlatform === 'TIEBA' && !tiebaCreateReady && (
                            <Alert type="warning" showIcon title={forumReason(socialTargetForum)} />
                        )}
                        {socialTargetPlatform === 'QQ_CHANNEL' && (
                            <Row gutter={12}>
                                <Col span={12}>
                                    <Form.Item
                                        name="targetRef"
                                        label={t('socialPublishingChannelNumber')}
                                        rules={[{ required: true, whitespace: true }]}
                                    >
                                        <Input placeholder="pd..." />
                                    </Form.Item>
                                </Col>
                                <Col span={12}>
                                    <Form.Item name="channelRef" label={t('socialPublishingBoardId')}>
                                        <Input allowClear placeholder={t('socialPublishingDefaultBoard')} />
                                    </Form.Item>
                                </Col>
                            </Row>
                        )}
                        <Row gutter={12}>
                            <Col span={8}>
                                <Form.Item name="enabled" label={t(socialTargetPlatform === 'TIEBA' ? 'socialPublishingTiebaToggle' : 'enabled')} valuePropName="checked">
                                    <Switch aria-label={t(socialTargetPlatform === 'TIEBA' ? 'socialPublishingTiebaToggle' : 'enabled')} disabled={socialTargetPlatform === 'TIEBA' && !tiebaCreateReady} />
                                </Form.Item>
                            </Col>
                            <Col span={8}>
                                <Form.Item
                                    name="autoPostEnabled"
                                    label={t('socialPublishingAutoPost')}
                                    valuePropName="checked"
                                >
                                    <Switch aria-label={t('socialPublishingAutoPost')} />
                                </Form.Item>
                            </Col>
                            <Col span={8}>
                                <Form.Item
                                    name="scheduleTime"
                                    label={t('socialPublishingTime')}
                                    rules={[{ required: true, pattern: /^([01]\d|2[0-3]):[0-5]\d$/ }]}
                                >
                                    <Input aria-label={t('socialPublishingTime')} placeholder="10:00" />
                                </Form.Item>
                            </Col>
                        </Row>
                        <Row gutter={12}>
                            <Col span={12}>
                                <Form.Item
                                    name="postsPerRun"
                                    label={t('socialPublishingPosts')}
                                    rules={[{ required: true }]}
                                >
                                    <InputNumber min={1} max={socialTargetPlatform === 'TIEBA' ? 3 : 20} className="w-full" />
                                </Form.Item>
                            </Col>
                            <Col span={12}>
                                <Form.Item
                                    name="postIntervalSeconds"
                                    label={t('socialPublishingInterval')}
                                    rules={[{ required: true }]}
                                >
                                    <InputNumber disabled={socialTargetPlatform === 'TIEBA'} min={0} max={86400} className="w-full" />
                                </Form.Item>
                            </Col>
                        </Row>
                        <Form.Item name="template" label={t('socialPublishingTemplate')}>
                            <Input.TextArea rows={6} />
                        </Form.Item>
                        <Text type="secondary">{t('qqAutomationPostTemplateHelp')}</Text>
                    </Form>
                </Modal>
            </div>
        </div>
    );
}
