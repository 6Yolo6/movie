'use client';

import Link from 'next/link';
import { usePathname } from 'next/navigation';
import React, { useState, useEffect, useCallback, useRef } from 'react';
import { App, Avatar, Input, Button, Form, Spin, Typography, Popconfirm, Select } from 'antd';
import { useAuthStore } from '@/store/authStore';
import { api, readApiError } from '@/lib/api';
import { formatRelativeTime } from '@/lib/formatters';
import { useTranslation } from 'react-i18next';
import translations from '../../i18n';
import { DeleteOutlined, LikeFilled, LikeOutlined, MessageOutlined } from '@ant-design/icons';

const { TextArea } = Input;
const { Text } = Typography;

interface CommentItem {
    id: number;
    relateId: string;
    userId: number;
    username: string;
    nickname?: string;
    content: string;
    createdAt: string;
    upvotes: number;
    parentId: number;
    replyToNickname?: string;
    replies?: CommentItem[];
    type?: string;
}

interface PaginatedComments {
    records: CommentItem[];
    total: number;
    current: number;
    size: number;
    pages: number;
}

interface CommentSectionProps {
    relateId: string;
    commentType?: string;
    allowTypeSelect?: boolean;
}

const CommentSection: React.FC<CommentSectionProps> = ({ relateId, commentType, allowTypeSelect = false }) => {
    const pathname = usePathname();
    const [comments, setComments] = useState<CommentItem[]>([]);
    const [total, setTotal] = useState(0);
    const [loading, setLoading] = useState(true);
    const [submitting, setSubmitting] = useState(false);
    const [page, setPage] = useState(1);
    const [form] = Form.useForm();
    const editor = useRef<React.ComponentRef<typeof TextArea>>(null);
    const { user, token } = useAuthStore();
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const [replyTo, setReplyTo] = useState<CommentItem | null>(null);
    const [selectedType, setSelectedType] = useState(commentType || 'GENERAL');

    const fetchComments = useCallback(async (p: number = 1) => {
        setLoading(true);
        try {
            const query = new URLSearchParams({ page: String(p), size: '10' });
            if (commentType || selectedType) query.set('type', commentType || selectedType);
            const res = await api(`/api/comments/${encodeURIComponent(relateId)}?${query.toString()}`);
            if (res.ok) {
                const data: PaginatedComments = await res.json();
                setComments(prev => p === 1 ? data.records : [...prev, ...data.records]);
                setTotal(data.total);
                setPage(p);
            } else {
                message.error(translations.t('failedToFetchComments'));
            }
        } catch (error) {
            console.error('Error fetching comments:', error);
            message.error(translations.t('networkErrorFetchingComments'));
        } finally {
            setLoading(false);
        }
    }, [commentType, message, relateId, selectedType]);

    useEffect(() => {
        if (relateId) {
            fetchComments(1);
            setReplyTo(null);
            form.resetFields();
        }
    }, [relateId, fetchComments, form]);

    const updateComment = (items: CommentItem[], id: number, updater: (item: CommentItem) => CommentItem): CommentItem[] =>
        items.map(item => {
            if (item.id === id) return updater(item);
            return { ...item, replies: item.replies ? updateComment(item.replies, id, updater) : [] };
        });

    const removeComment = (items: CommentItem[], id: number): CommentItem[] =>
        items
            .filter(item => item.id !== id)
            .map(item => ({ ...item, replies: item.replies ? removeComment(item.replies, id) : [] }));

    const handleSubmit = async (values: { content: string }) => {
        if (!user || !token) {
            message.error(t('loginRequired', { defaultValue: 'Please log in first.' }));
            return;
        }

        setSubmitting(true);
        try {
            const body: Record<string, unknown> = {
                relateId,
                content: values.content,
                type: replyTo?.type || commentType || selectedType || 'GENERAL',
            };
            if (replyTo) {
                body.parentId = replyTo.id;
            }

            const res = await api('/api/comments', {
                method: 'POST',
                headers: {
                    Authorization: `Bearer ${token}`,
                },
                body: JSON.stringify(body),
            });

            if (res.ok) {
                message.success(t('commentPostedSuccessfully'));
                setReplyTo(null);
                form.resetFields();
                fetchComments(1);
            } else if (res.status === 429) {
                const retryAfter = Math.max(1, Number(res.headers.get('Retry-After')) || 1);
                message.error(t('commentRateLimited', {
                    seconds: retryAfter,
                    defaultValue: 'You are posting too quickly. Please try again in {{seconds}} second(s).',
                }));
            } else {
                const errorText = await readApiError(res, t('failedToPostComment'));
                message.error(`${t('failedToPostComment')}: ${errorText}`);
            }
        } catch (error) {
            console.error('Error posting comment:', error);
            message.error(t('networkErrorPostingComment'));
        } finally {
            setSubmitting(false);
        }
    };

    const handleUpvote = async (id: number) => {
        if (!token) {
            message.error(t('loginRequired', { defaultValue: 'Please log in first.' }));
            return;
        }
        try {
            const res = await api(`/api/comments/${id}/upvote`, {
                method: 'POST',
                headers: {
                    Authorization: `Bearer ${token}`,
                },
            });
            if (res.ok) {
                const data = await res.json();
                setComments(prev => updateComment(prev, id, item => ({ ...item, upvotes: data.upvotes })));
            }
        } catch (error) {
            console.error('Upvote error:', error);
        }
    };

    const handleDelete = async (id: number) => {
        if (!token) {
            message.error(t('loginRequired', { defaultValue: 'Please log in first.' }));
            return;
        }
        try {
            const res = await api(`/api/comments/${id}`, {
                method: 'DELETE',
                headers: {
                    Authorization: `Bearer ${token}`,
                },
            });
            if (res.ok) {
                setComments(prev => removeComment(prev, id));
                message.success(t('deletedSuccessfully', { defaultValue: 'Deleted successfully.' }));
            } else {
                message.error(t('deleteFailed', { defaultValue: 'Delete failed.' }));
            }
        } catch (error) {
            console.error('Delete comment error:', error);
            message.error(t('deleteFailed', { defaultValue: 'Delete failed.' }));
        }
    };

    const handleScroll = (e: React.UIEvent<HTMLDivElement>) => {
        const el = e.currentTarget;
        if (!loading && el.scrollHeight - el.scrollTop - el.clientHeight < 100) {
            const hasNext = page * 10 < total;
            if (hasNext) {
                fetchComments(page + 1);
            }
        }
    };

    const getDisplayUsername = (item?: Partial<CommentItem>) => {
        return item?.nickname || item?.username || 'Anonymous';
    };

    const canDelete = (item: CommentItem) => {
        return !!user && (user.role === 'ADMIN' || user.id === item.userId);
    };

    const renderActions = (item: CommentItem) => (
        <div className="flex flex-wrap items-center self-end sm:self-start sm:shrink-0">
            <Button
                type="text"
                size="small"
                aria-label={`${t('upvoteComment')} ${item.upvotes || 0}`}
                icon={item.upvotes > 0 ? <LikeFilled /> : <LikeOutlined />}
                onClick={() => handleUpvote(item.id)}
                className="min-h-11 min-w-11 !px-2 !text-[var(--muted)] hover:!text-[var(--accent)]"
            >
                <span className="tabular-nums">{item.upvotes || 0}</span>
            </Button>
            <Button
                type="text"
                size="small"
                aria-label={t('reply')}
                icon={<MessageOutlined />}
                onClick={() => {
                    if (!user || !token) {
                        message.info(t('loginRequired'));
                        return;
                    }
                    setReplyTo(item);
                    editor.current?.focus();
                }}
                className="min-h-11 min-w-11 !px-2 !text-[var(--muted)] hover:!text-[var(--accent)]"
            >
                <span className="hidden sm:inline">{t('reply', { defaultValue: 'Reply' })}</span>
            </Button>
            {canDelete(item) ? (
                <Popconfirm
                    title={t('confirmDelete', { defaultValue: 'Delete this comment?' })}
                    onConfirm={() => handleDelete(item.id)}
                >
                    <Button type="text" size="small" danger aria-label={t('delete')} icon={<DeleteOutlined />} className="min-h-11 min-w-11 !px-2" />
                </Popconfirm>
            ) : null}
        </div>
    );

    const renderComment = (item: CommentItem, isReply = false) => (
        <div className={`w-full ${isReply ? 'py-2' : 'py-1'}`}>
            <div className="flex flex-col items-start justify-between gap-1 sm:flex-row sm:gap-2">
                <div className="flex items-start gap-3 min-w-0 max-w-full flex-1 [overflow-wrap:anywhere]">
                    <Avatar size={isReply ? 28 : 36} className="shrink-0 mt-0.5 !bg-[var(--soft)] !text-[var(--accent)]">
                        {getDisplayUsername(item)[0]?.toUpperCase() || 'U'}
                    </Avatar>
                    <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2 flex-wrap">
                            <Text strong={!isReply} className={`dark:text-gray-200 ${isReply ? 'text-sm' : ''}`}>
                                {getDisplayUsername(item)}
                            </Text>
                            {isReply && item.replyToNickname && (
                                <Text type="secondary" className="text-xs text-blue-500">
                                    {t('replyingTo', { defaultValue: 'Replying to' })} @{item.replyToNickname}
                                </Text>
                            )}
                            <Text type="secondary" className="text-xs">
                                {formatRelativeTime(item.createdAt, i18n.language)}
                            </Text>
                        </div>
                        <Text className={`dark:text-gray-300 whitespace-pre-wrap block mt-1 ${isReply ? 'text-sm' : ''}`}>
                            {item.content}
                        </Text>
                    </div>
                </div>
                {renderActions(item)}
            </div>
        </div>
    );

    return (
        <div id="comments" className="comment-section max-h-[640px] overflow-y-auto overscroll-contain px-1 py-3 sm:pr-3" onScroll={handleScroll}>
            <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
                <h3 className="text-lg font-semibold text-foreground" aria-live="polite">
                    {t('comments')} ({total})
                </h3>
                {allowTypeSelect && (
                    <Select
                        aria-label={t('messageType')}
                        value={selectedType}
                        onChange={(value) => { setSelectedType(value); setPage(1); }}
                        options={[
                            { value: 'GENERAL', label: t('messageTypeDiscussion') },
                            { value: 'REQUEST', label: t('messageTypeRequest') },
                            { value: 'INVALID_RESOURCE', label: t('messageTypeInvalidResource') },
                            { value: 'SUGGESTION', label: t('messageTypeSuggestion') },
                            { value: 'OTHER', label: t('messageTypeOther') },
                        ]}
                        style={{ minWidth: 150 }}
                    />
                )}
            </div>
            <Spin spinning={loading && comments.length === 0}>
                <div className="flex flex-col gap-4">
                    {comments.length === 0 && (
                        <div className="text-center py-6 text-[var(--muted)]">
                            {t('noComments', { defaultValue: 'No comments yet.' })}
                        </div>
                    )}
                    {comments.map(item => (
                        <div key={item.id} className="border-b border-[var(--line)]">
                            {/* Root comment */}
                            <div className="py-2">
                                {renderComment(item)}
                            </div>
                            {/* Replies section - uniformly indented */}
                            {!!item.replies?.length && (
                                <div className="mb-4 ml-4 border-l-2 border-[var(--line)] pl-4 sm:ml-11">
                                    {item.replies.map(reply => (
                                        <React.Fragment key={reply.id}>
                                            {renderComment(reply, true)}
                                        </React.Fragment>
                                    ))}
                                </div>
                            )}
                        </div>
                    ))}
                </div>
            </Spin>

            {user ? (
                <div className="mt-6">
                    {replyTo && (
                        <Text className="mb-2 block !text-sm !text-[var(--accent)] [overflow-wrap:anywhere]">
                            {t('replyingTo', { defaultValue: 'Replying to' })} {getDisplayUsername(replyTo)}
                            {' '}
                            <Button type="text" className="min-h-11" onClick={() => setReplyTo(null)}>{t('cancel')}</Button>
                        </Text>
                    )}
                    <Text className="text-lg font-semibold mb-2 block text-gray-800 dark:text-gray-100">{t('postComment')}</Text>
                    <Form form={form} onFinish={handleSubmit}>
                        <Form.Item name="content" rules={[{ required: true, message: t('pleaseEnterYourComment') }]}>
                            <TextArea ref={editor} className="comment-editor" rows={4} maxLength={5000} showCount
                                aria-label={replyTo ? t('reply') : t('postComment')}
                                placeholder={t(replyTo ? 'writeReply' : 'writeYourComment').replace(/\.\.\.$/, '…')} />
                        </Form.Item>
                        <Form.Item>
                            <Button type="primary" className="min-h-11" shape="round" htmlType="submit" loading={submitting}>
                                {replyTo ? t('reply', { defaultValue: 'Reply' }) : t('addComment')}
                            </Button>
                        </Form.Item>
                    </Form>
                </div>
            ) : (
                <div className="text-center">
                    <Link href={`/login?redirect=${encodeURIComponent(pathname)}`} className="inline-flex min-h-11 items-center !text-[var(--accent)] hover:underline">
                        {t('loginToComment')}
                    </Link>
                </div>
            )}
        </div>
    );
};

export default CommentSection;
