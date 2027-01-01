'use client';

import { useRef, useState } from 'react';
import Link from 'next/link';
import { Alert, App, Button, Empty, Input, Pagination, Popconfirm, Select, Spin, Tag } from 'antd';
import { CloudUploadOutlined, DeleteOutlined, EditOutlined, LinkOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import type { ResourceLink } from '@/types';
import { AccountGate, AccountPage, useAccountHydrated } from '@/components/AccountPage';
import { useAccountAction, useAccountQuery } from '@/hooks/useAccountQuery';
import { useAuthStore } from '@/store/authStore';
import account from '@/components/AccountPage.module.css';
import EditResource, { type ResourceEdit } from './EditResource';
import styles from './Submissions.module.css';

const PAGE_SIZE = 20;
type Submissions = { records: ResourceLink[]; total: number };

const audit = [
    { value: 0, label: 'pending', color: 'orange' },
    { value: 1, label: 'approved', color: 'green' },
    { value: 2, label: 'rejected', color: 'red' },
];
const links = [
    { value: 'NORMAL', label: 'normal', title: 'member.normal', color: 'default' },
    { value: 'SUSPECTED_INVALID', label: 'suspectedInvalid', title: 'member.suspect', color: 'orange' },
    { value: 'INVALID', label: 'invalid', title: 'member.invalid', color: 'red' },
];

function ResourceDetails({ item }: { item: ResourceLink }) {
    const { t, i18n } = useTranslation();
    const providers: Record<string, string> = {
        QUARK: t('quarkCloud'), BAIDU: t('baiduNetdisk'), XUNLEI: t('xunleiCloud'), ALIYUN: t('aliyunDrive'),
    };
    const types: Record<string, string> = {
        DISK: t('cloudDisk'), MAGNET: t('magnet'), TORRENT: t('torrent'), ONLINE: t('onlinePlay'),
    };
    const provider = item.provider && item.provider !== 'OTHER' && (providers[item.provider] || item.provider);
    const review = audit.find(status => status.value === item.auditStatus);
    const link = links.find(status => status.value === item.linkStatus);
    const date = item.createdAt && new Date(item.createdAt);
    return (
        <>
            <div className={styles.media}>
                <h2>
                    <Link href={'/movie/' + encodeURIComponent(item.movieId)} prefetch={false}>
                        {item.movieTitle || item.movieId}
                    </Link>
                </h2>
                {item.name && <p>{item.name}</p>}
                <div className={styles.meta}>
                    {(item.type !== 'DISK' || !provider) && <span>{types[item.type] || item.type}</span>}
                    {provider && <span>{provider}</span>}
                    {item.quality && <span>{item.quality}</span>}
                    {item.subtitle && <span>{item.subtitle}</span>}
                    {item.fileSize && <span>{item.fileSize}</span>}
                </div>
                {item.url && <a className={styles.link} href={item.url} title={item.url} target="_blank" rel="noopener noreferrer">
                    <LinkOutlined aria-hidden /><span>{item.url}</span>
                </a>}
            </div>
            <div className={styles.status}>
                <div className={styles.flags}>
                    <Tag color={review?.color}>{t(review?.label || 'unknown')}</Tag>
                    <Tag color={link?.color}>{t(link?.title || 'unknown')}</Tag>
                    <span>{t('reportCount')} {item.reportCount ?? 0}</span>
                </div>
                {item.auditStatus === 2 && <p className={styles.reason}>
                    <strong>{t('rejectReason')}</strong> {item.rejectReason || t('noReason')}
                </p>}
                {date && Number.isFinite(date.getTime()) && <time dateTime={item.createdAt}>
                    {t('submitted')} {date.toLocaleString(i18n.language)}
                </time>}
            </div>
        </>
    );
}

function MySubmissions({ editable }: { editable: boolean }) {
    const { message } = App.useApp();
    const { t } = useTranslation();
    const [page, setPage] = useState(1);
    const [input, setInput] = useState('');
    const [keyword, setKeyword] = useState('');
    const [status, setStatus] = useState<number>();
    const [linkStatus, setLinkStatus] = useState<string>();
    const [editing, setEditing] = useState<{ item: ResourceLink; trigger: HTMLElement }>();
    const list = useRef<HTMLDivElement>(null);
    const query = new URLSearchParams({ page: String(page), size: String(PAGE_SIZE) });
    if (status !== undefined) query.set('status', String(status));
    if (linkStatus) query.set('linkStatus', linkStatus);
    if (keyword) query.set('keyword', keyword);
    const filtered = status !== undefined || !!linkStatus || !!keyword;
    const { data, failed, refresh } = useAccountQuery<Submissions>('/api/resources/mine?' + query, result => {
        if (!Array.isArray(result.records) || !Number.isSafeInteger(result.total)) throw new Error('Invalid submissions');
        const last = Math.max(1, Math.ceil(result.total / PAGE_SIZE));
        if (page > last) setPage(last);
    });
    const { pending, run } = useAccountAction<number>();
    const applySearch = (value: string) => {
        setKeyword(value.trim());
        setPage(1);
    };
    const clear = () => {
        setInput('');
        applySearch('');
        setStatus(undefined);
        setLinkStatus(undefined);
    };
    const closeEditor = (trigger?: HTMLElement) => {
        setEditing(undefined);
        const target = trigger?.isConnected ? trigger : list.current;
        target?.focus({ preventScroll: true });
    };
    const update = (item: ResourceLink, values?: ResourceEdit) => run(item.id, async signal => {
        const response = await api('/api/resources/' + item.id, {
            method: values ? 'PUT' : 'DELETE',
            signal,
            body: values && JSON.stringify({ ...values, movieId: item.movieId }),
        });
        if (!response.ok) {
            const reason = await readApiError(response, t(values ? 'resourceUpdateFailed' : 'resourceDeleteFailed'));
            if (!signal.aborted) message.error(reason);
            return;
        }
        if (signal.aborted) return;
        message.success(t(values ? 'resourceUpdated' : 'resourceDeleted'));
        if (values) closeEditor();
        refresh();
    });

    return (
        <AccountPage title={t('myResources')} description={t('myResourcesHint')}>
            <div className={account.panel}>
                <div className={styles.filters}>
                    <form role="search" onSubmit={event => { event.preventDefault(); applySearch(input); }}>
                        <Input type="search" aria-label={t('member.search')} placeholder={t('member.search')}
                            value={input} allowClear onChange={event => {
                                setInput(event.target.value);
                                if (!event.target.value) applySearch('');
                            }} />
                        <Button type="primary" htmlType="submit" icon={<SearchOutlined aria-hidden />}
                            aria-label={t('searchTitle')} title={t('searchTitle')} />
                    </form>
                    <Select aria-label={t('member.audit')} value={status ?? -1}
                        options={[{ value: -1, label: t('member.audit') }, ...audit.map(item => ({ value: item.value, label: t(item.label) }))]}
                        onChange={value => { setStatus(value === -1 ? undefined : value); applySearch(input); }} />
                    <Select aria-label={t('linkStatus')} value={linkStatus || ''}
                        options={[{ value: '', label: t('linkStatus') }, ...links.map(item => ({ value: item.value, label: t(item.label) }))]}
                        onChange={value => { setLinkStatus(value); applySearch(input); }} />
                </div>
                <div ref={list} tabIndex={-1} className={styles.results}>
                    <div className={styles.count} role="status">
                        <span>{data && t('totalResources', { count: data.total })}</span>
                        {filtered && <Button type="link" onClick={clear}>{t('clearFilters')}</Button>}
                    </div>
                    {failed && <Alert type="error" showIcon title={t('myResourcesLoadFailed')}
                        action={<Button onClick={refresh}>{t('retry')}</Button>} />}
                    {!data && !failed && <div className="grid min-h-44 place-content-center" role="status" aria-label={t('loading')}><Spin /></div>}
                    {data?.records.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} className="py-10"
                        description={t(filtered ? 'library.noResources' : 'noMyResources')}>
                        {!filtered && <Link href="/" className={account.discover}>{t('discoverMovies')}</Link>}
                    </Empty>}
                    {data?.records.map(item => (
                        <article key={item.id} className={styles.row}>
                            <ResourceDetails item={item} />
                            {editable && <div className={styles.actions}>
                                <Button icon={<EditOutlined aria-hidden />} aria-label={t('editResource')}
                                    disabled={pending !== undefined} onClick={event => setEditing({ item, trigger: event.currentTarget })}>
                                    {t('edit')}
                                </Button>
                                <Popconfirm title={t('deleteResourceTitle')} description={t('deleteResourceDescription')}
                                    onConfirm={() => update(item)} okText={t('delete')} cancelText={t('cancel')} okType="danger"
                                    styles={{ root: { maxWidth: 'min(340px, 92vw)' } }}>
                                    <Button danger type="text" aria-label={t('delete')} title={t('delete')}
                                        disabled={pending !== undefined} loading={pending === item.id && !editing}
                                        icon={<DeleteOutlined aria-hidden />} />
                                </Popconfirm>
                            </div>}
                        </article>
                    ))}
                </div>
                {data && data.total > PAGE_SIZE && <Pagination align="center" current={page} pageSize={PAGE_SIZE}
                    responsive showSizeChanger={false} showLessItems total={data.total}
                    onChange={value => {
                        setPage(value);
                        list.current?.focus({ preventScroll: true });
                        list.current?.scrollIntoView({ block: 'start' });
                    }} />}
            </div>
            {editing && <EditResource item={editing.item} saving={pending !== undefined}
                onCancel={() => closeEditor(editing.trigger)} onSave={values => update(editing.item, values)} />}
        </AccountPage>
    );
}

export default function MyResourcesPage() {
    const { token, user } = useAuthStore();
    const { t } = useTranslation();
    const hydrated = useAccountHydrated();
    if (!hydrated) return <main className="min-h-[60svh]" aria-busy />;
    if (!token || !user) return (
        <AccountGate title={t('myResources')} description={t('loginRequired')} leading={<CloudUploadOutlined aria-hidden />}
            href="/login?redirect=/my-resources" action={t('signIn')} />
    );
    return <MySubmissions key={user.id} editable={user.role === 'ADMIN' || user.role === 'PUBLISHER'} />;
}
