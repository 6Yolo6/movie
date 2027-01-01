'use client';

import { AccountGate, AccountPage, useAccountHydrated } from '@/components/AccountPage';
import { useTranslation } from 'react-i18next';
import { Suspense, useEffect, useRef, useState, useEffectEvent } from 'react';
import { Alert, Button, Input, Popconfirm, Tag } from 'antd';
import type { InputRef } from 'antd';
import { CloudOutlined, DeleteOutlined, LinkOutlined, SearchOutlined, SendOutlined } from '@ant-design/icons';
import { api, readApiError } from '../../lib/api';
import { MAX_SEARCH_TURNS, expireSearchTurn, readSearchHistory, searchResult, stripSearchUrls } from '../../lib/resourceSearch';
import type { SearchLink, SearchMode, SearchTurn } from '../../lib/resourceSearch';
import { useSearchParams } from 'next/navigation';
import { useAuthStore } from '../../store/authStore';

import QueryExamples from '@/components/QueryExamples';
import styles from '@/components/Conversation.module.css';
import SearchReply from './SearchReply';

interface SearchJob {
    jobId: string;
    status: string;
    mode?: SearchMode;
    reply?: string;
    links?: SearchLink[];
    message?: string;
    expiresAt?: number;
    current?: number;
    pages?: number;
}

interface SearchProps {
    userId: number;
    entryKeyword: string;
    initialMode: SearchMode;
    autoSearch: boolean;
}

function updateAddress(mode: SearchMode) {
    const url = new URL(window.location.href);
    url.searchParams.delete('auto');
    if (mode === 'MAGNET') url.searchParams.set('mode', 'magnet');
    else url.searchParams.delete('mode');
    if (url.href !== window.location.href) window.history.replaceState(null, '', url);
}

function SearchConversation({ userId, entryKeyword, initialMode, autoSearch }: SearchProps) {
    const { t } = useTranslation();
    const localize = useEffectEvent((key: string) => t('discovery.' + key));
    const [keyword, setKeyword] = useState(entryKeyword);
    const [loading, setLoading] = useState(false);
    const [mode, setMode] = useState(initialMode);
    const [pendingJob, setPendingJob] = useState<{ id: string; mode?: SearchMode } | null>(null);
    const [turns, setTurns] = useState<SearchTurn[]>([]);
    const [ready, setReady] = useState(false);
    const [activeReplies, setActiveReplies] = useState<Partial<Record<SearchMode, string>>>({});
    const activeReplyId = activeReplies[mode];
    const magnets = mode === 'MAGNET';
    const lastTitle = useRef('');
    const [progress, setProgress] = useState('');
    const [sendError, setSendError] = useState('');
    const inputRef = useRef<InputRef>(null);
    const scrollRef = useRef<HTMLDivElement>(null);
    const busy = useRef(false);
    const alive = useRef(true);
    const postController = useRef<AbortController | null>(null);
    const autoSearchHandled = useRef(false);
    const submitRef = useRef<(command?: string, label?: string) => Promise<void>>(async () => {});
    const storageKey = `resource-search-job:${userId}`;
    const historyKey = `resource-search-history:${userId}`;

    useEffect(() => {
        alive.current = true;
        try {
            const history = readSearchHistory(sessionStorage.getItem(historyKey));
            const saved = sessionStorage.getItem(storageKey);
            const pending = saved && /^[a-zA-Z0-9-]{1,100}$/.test(saved) ? saved : null;
            setTurns(history.map(turn => expireSearchTurn(turn.status === 'pending' && turn.id !== pending
                ? { ...turn, status: 'error', reply: localize('expired') } : turn)));
            if (pending) {
                const savedMode = history.find(turn => turn.id === pending)?.mode;
                if (savedMode) setMode(savedMode);
                setPendingJob({ id: pending, mode: savedMode });
                setLoading(true);
                busy.current = true;
                autoSearchHandled.current = true;
                if (savedMode) updateAddress(savedMode);
            }
        } catch { /* Session storage is optional. */ }
        setReady(true);
        return () => { alive.current = false; postController.current?.abort(); };
    }, [historyKey, storageKey]);

    useEffect(() => {
        if (!ready) return;
        try { sessionStorage.setItem(historyKey, JSON.stringify(turns.slice(-MAX_SEARCH_TURNS))); }
        catch { /* Do not interrupt a search when storage is full/disabled. */ }
    }, [turns, ready, historyKey]);

    const visibleTurns = turns.filter(turn => turn.mode === mode);
    const latest = visibleTurns.at(-1);
    useEffect(() => {
        const panel = scrollRef.current;
        const last = panel?.lastElementChild;
        if (!panel || !last) return;
        // Long replies should open on the first choice, even after a pending row grows.
        panel.scrollTop += last.getBoundingClientRect().top - panel.getBoundingClientRect().top
            - parseFloat(getComputedStyle(panel).paddingTop);
    }, [latest?.id, latest?.status]);

    useEffect(() => {
        if (!pendingJob) return;
        const jobId = pendingJob.id;
        let stopped = false;
        let timer: ReturnType<typeof setTimeout>;
        const controller = new AbortController();
        const finish = (status: 'done' | 'error', reply: string, job?: SearchJob) => {
            if (stopped) return;
            const resultMode = pendingJob.mode ?? job?.mode ?? 'DISK';
            const fallbackLabel = localize('lastRequest');
            const result = searchResult(resultMode, job ?? {});
            setMode(resultMode);
            updateAddress(resultMode);
            setTurns(current => {
                const existing = current.find(turn => turn.id === jobId);
                const resolved = expireSearchTurn({
                    id: jobId, mode: resultMode, command: existing?.command || '', label: existing?.label || fallbackLabel,
                    createdAt: existing?.createdAt || Date.now(), status, reply, ...result,
                });
                return (existing ? current.map(turn => turn.id === jobId ? resolved : turn) : [...current, resolved]).slice(-MAX_SEARCH_TURNS);
            });
            setActiveReplies(current => ({ ...current, [resultMode]: status === 'done' ? jobId : undefined }));
            try { sessionStorage.removeItem(storageKey); } catch { /* Optional persistence. */ }
            setPendingJob(null);
            setLoading(false);
            busy.current = false;
            setProgress('');
        };
        const poll = async () => {
            try {
                const response = await api(`/api/resource-search/jobs/${encodeURIComponent(jobId)}`, { signal: controller.signal });
                if (stopped) return;
                if ([404, 401, 403].includes(response.status)) {
                    finish('error', await readApiError(response, localize('expired')));
                    return;
                }
                if (!response.ok) throw new Error('poll unavailable');
                const job: SearchJob = await response.json();
                if (stopped) return;
                const returnedMode = job.mode ?? 'DISK';
                if (job.jobId !== jobId || (pendingJob.mode && pendingJob.mode !== returnedMode)
                    || (returnedMode !== 'DISK' && returnedMode !== 'MAGNET')) {
                    finish('error', localize('expired'));
                    return;
                }
                if (job.status === 'SUCCEEDED') { finish('done', job.reply || localize('empty'), job); return; }
                if (job.status === 'FAILED') { finish('error', job.message || localize('unavailable'), job); return; }
                const running = returnedMode === 'MAGNET' ? 'magnetProgress' : 'progress';
                setProgress(localize(job.status === 'QUEUED' ? 'queuing' : running));
            } catch {
                if (stopped) return;
                setProgress(localize('reconnect'));
            }
            if (!stopped) timer = setTimeout(poll, 2000);
        };
        void poll();
        return () => { stopped = true; clearTimeout(timer); controller.abort(); };
    }, [pendingJob, storageKey]);

    useEffect(() => {
        const nextExpiry = Math.min(...turns.map(turn => turn.expiresAt ?? Infinity));
        if (!Number.isFinite(nextExpiry)) return;
        const timer = window.setTimeout(() => {
            setTurns(current => current.map(turn => expireSearchTurn(turn)));
        }, Math.max(0, nextExpiry - Date.now()));
        return () => window.clearTimeout(timer);
    }, [turns]);

    const submit = async (command?: string, label?: string) => {
        if (busy.current || !ready) return;
        const value = (command ?? keyword).trim();
        if (!value) { inputRef.current?.focus(); return; }
        busy.current = true; setLoading(true); setSendError('');
        const controller = new AbortController(); postController.current = controller;
        try {
            const response = await api('/api/resource-search/query', {
                method: 'POST',
                body: JSON.stringify({ keyword: value, mode, previousJobId: activeReplyId ?? null }),
                signal: controller.signal,
            });
            if (!alive.current) return;
            if (!response.ok) {
                const error = await readApiError(response, t('discovery.submitError'));
                if (!alive.current) return;
                if (response.status === 409 && command) {
                    setActiveReplies(current => ({ ...current, [mode]: undefined }));
                }
                setSendError(error); setLoading(false); busy.current = false;
                return;
            }
            const job: SearchJob = await response.json();
            if (!alive.current) return;
            if (!job.jobId || (job.mode ?? 'DISK') !== mode) throw new Error('unexpected job');
            // Clear only the submitted draft. Text typed while the request was in flight is preserved.
            if (command === undefined) {
                setKeyword(current => current.trim() === value ? '' : current);
                if (!/^(?:\d{1,2}|资源|上一页|下一页|百度|迅雷|夸克)$/.test(value)) lastTitle.current = value;
            }
            setActiveReplies(current => ({ ...current, [mode]: undefined }));
            setTurns(current => current.some(turn => turn.id === job.jobId) ? current : [...current, {
                id: job.jobId, mode, command: value, label: label || value, status: 'pending' as const,
                reply: '', links: [], createdAt: Date.now(),
            }].slice(-MAX_SEARCH_TURNS));
            try { sessionStorage.setItem(storageKey, job.jobId); } catch { /* Optional persistence. */ }
            setProgress(t('discovery.posting'));
            setPendingJob({ id: job.jobId, mode });
            inputRef.current?.focus({ preventScroll: true });
        } catch {
            if (!alive.current) return;
            setActiveReplies(current => ({ ...current, [mode]: undefined }));
            setSendError(t(magnets ? 'discovery.submitError' : 'discovery.unknownError'));
            setLoading(false); busy.current = false;
        }
    };

    useEffect(() => {
        submitRef.current = submit;
    });

    useEffect(() => {
        if (!ready || !autoSearch || autoSearchHandled.current) return;
        const timer = setTimeout(() => {
            autoSearchHandled.current = true;
            // Consume this navigation once. Reloading must not submit another job.
            updateAddress(mode);
            if (!busy.current) void submitRef.current();
        }, 0);
        return () => clearTimeout(timer);
    }, [ready, autoSearch, entryKeyword, mode]);

    const active = !!latest || loading;
    const switchMode = (next: SearchMode) => {
        if (busy.current || mode === next) return;
        if (!keyword.trim()) setKeyword(lastTitle.current);
        setSendError('');
        setMode(next);
        updateAddress(next);
    };
    const clear = () => {
        if (busy.current) return;
        setTurns(current => current.filter(turn => turn.mode !== mode));
        lastTitle.current = '';
        setSendError('');
        setActiveReplies(current => ({ ...current, [mode]: undefined }));
        inputRef.current?.focus();
    };
    return (
        <AccountPage publicPage title={t('discovery.searchTitle')}
            description={t(magnets ? 'discovery.magnetInstruction' : 'discovery.instruction')}>
            <div className={[styles.panel, active ? styles.active : ''].join(' ')}>
                <div className={styles.searchBar}>
                    <div className={styles.modes} role="radiogroup" aria-label={t('resourceType')}>
                        {(['DISK', 'MAGNET'] as const).map(type => (
                            <label key={type}>
                                <input type="radio" name="resourceMode" value={type} checked={mode === type}
                                    onChange={() => switchMode(type)} disabled={!ready || loading} />
                                <span>{type === 'MAGNET' ? <LinkOutlined aria-hidden /> : <CloudOutlined aria-hidden />}
                                    {t('discovery.' + type)}
                                </span>
                            </label>
                        ))}
                    </div>
                    {latest && <Popconfirm title={t('discovery.clearConfirm', { type: t('discovery.' + mode) })}
                        onConfirm={clear} disabled={loading} okText={t('library.clearChat')} cancelText={t('cancel')}>
                        <Button type="text" disabled={loading} icon={<DeleteOutlined aria-hidden />} className={styles.clear}
                            aria-label={t('library.clearChat')} title={t('library.clearChat')}>
                            <span>{t('library.clearChat')}</span>
                        </Button>
                    </Popconfirm>}
                </div>
                <div ref={scrollRef} data-testid="search-conversation" role="log" aria-label={t('discovery.history')}
                    className={[styles.thread, styles.history].join(' ')} tabIndex={active ? 0 : undefined}>
                    {visibleTurns.map((turn, index) => <section key={turn.id} data-testid="search-turn" aria-label={t('discovery.turn', { count: index + 1 })}>
                        <div className={styles.question}>{turn.label}</div>
                        <div className={styles.reply}>
                            <h2 className={styles.replyHeading}>
                                <SearchOutlined aria-hidden />{t('discovery.assistant')}
                                {turn.status === 'done' && turn.id === activeReplyId && <Tag color="green">{t('discovery.latest')}</Tag>}
                            </h2>
                            {turn.status === 'pending' && <p className={styles.hint}>{progress || t('discovery.posting')}</p>}
                            {turn.status === 'error' && <Alert type="warning" showIcon title={t('discovery.failed')} description={stripSearchUrls(turn.reply)} />}
                            {turn.status === 'done' && <SearchReply turn={turn} active={turn.id === activeReplyId && turn.id === latest?.id}
                                busy={loading} onAction={(command, label) => void submit(command, label)} />}
                        </div>
                    </section>)}
                </div>
                <div className={styles.composer}>
                    {sendError && <Alert className="!mb-3" type="warning" showIcon title={sendError} closable onClose={() => setSendError('')} />}
                    <div className={styles.editor}>
                        <Input ref={inputRef} value={keyword} onChange={event => setKeyword(event.target.value)}
                            onPressEnter={event => {
                                if (event.nativeEvent.isComposing || event.keyCode === 229) return;
                                event.preventDefault();
                                void submit();
                            }}
                            aria-label={t('discovery.input')} name="query" allowClear size="large" variant="borderless"
                            autoComplete="off" maxLength={80} enterKeyHint="send"
                            placeholder={t(loading ? 'discovery.draft' : magnets ? 'discovery.magnetInput' : active ? 'discovery.reply' : 'discovery.search')} />
                        <Button type="primary" size="large" icon={<SendOutlined aria-hidden />} loading={loading}
                            disabled={!ready || !keyword.trim()} onClick={() => void submit()}>{t('aiSend')}</Button>
                    </div>
                    <p role="status" className={styles.hint}>{loading ? progress || t('discovery.posting') : t('discovery.hint')}</p>
                </div>
                {!active && <QueryExamples examples={magnets ? [
                    [t('discovery.film'), '星际穿越'], [t('discovery.year'), '沙丘 2021'], [t('discovery.season'), '权力的游戏 第八季'],
                ] : [
                    [t('discovery.film'), '星际穿越'], [t('discovery.material'), '考研 数学'], [t('discovery.books'), '电子书 红楼梦'],
                ]} choose={value => { setKeyword(value); inputRef.current?.focus(); }} />}
            </div>
        </AccountPage>
    );
}

function ResourceSearchContent() {
    const { user } = useAuthStore();
    const { t } = useTranslation();
    const mounted = useAccountHydrated();
    const searchParams = useSearchParams();
    const entryKeyword = (searchParams.get('q') || '').trim().slice(0, 80);
    const autoSearch = entryKeyword.length > 0 && searchParams.get('auto') === '1';
    if (!mounted) return <main className="mx-auto max-w-4xl px-4 py-10" aria-busy="true">{t('discovery.wait')}</main>;
    if (!user) {
        const returnPath = `/resource-search${searchParams.size ? `?${searchParams.toString()}` : ''}`;
        return <AccountGate testId="resource-search-login" title={t('navSearchResources')}
            description={t('resourceSearchLoginRequired')} leading={<SearchOutlined aria-hidden />}
            href={'/login?redirect=' + encodeURIComponent(returnPath)} action={t('loginSubmit')} />;
    }
    const initialMode = searchParams.get('mode') === 'magnet' ? 'MAGNET' : 'DISK';
    return <SearchConversation initialMode={initialMode} key={`${user.id}:${entryKeyword}`} userId={user.id} entryKeyword={entryKeyword} autoSearch={autoSearch} />;
}

export default function ResourceSearchPage() {
    const { t } = useTranslation();
    return <Suspense fallback={<main className="mx-auto max-w-4xl px-4 py-10" aria-busy="true">{t('discovery.wait')}</main>}><ResourceSearchContent /></Suspense>;
}
