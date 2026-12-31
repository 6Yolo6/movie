'use client';

import { useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import Link from 'next/link';
import { Alert, App, Badge, Button, Card, Empty, List, Space, Switch, Tag, Typography } from 'antd';
import { BellOutlined, CheckOutlined, CloudUploadOutlined, CommentOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import { UserNotification } from '@/types';
import { useAuthStore } from '@/store/authStore';

const { Text, Paragraph } = Typography;
const PAGE_SIZE = 20;
const subscribeHydration = () => () => {};
const clientHydration = () => true;
const serverHydration = () => false;

export default function NotificationsPage() {
    const { token } = useAuthStore();
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const tRef = useRef(t);
    useEffect(() => { tRef.current = t; }, [t]);
    const [page, setPage] = useState(1);
    const [unreadOnly, setUnreadOnly] = useState(false);
    const mounted = useSyncExternalStore(subscribeHydration, clientHydration, serverHydration);
    const [refresh, setRefresh] = useState(0);
    const mutationController = useRef<AbortController | null>(null);
    const query = '/api/notifications?' + new URLSearchParams({
        page: String(page), size: String(PAGE_SIZE), unreadOnly: String(unreadOnly),
    }).toString();
    const request = useMemo(() => ({ page, query, token, refresh }), [page, query, token, refresh]);
    const [snapshot, setSnapshot] = useState<{
        request: typeof request | null;
        notifications: UserNotification[];
        total: number;
        error: string | null;
    }>({ request: null, notifications: [], total: 0, error: null });
    // Only retain rows/totals from the same account and query during a refresh.
    const sameQuery = !!token && snapshot.request?.query === query && snapshot.request?.token === token;
    const notifications = sameQuery ? snapshot.notifications : [];
    const total = sameQuery ? snapshot.total : 0;
    const loading = !!token && snapshot.request !== request;
    const error = snapshot.request === request ? snapshot.error : null;

    const refreshNavbarCount = () => {
        window.dispatchEvent(new Event('notifications:refresh'));
    };

    useEffect(() => {
        const controller = new AbortController();
        mutationController.current = controller;
        return () => controller.abort();
    }, [token]);

    useEffect(() => {
        const { query, token, page } = request;
        if (!token) return;
        const controller = new AbortController();
        let active = true;
        const fail = (error: string) => {
            if (active) setSnapshot(previous => {
                const sameQuery = previous.request?.query === query && previous.request?.token === token;
                return { request, notifications: sameQuery ? previous.notifications : [],
                    total: sameQuery ? previous.total : 0, error };
            });
        };
        void (async () => {
            try {
                const response = await api(query, {
                    signal: controller.signal,
                    headers: { Authorization: 'Bearer ' + token },
                });
                if (!response.ok) {
                    fail(await readApiError(response, tRef.current('notificationsLoadFailed')));
                    return;
                }
                const data = await response.json();
                if (!active) return;
                const total = data.total || 0;
                const lastPage = Math.max(1, Math.ceil(total / PAGE_SIZE));
                if (page > lastPage) {
                    setPage(lastPage);
                    return;
                }
                setSnapshot({ request, notifications: data.records || [], total, error: null });
            } catch {
                fail(tRef.current('networkError'));
            }
        })();
        return () => { active = false; controller.abort(); };
    }, [request]);

    const markRead = async (id: number) => {
        const signal = mutationController.current?.signal;
        if (!token || !signal || signal.aborted) return;
        try {
            const res = await api('/api/notifications/' + id + '/read', {
                method: 'PUT', signal,
                headers: { Authorization: 'Bearer ' + token },
            });
            if (signal.aborted) return;
            if (res.ok) {
                message.success(t('notificationMarkedRead'));
                setRefresh(value => value + 1);
                refreshNavbarCount();
            } else {
                message.error(t('operationFailed'));
            }
        } catch {
            if (!signal.aborted) message.error(t('networkError'));
        }
    };

    const markAllRead = async () => {
        const signal = mutationController.current?.signal;
        if (!token || !signal || signal.aborted) return;
        try {
            const res = await api('/api/notifications/read-all', {
                method: 'PUT', signal,
                headers: { Authorization: 'Bearer ' + token },
            });
            if (signal.aborted) return;
            if (res.ok) {
                message.success(t('notificationsMarkedRead'));
                setPage(1);
                // Refresh through the effect, never through a captured old-page callback.
                setRefresh(value => value + 1);
                refreshNavbarCount();
            } else {
                message.error(t('operationFailed'));
            }
        } catch {
            if (!signal.aborted) message.error(t('networkError'));
        }
    };

    const getTypeTag = (type: string) => {
        switch (type) {
            case 'RESOURCE_AUDIT':
                return <Tag color="blue">{t('resourceAudit')}</Tag>;
            case 'RESOURCE_LINK_STATUS':
                return <Tag color="orange">{t('linkStatus')}</Tag>;
            case 'COMMENT_REPLY':
                return <Tag color="green">{t('reply')}</Tag>;
            default:
                return <Tag>{type}</Tag>;
        }
    };

    const getTargetAction = (item: UserNotification) => {
        if (item.targetType === 'RESOURCE') {
            return <Link key="target" href="/my-resources">{t('viewMyResources')}</Link>;
        }
        if (item.targetType === 'COMMENT' && item.targetId) {
            return <Link key="target" href={`/movie/${item.targetId}`}>{t('viewRelatedMovie')}</Link>;
        }
        return null;
    };

    if (!mounted) {
        return <main className="min-h-[60svh]" aria-busy />;
    }

    if (!token) {
        return (
            <main className="page-frame grid min-h-[calc(100svh-150px)] content-center justify-items-center gap-4 text-center">
                <BellOutlined aria-hidden className="text-[46px] text-[var(--accent)]" />
                <h1 className="page-title">{t('notifications')}</h1>
                <p className="text-[var(--muted)]">{t('loginRequired')}</p>
                <Link href="/login?redirect=/notifications"
                    className="inline-flex min-h-11 items-center rounded-full bg-[var(--accent)] px-7 font-semibold !text-[var(--surface)] hover:bg-[var(--foreground)]">
                    {t('signIn')}
                </Link>
            </main>
        );
    }

    return (
        <main className="page-frame max-w-[960px] pt-[clamp(28px,4vw,64px)] pb-18 [overflow-wrap:anywhere]">
            <header className="mb-[clamp(20px,3vw,32px)]">
                <h1 className="page-title">{t('notifications')}</h1>
                <p className="mt-2 text-[15px] leading-relaxed text-[var(--muted)]">{t('notificationsHint')}</p>
            </header>
            <Card className="!rounded-[22px] !border-[var(--line)] [&_.ant-card-body]:!p-4 sm:[&_.ant-card-body]:!p-7">
                <div className="mb-4 flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
                    <label className="flex min-h-11 cursor-pointer items-center gap-3">
                        <Switch
                            aria-label={t('unreadNotifications')}
                            checked={unreadOnly}
                            onChange={(checked) => {
                                setUnreadOnly(checked);
                                setPage(1);
                            }}
                        />
                        {t('unreadNotifications')}
                    </label>
                    <Button className="!min-h-11" icon={<CheckOutlined aria-hidden />} onClick={markAllRead}>
                        {t('markAllRead')}
                    </Button>
                </div>

                {error && <Alert className="!mb-4" type="error" showIcon title={error}
                    action={<Button onClick={() => setRefresh(value => value + 1)}>{t('retry')}</Button>} />}
                {(!error || notifications.length > 0) && <List<UserNotification>
                    loading={loading}
                    dataSource={notifications}
                    locale={{ emptyText: <Empty description={t('noNotifications')} /> }}
                    pagination={{
                        current: page,
                        pageSize: PAGE_SIZE,
                        showSizeChanger: false,
                        total,
                        onChange: setPage,
                        showTotal: (totalCount) => t('totalNotifications', { count: totalCount }),
                    }}
                    renderItem={(item) => (
                        <List.Item
                            className="!items-start !py-5 max-sm:!flex-col max-sm:gap-3 max-sm:[&_.ant-list-item-meta]:w-full max-sm:[&_.ant-list-item-action]:!ml-0 [&_.ant-list-item-action]:!flex [&_.ant-list-item-action]:!flex-wrap"
                            actions={[
                                getTargetAction(item),
                                !item.readFlag ? (
                                    <Button
                                        key="read"
                                        className="!min-h-11"
                                        type="text"
                                        icon={<CheckOutlined aria-hidden />}
                                        onClick={() => markRead(item.id)}
                                    >
                                        {t('markRead')}
                                    </Button>
                                ) : null,
                            ].filter(Boolean)}
                        >
                            <List.Item.Meta
                                avatar={item.targetType === 'COMMENT'
                                    ? <CommentOutlined aria-hidden className="text-xl text-green-500 mt-1" />
                                    : <CloudUploadOutlined aria-hidden className="text-xl text-blue-500 mt-1" />}
                                title={
                                    <Space wrap>
                                        {!item.readFlag && <Badge color="blue" />}
                                        <span>{item.title}</span>
                                        {getTypeTag(item.type)}
                                    </Space>
                                }
                                description={
                                    <div>
                                        {item.content && <Paragraph className="!mb-1">{item.content}</Paragraph>}
                                        <Text type="secondary">
                                            {item.createdAt ? new Date(item.createdAt).toLocaleString(i18n.language) : '-'}
                                        </Text>
                                    </div>
                                }
                            />
                        </List.Item>
                    )}
                />}
            </Card>
        </main>
    );
}
