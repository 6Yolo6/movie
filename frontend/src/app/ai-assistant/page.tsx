'use client';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { AccountPage, AccountGate, useAccountHydrated } from '@/components/AccountPage';
import { Suspense, useEffect, useRef, useState, type ComponentRef } from 'react';
import { Alert, Button, Input, Tag, Pagination } from 'antd';
import { PlusOutlined, RobotOutlined, SearchOutlined, SendOutlined, StopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '../../lib/api';
import { useAuthStore } from '../../store/authStore';
import QueryExamples from '@/components/QueryExamples';
import styles from '@/components/Conversation.module.css';

interface Movie { id: string; titleCn?: string; titleEn?: string; year?: number; summary?: string; rating?: number | null; resourceCount?: number | null; genres?: string[]; reasons?: string[]; ratingSource?: string; runtimeMinutes?: number | null; }
interface Resource { url?: string; name?: string; provider?: string; code?: string; }
interface WebSource { title: string; url: string; snippet?: string; }
interface Trace { kind: string; name: string; status: string; durationMs?: number; }
interface Evidence { tool: string; queriedAt: string; movies?: Movie[]; movie?: Movie; resources?: Resource[]; truncated?: boolean; webResults?: WebSource[]; unverifiedConditions?: string[]; relevanceChecked?: boolean; }
interface Catalog { kind: string; keyword?: string; query?: string; total: number; page?: number; pages?: number; size?: number; personalized?: boolean; }
interface Answer { answer: string; evidence: Evidence[]; catalog?: Catalog; requestId?: string; trace?: Trace[]; jobId?: string; error?: { code?: string }; }
interface Turn { question: string; result?: Answer; error?: string; jobId?: string; completedAt?: number; }
interface Job { jobId: string; status: string; result?: Answer; message?: string; }
const questionLimit = 1000;

function waitForPoll(signal: AbortSignal) {
    return new Promise<void>((resolve, reject) => {
        signal.throwIfAborted();
        const timer = setTimeout(() => {
            signal.removeEventListener('abort', cancel);
            resolve();
        }, 2500);
        function cancel() {
            clearTimeout(timer);
            reject(signal.reason);
        }
        signal.addEventListener('abort', cancel, { once: true });
    });
}

function movieMetadata(movie: Movie, t: (key: string) => string) {
    const rating = typeof movie.rating === 'number' && Number.isFinite(movie.rating)
        ? movie.rating.toFixed(1) : t('aiRatingUnavailable');
    const source = ['douban', 'imdb', 'tmdb'].includes(movie.ratingSource || '') ? movie.ratingSource?.toUpperCase() : '';
    return [
        movie.genres?.join(' · '),
        `${t('aiRating')}${source ? ` (${source})` : ''}: ${rating}`,
        typeof movie.runtimeMinutes === 'number' && Number.isFinite(movie.runtimeMinutes) && movie.runtimeMinutes > 0
            ? `${movie.runtimeMinutes} ${t('aiMinutes')}` : '',
        typeof movie.resourceCount === 'number' && Number.isFinite(movie.resourceCount)
            ? `${t('aiResourceCount')}: ${movie.resourceCount}` : '',
    ].filter(Boolean).join(' · ');
}
function safeUrl(value: string | undefined) {
    if (!value || value.length > 600) return null;
    try { const url = new URL(value); return ['https:', 'http:', 'magnet:'].includes(url.protocol) && !url.username && !url.password ? value : null; } catch { return null; }
}
function CatalogSearch({ keyword }: { keyword: string }) {
    const { t } = useTranslation();
    return <Link href={`/?${new URLSearchParams({ keyword })}`} prefetch={false} target="_blank" rel="noopener noreferrer"
        className="mt-2 inline-flex min-h-11 items-center gap-2 rounded-3xl bg-[var(--soft)] px-4 text-sm text-[var(--accent)] hover:underline">
        <SearchOutlined aria-hidden />{t('aiSearchCatalog')}
    </Link>;
}
function Conversation({ draft }: { draft: string }) {
    const { t, i18n } = useTranslation();
    const [input, setInput] = useState(draft);
    const [waiting, setWaiting] = useState<{ id: string; index: number } | null>(null);
    const [stopping, setStopping] = useState(false);
    const editor = useRef<ComponentRef<typeof Input.TextArea>>(null);
    const [turns, setTurns] = useState<Turn[]>([]);
    const [busy, setBusy] = useState(false);
    const [available, setAvailable] = useState<boolean | null>(null);
    const [paging, setPaging] = useState<number | null>(null);
    const mounted = useRef(true);
    const [error, setError] = useState('');
    const [progress, setProgress] = useState('');
    const controller = useRef<AbortController | null>(null);
    const locked = useRef(false);
    const results = useRef<HTMLDivElement>(null);
    const revealTurn = useRef<number | null>(null);
    useEffect(() => {
        mounted.current = true;
        const status = new AbortController();
        let probing = false;
        const probe = async () => {
            if (document.visibilityState !== 'visible' || probing) return;
            probing = true;
            try {
                const response = await api('/api/ai/status', { signal: status.signal });
                if (!response.ok) throw new Error('Status unavailable');
                const data = await response.json();
                if (!status.signal.aborted) setAvailable(!!(data.available || data.catalogAvailable));
            } catch {
                if (!status.signal.aborted) setAvailable(false);
            } finally {
                probing = false;
            }
        };
        const onVisibilityChange = () => { if (document.visibilityState === 'visible') void probe(); };
        void probe();
        const timer = setInterval(() => void probe(), 15000);
        document.addEventListener('visibilitychange', onVisibilityChange);
        return () => {
            mounted.current = false;
            clearInterval(timer);
            document.removeEventListener('visibilitychange', onVisibilityChange);
            status.abort();
            controller.current?.abort();
        };
    }, []);
    // Keep the first match visible even when a page contains twenty long summaries.
    useEffect(() => {
        if (revealTurn.current === null) return;
        results.current?.children[revealTurn.current]?.scrollIntoView({ block: 'start' });
        revealTurn.current = null;
    }, [turns]);
    async function pageResults(index: number, page: number) {
        const catalog = turns[index]?.result?.catalog;
        if (!(catalog?.keyword || catalog?.query) || locked.current) return;
        locked.current = true; setPaging(index); setError('');
        const abort = new AbortController(); controller.current = abort;
        try {
            const route = catalog.kind === 'natural_search' ? `natural-search?query=${encodeURIComponent(catalog.query || '')}` : `search?keyword=${encodeURIComponent(catalog.keyword || '')}`;
            const response = await api(`/api/ai/${route}&page=${page}&size=${catalog.size || 20}&remember=true`, { signal: abort.signal });
            if (!response.ok) throw new Error(await readApiError(response, t('aiFailed')));
            const result: Answer = await response.json();
            if (mounted.current) {
                revealTurn.current = index;
                setTurns(old => old.map((turn, i) => i === index ? { ...turn, result, jobId: result.jobId, completedAt: Date.now() } : turn));
            }
        } catch (failure) {
            if (!abort.signal.aborted) setError(failure instanceof Error ? failure.message : t('aiFailed'));
        } finally { if (mounted.current) { setPaging(null); locked.current = false; } }
    }
    function finish(index: number, job: Job) {
        const success = job.status === 'SUCCEEDED' && job.result;
        const cancelled = job.status === 'FAILED' && job.message === '问答已取消';
        const error = cancelled ? t('discovery.stopped')
            : [job.message || t('aiFailed'), job.result?.error?.code].filter(Boolean).join(' · ');
        revealTurn.current = index;
        setTurns(old => old.map((turn, i) => i === index
            ? { ...turn, jobId: job.jobId, result: job.result, error: success ? undefined : error, completedAt: Date.now() }
            : turn));
    }

    function release() {
        setWaiting(null);
        setStopping(false);
        setBusy(false);
        setProgress('');
        setError('');
        locked.current = false;
    }

    async function stop() {
        const request = controller.current;
        if (!waiting || !request || stopping) return;
        setStopping(true);
        try {
            const response = await api('/api/ai/jobs/' + encodeURIComponent(waiting.id), {
                method: 'DELETE', signal: request.signal,
            });
            if (!response.ok) throw new Error('Cancellation unavailable');
            const job: Job = await response.json();
            if (job.jobId !== waiting.id || !['SUCCEEDED', 'FAILED'].includes(job.status)) throw new Error('Job still active');
            if (request.signal.aborted || controller.current !== request) return;
            // A result may have arrived before the cancellation reached the queue.
            request.abort();
            finish(waiting.index, job);
            if (job.status === 'FAILED') setInput(current => current || turns[waiting.index].question);
            release();
        } catch {
            if (request.signal.aborted || controller.current !== request) return;
            setStopping(false);
            setError(t('discovery.cancelFailed'));
        }
    }

    async function send(suggestion?: string) {
        const question = suggestion ?? input.trim();
        if (!question || locked.current || available === false) return;
        locked.current = true; setBusy(true); setError(''); setProgress(t('aiQueued'));
        if (!suggestion) setInput('');
        const abort = new AbortController(); controller.current = abort;
        const history: { role: string; content: string }[] = [];
        let budget = 10000 - question.length;
        for (const turn of turns.filter(turn => turn.result && !turn.error).slice(-4).reverse()) {
            const movies = turn.result?.evidence.flatMap(item => item.movies || (item.movie ? [item.movie] : [])) || [];
            const references = movies.map((movie, i) => `${i + 1}. ${movie.titleCn || movie.titleEn} (${movie.year || ''}) 片库 ID: ${movie.id}`).join('\n');
            const answer = [turn.result?.answer, references].filter(Boolean).join('\n').slice(0, 6000);
            if (turn.question.length + answer.length > budget) break;
            history.unshift({ role: 'user', content: turn.question }, { role: 'assistant', content: answer });
            budget -= turn.question.length + answer.length;
        }
        const index = turns.length;
        setTurns(old => [...old, { question }]);
        try {
            const response = await api('/api/ai/query', { method: 'POST', body: JSON.stringify({ message: question, history, requestKey: crypto.randomUUID(), previousJobId: turns.filter(turn => turn.result && !turn.error && turn.jobId && Date.now() - (turn.completedAt || 0) < 14 * 60000).at(-1)?.jobId }), signal: abort.signal });
            if (!response.ok) throw new Error(await readApiError(response, t('aiFailed')));
            let job: Job = await response.json();
            const deadline = Date.now() + 250000;
            while (!['SUCCEEDED', 'FAILED'].includes(job.status)) {
                abort.signal.throwIfAborted();
                if (Date.now() > deadline || !job.jobId) throw new Error(t('aiFailed'));
                setWaiting({ id: job.jobId, index });
                setProgress(job.status === 'RUNNING' ? t('aiThinking') : t('aiQueued'));
                await waitForPoll(abort.signal);
                const poll = await api('/api/ai/jobs/' + encodeURIComponent(job.jobId), { signal: abort.signal });
                if (!poll.ok) throw new Error(await readApiError(poll, t('aiFailed')));
                job = await poll.json();
            }
            if (abort.signal.aborted) return;
            finish(index, job);
            if ((!job.result || job.status !== 'SUCCEEDED') && !suggestion) setInput(current => current || question);
        } catch (failure) {
            if (!abort.signal.aborted) {
                const text = failure instanceof Error ? failure.message : t('aiFailed');
                setTurns(old => old.map((turn, i) => i === index ? { ...turn, error: text } : turn));
                if (!suggestion) setInput(current => current || question);
            }
        } finally {
            if (!abort.signal.aborted) {
                abort.abort();
                release();
            }
        }
    }
    function newChat() {
        setTurns([]); setError(''); setInput('');
        if (draft) window.history.replaceState(null, '', '/ai-assistant');
        editor.current?.focus();
    }
    const pending = busy || paging !== null;
    return <AccountPage publicPage title={t('navAiAssistant')} description={t('aiDescription')}
        action={<div className="flex flex-wrap gap-2">
            <Button disabled={pending || available === false} onClick={() => void send(t('aiRecommendExample'))}>{t('aiGuessYouLike')}</Button>
            {(turns.length > 0 || input) && <Button icon={<PlusOutlined aria-hidden />} disabled={pending} onClick={newChat}>{t('aiNewChat')}</Button>}
        </div>}>
        {available === false && <Alert type="warning" showIcon title={t('aiOffline')} className="!mb-4" />}
        <div className={[styles.panel, turns.length ? styles.active : ''].join(' ')}>
            <div ref={results} aria-live="polite" className={styles.thread}>
                {turns.map((turn, index) => <section key={index}>
                    <div className={styles.question}>{turn.question}</div>
                    {turn.result && <div className={styles.reply}>
                        <h2 className={styles.replyHeading}><RobotOutlined aria-hidden />{t('navAiAssistant')}</h2>
                        <p className="whitespace-pre-wrap break-words leading-7">{turn.result.answer}</p>
                        {turn.result.evidence.map((evidence, n) => <div key={n} className="mt-4 border-t border-[var(--line)] pt-3">
                            <p className="text-xs text-[var(--muted)]">{t(evidence.webResults ? 'aiWebEvidence' : 'aiCatalogEvidence')} · {new Date(evidence.queriedAt).toLocaleString(i18n.language)} {evidence.truncated && <Tag>{t('aiPartial')}</Tag>}</p>
                            {evidence.unverifiedConditions && evidence.unverifiedConditions.length > 0 && <p className="text-sm text-amber-700 dark:text-amber-300">{t('aiUnverifiedConditions')}: {evidence.unverifiedConditions.join('、')}</p>}
                            {evidence.relevanceChecked && <p className="text-xs text-[var(--muted)]">{t('aiRelevanceChecked')}</p>}
                            {(evidence.movies || (evidence.movie ? [evidence.movie] : [])).map((movie, position) => <div key={movie.id} className={styles.film}>
                                <span className={styles.number}>{position + 1}</span>
                                <Link href={`/movie/${encodeURIComponent(movie.id)}`} prefetch={false} target="_blank" rel="noopener noreferrer" className="block break-words text-[var(--accent)] hover:underline">{movie.titleCn || movie.titleEn} {movie.year && `(${movie.year})`} · {t('aiViewDetails')}</Link>
                                <p className="mb-1 mt-2 text-xs text-[var(--muted)]">{movieMetadata(movie, t)}</p>
                                {movie.resourceCount === 0 && <div className="mt-3 flex flex-wrap items-center gap-2"><span className="text-sm text-[var(--muted)]">{t('aiNoResources')}</span><Link href={`/resource-search?q=${encodeURIComponent(movie.titleCn || movie.titleEn || movie.id)}&auto=1`} target="_blank" rel="noopener noreferrer" className="inline-flex min-h-11 items-center rounded-lg border border-blue-300 px-3 text-sm text-[var(--accent)] hover:underline">{t('aiSearchResources')}</Link></div>}
                                {movie.resourceCount !== 0 && (turn.result?.catalog?.kind === 'recommendation' || evidence.tool === 'recommendMovies') &&
                                    <Link href={`/movie/${encodeURIComponent(movie.id)}#movie-resources`} target="_blank" rel="noopener noreferrer" prefetch={false}
                                        className="mt-2 inline-flex min-h-11 items-center rounded-3xl bg-[var(--soft)] px-4 text-sm text-[var(--accent)] hover:underline">{t('aiViewResources')}</Link>}
                                {movie.summary && <p className="mb-1 mt-2 whitespace-pre-wrap break-words text-sm text-slate-600 dark:text-slate-300">{movie.summary}</p>}
                                {movie.reasons && <ul className="mb-0 mt-2 list-disc space-y-1 pl-5 text-sm text-slate-600 dark:text-slate-300" aria-label={t('aiRecommendationReasons')}>{movie.reasons.map(reason => <li key={reason}>{reason}</li>)}</ul>}
                            </div>)}
                            {evidence.webResults?.map(source => { const url = safeUrl(source.url); return url && /^https?:/.test(url) && <div key={url} className="mb-3 rounded-xl bg-[var(--background)] p-4"><a href={url} target="_blank" rel="noopener noreferrer" className="break-words text-[var(--accent)] hover:underline">{source.title}</a>{source.snippet && <p className="mb-0 mt-2 whitespace-pre-wrap break-words text-sm">{source.snippet}</p>}</div>; })}
                            {evidence.resources?.map((resource, r) => { const url = safeUrl(resource.url); return url && <a key={r} href={url} target="_blank" rel="noopener noreferrer" className="mb-2 block break-all text-[var(--accent)] hover:underline">{resource.provider} · {resource.name || t('aiOpenResource')}{resource.code && ` · ${t('aiCode')}: ${resource.code}`}</a>; })}
                        </div>)}
                        {turn.result.trace && <details className="mt-4 text-xs text-[var(--muted)]"><summary className="cursor-pointer py-2">{t('aiExecutionTrace')}</summary><ol className="mt-2 space-y-1 pl-4">{turn.result.trace.map((step, i) => <li key={i}>{step.name} · {step.status}{step.durationMs !== undefined && ` · ${step.durationMs} ms`}</li>)}</ol></details>}
                        {turn.result.catalog && ['search', 'natural_search'].includes(turn.result.catalog.kind) && (turn.result.catalog.pages || 0) > 1 && <div className="mt-4 flex justify-center" aria-busy={paging === index}><Pagination simple current={turn.result.catalog.page} total={turn.result.catalog.total} pageSize={turn.result.catalog.size} showSizeChanger={false} disabled={busy || paging !== null} onChange={page => void pageResults(index, page)} /></div>}
                    </div>}
                    {turn.error && <Alert type="warning" title={turn.error} showIcon className="!mt-3"
                        action={<Button disabled={pending} onClick={() => { setInput(turn.question); editor.current?.focus(); }}>
                            {t('library.retryQuestion')}
                        </Button>} />}
                    {(turn.error || turn.result?.catalog?.total === 0) && <CatalogSearch keyword={turn.result?.catalog?.keyword?.trim() || turn.question} />}
                </section>)}
            </div>
            <div className={styles.composer}>
                {error && <p role="alert" className="mb-3 text-red-700 dark:text-red-300">{error}</p>}
                <div className={styles.editor}>
                    <Input.TextArea ref={editor} name="question" autoComplete="off" variant="borderless"
                        value={input} onChange={event => setInput(event.target.value)} maxLength={questionLimit}
                        autoSize={{ minRows: turns.length ? 1 : 2, maxRows: 5 }}
                        placeholder={t('aiPlaceholder')} aria-label={t('aiPlaceholder')}
                        onKeyDown={event => {
                            if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || event.keyCode === 229) return;
                            event.preventDefault();
                            void send();
                        }} />
                    {waiting ? (
                        <Button icon={<StopOutlined aria-hidden />} loading={stopping} onClick={() => void stop()}>
                            {t('discovery.questionStop')}
                        </Button>
                    ) : (
                        <Button type="primary" icon={<SendOutlined aria-hidden />} loading={busy}
                            disabled={!input.trim() || available === false || paging !== null} onClick={() => void send()}>{t('aiSend')}</Button>
                    )}
                </div>
                {available === false && input.trim() && <CatalogSearch keyword={input.trim()} />}
                <p role="status" className={styles.hint}>{stopping ? t('discovery.stopping') : progress || t('aiHint')}</p>
            </div>
            {!turns.length && <QueryExamples examples={[
                [t('discovery.byPlot'), t('aiNaturalSearchExample')],
                [t('discovery.byName'), t('aiExample1')],
                [t('discovery.byLinks'), t('aiExample2')],
            ]} choose={example => { setInput(example); editor.current?.focus(); }} />}
        </div>
    </AccountPage>;
}
function AssistantEntry() {
    const { user } = useAuthStore(); const { t } = useTranslation();
    const draft = (useSearchParams().get('q') || '').trim().slice(0, questionLimit);
    const path = draft ? `/ai-assistant?${new URLSearchParams({ q: draft })}` : '/ai-assistant';
    if (!user) return <AccountGate title={t('navAiAssistant')} description={t('aiLogin')}
        leading={<RobotOutlined aria-hidden />} href={`/login?redirect=${encodeURIComponent(path)}`} action={t('loginSubmit')} />;
    return <Conversation key={user.id + ':' + draft} draft={draft} />;
}
export default function AiAssistantPage() {
    const { t } = useTranslation();
    const hydrated = useAccountHydrated();
    const loading = <main className="mx-auto max-w-4xl px-4 py-10" aria-busy="true">{t('aiLoading')}</main>;
    return hydrated ? <Suspense fallback={loading}><AssistantEntry /></Suspense> : loading;
}
