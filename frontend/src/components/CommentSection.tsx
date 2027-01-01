'use client';

import Link from 'next/link';
import { usePathname } from 'next/navigation';
import { type ComponentRef, useEffect, useRef, useState } from 'react';
import { Alert, App, Avatar, Button, Input, Popconfirm, Select, Spin } from 'antd';
import { DeleteOutlined, LikeFilled, LikeOutlined, MessageOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import { api, apiJson, readApiError } from '@/lib/api';
import { formatRelativeTime } from '@/lib/formatters';
import { useAccountAction } from '@/hooks/useAccountQuery';
import { useAccountHydrated } from './AccountPage';

interface CommentItem {
    id: number;
    userId: number;
    username: string;
    nickname?: string;
    content: string;
    createdAt: string;
    upvotes: number;
    replyToNickname?: string;
    replies?: CommentItem[];
    type?: string;
}

interface CommentSectionProps {
    relateId: string;
    commentType?: string;
    allowTypeSelect?: boolean;
}

interface Page {
    records: CommentItem[];
    total: number;
}

const PAGE_SIZE = 10;

function displayName(item: CommentItem) {
    return item.nickname || item.username || 'Anonymous';
}

function Discussion({ relateId, commentType, allowTypeSelect }: CommentSectionProps) {
    const pathname = usePathname();
    const { user, token } = useAuthStore();
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const [request, setRequest] = useState({ page: 1, type: commentType || 'GENERAL' });
    const [result, setResult] = useState<Page & { request: typeof request; failed?: boolean }>();
    const [replyTo, setReplyTo] = useState<CommentItem>();
    const [draft, setDraft] = useState('');
    const editor = useRef<ComponentRef<typeof Input.TextArea>>(null);
    const composer = useRef<HTMLDivElement>(null);
    const next = useRef<HTMLButtonElement>(null);
    const { pending, run } = useAccountAction<string>();
    const loading = result?.request !== request;
    const failed = !loading && result?.failed;
    const visible = !loading || request.page > 1 ? result : undefined;
    const hasMore = !!visible && request.page * PAGE_SIZE < visible.total;
    const busy = !!pending || loading;

    useEffect(() => {
        const controller = new AbortController();
        const { signal } = controller;
        const query = new URLSearchParams({ page: String(request.page), size: String(PAGE_SIZE), type: request.type });
        apiJson<Page>('/api/comments/' + encodeURIComponent(relateId) + '?' + query, { signal })
            .then(page => {
                if (signal.aborted) return;
                if (!Array.isArray(page.records) || !Number.isSafeInteger(page.total)) throw new Error('Invalid discussion');
                setResult(previous => {
                    if (request.page === 1 || !previous) return { ...page, request };
                    // A new root comment can shift a previous page's last row into this page.
                    const rows = new Map(previous.records.map(item => [item.id, item]));
                    for (const item of page.records) rows.set(item.id, item);
                    return { records: Array.from(rows.values()), total: page.total, request };
                });
            })
            .catch(() => {
                if (signal.aborted) return;
                setResult(previous => ({
                    records: request.page > 1 && previous ? previous.records : [],
                    total: request.page > 1 && previous ? previous.total : 0,
                    request, failed: true,
                }));
            });
        return () => controller.abort();
    }, [relateId, request]);

    useEffect(() => {
        const button = next.current;
        if (!button || busy || failed || !hasMore || !window.IntersectionObserver) return;
        const observer = new IntersectionObserver(entries => {
            if (entries.some(entry => entry.isIntersecting)) {
                setRequest(current => current === request ? { ...request, page: request.page + 1 } : current);
            }
        }, { rootMargin: '0px 0px 80px' });
        observer.observe(button);
        return () => observer.disconnect();
    }, [busy, failed, hasMore, request]);

    const reload = () => {
        setReplyTo(undefined);
        setRequest({ type: request.type, page: 1 });
        composer.current?.scrollIntoView({ block: 'nearest' });
    };

    const post = () => run('post', async signal => {
        const response = await api('/api/comments', {
            method: 'POST', signal,
            body: JSON.stringify({ relateId, content: draft.trim(), type: replyTo?.type || request.type, parentId: replyTo?.id }),
        });
        if (signal.aborted) return;
        if (response.ok) {
            message.success(t('commentPostedSuccessfully'));
            setDraft('');
            reload();
        } else if (response.status === 429) {
            const seconds = Math.max(1, Number(response.headers.get('Retry-After')) || 1);
            message.error(t('commentRateLimited', { seconds }));
        } else {
            const reason = await readApiError(response, t('failedToPostComment'));
            if (!signal.aborted) message.error(reason);
        }
    });

    const vote = (id: number) => {
        if (!token) return message.info(t('loginRequired'));
        return run('vote-' + id, async signal => {
            const response = await api('/api/comments/' + id + '/upvote', { method: 'POST', signal });
            if (signal.aborted) return;
            if (!response.ok) {
                message.error(t('operationFailed'));
                return;
            }
            const { upvotes } = await response.json();
            if (signal.aborted) return;
            const update = (item: CommentItem) => item.id === id ? { ...item, upvotes } : item;
            setResult(previous => previous && ({
                ...previous,
                records: previous.records.map(item => ({ ...update(item), replies: item.replies?.map(update) })),
            }));
        });
    };

    const remove = (id: number) => run('delete-' + id, async signal => {
        const response = await api('/api/comments/' + id, { method: 'DELETE', signal });
        if (signal.aborted) return;
        if (response.ok) {
            message.success(t('deletedSuccessfully'));
            reload();
        } else message.error(t('deleteFailed'));
    });

    const reply = (item: CommentItem) => {
        if (!user || !token) {
            message.info(t('loginRequired'));
            return;
        }
        setReplyTo(item);
        editor.current?.focus({ preventScroll: true });
        composer.current?.scrollIntoView({ block: 'center' });
    };

    const renderComment = (item: CommentItem, nested = false) => (
        <div key={item.id} className="flex min-w-0 gap-3 py-3 [overflow-wrap:anywhere]">
            <Avatar size={nested ? 28 : 36} className="mt-0.5 shrink-0 !bg-[var(--soft)] !text-[var(--accent)]">
                {displayName(item)[0]?.toUpperCase()}
            </Avatar>
            <div className="min-w-0 flex-1">
                <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-sm">
                    <strong className="font-semibold">{displayName(item)}</strong>
                    {nested && item.replyToNickname && <span className="text-[var(--muted)]">
                        {t('replyingTo')} @{item.replyToNickname}
                    </span>}
                    <time className="text-[var(--muted)]" dateTime={item.createdAt}>{formatRelativeTime(item.createdAt, i18n.language)}</time>
                </div>
                <p className="mt-1 leading-relaxed whitespace-pre-wrap">{item.content}</p>
                <div className="-ml-2 flex flex-wrap gap-1">
                    <Button type="text" disabled={busy} loading={pending === 'vote-' + item.id}
                        aria-label={t('upvoteComment') + ' ' + (item.upvotes || 0)} onClick={() => vote(item.id)}
                        icon={item.upvotes > 0 ? <LikeFilled /> : <LikeOutlined />}
                        className="!min-h-11 !min-w-11 !px-2 !text-sm !text-[var(--muted)] hover:!text-[var(--accent)]">
                        {item.upvotes || 0}
                    </Button>
                    <Button type="text" icon={<MessageOutlined />} aria-label={t('reply')} disabled={!!pending}
                        className="!min-h-11 !px-2 !text-sm !text-[var(--muted)] hover:!text-[var(--accent)]" onClick={() => reply(item)}>
                        {t('reply')}
                    </Button>
                    {user && (user.role === 'ADMIN' || user.id === item.userId) && (
                        <Popconfirm title={t('confirmDelete')} okText={t('delete')} cancelText={t('cancel')}
                            okType="danger" onConfirm={() => remove(item.id)}>
                            <Button type="text" danger disabled={busy} aria-label={t('delete')} icon={<DeleteOutlined />}
                                className="!min-h-11 !min-w-11" loading={pending === 'delete-' + item.id} />
                        </Popconfirm>
                    )}
                </div>
            </div>
        </div>
    );

    return (
        <section id="comments" className="comment-section" aria-label={t('comments')}>
            <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
                <h2 className="text-lg font-semibold" aria-live="polite">
                    {t('comments')}{visible && !failed && <span className="ml-2 text-[var(--muted)] tabular-nums">{visible.total}</span>}
                </h2>
                {allowTypeSelect && (
                    <Select aria-label={t('messageType')} className="min-h-11 max-w-full max-sm:w-full sm:min-w-48"
                        disabled={!!pending} value={request.type} onChange={type => {
                            setRequest({ page: 1, type });
                            setReplyTo(undefined);
                        }} options={[
                            { value: 'GENERAL', label: t('messageTypeDiscussion') },
                            { value: 'REQUEST', label: t('messageTypeRequest') },
                            { value: 'INVALID_RESOURCE', label: t('messageTypeInvalidResource') },
                            { value: 'SUGGESTION', label: t('messageTypeSuggestion') },
                            { value: 'OTHER', label: t('messageTypeOther') },
                        ]} />
                )}
            </div>
            <div ref={composer} className="mb-5">
                {user && token ? <>
                    {replyTo && <div className="mb-2 flex flex-wrap items-center justify-between gap-x-2 text-[var(--accent)]">
                        <span>{t('replyingTo')} {displayName(replyTo)}</span>
                        <Button type="text" className="!min-h-11" disabled={!!pending} onClick={() => setReplyTo(undefined)}>{t('cancel')}</Button>
                    </div>}
                    <Input.TextArea ref={editor} className="comment-editor" autoSize={{ minRows: 2, maxRows: 8 }} maxLength={5000}
                        value={draft} onChange={event => setDraft(event.target.value)} readOnly={pending === 'post'}
                        aria-label={replyTo ? t('reply') : t('postComment')}
                        placeholder={t(replyTo ? 'writeReply' : 'writeYourComment').replace(/\.\.\.$/, '…')} />
                    <div className="mt-2 flex items-center justify-between gap-3">
                        <span className="text-sm text-[var(--muted)] tabular-nums">{draft.length} / 5000</span>
                        <Button type="primary" className="!min-h-11" shape="round" loading={pending === 'post'}
                            disabled={!draft.trim() || !!pending} onClick={post}>{t(replyTo ? 'reply' : 'addComment')}</Button>
                    </div>
                </> : (
                    <Link href={'/login?redirect=' + encodeURIComponent(pathname)}
                        className="inline-flex min-h-11 items-center !text-[var(--accent)] hover:underline">{t('loginToComment')}</Link>
                )}
            </div>
            {visible?.records.map(item => (
                <article key={item.id} className="border-t border-[var(--line)] py-1">
                    {renderComment(item)}
                    {!!item.replies?.length && <div className="mb-3 ml-3 border-l-2 border-[var(--line)] pl-3 sm:ml-11">
                        {item.replies.map(reply => renderComment(reply, true))}
                    </div>}
                </article>
            ))}
            {failed && <Alert type="error" title={t('failedToFetchComments')} showIcon
                action={<Button onClick={() => setRequest({ ...request })}>{t('retry')}</Button>} />}
            {!failed && loading && <div className="py-6 text-center" role="status" aria-label={t('loading')}><Spin /></div>}
            {!failed && !loading && visible?.records.length === 0 && <p className="py-6 text-center text-[var(--muted)]">{t('noComments')}</p>}
            {!failed && !loading && hasMore && <div className="py-4 text-center">
                <button type="button" ref={next} disabled={busy} className="min-h-11 px-5 font-semibold text-[var(--accent)]"
                    onClick={() => setRequest({ ...request, page: request.page + 1 })}>{t('loadMore')}</button>
            </div>}
        </section>
    );
}

export default function CommentSection(props: CommentSectionProps) {
    const userId = useAuthStore(state => state.user?.id);
    const hydrated = useAccountHydrated();
    if (!hydrated) return <div className="min-h-40" aria-busy />;
    return <Discussion key={JSON.stringify([userId, props.relateId, props.commentType])} {...props} />;
}
